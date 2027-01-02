/*
 * Copyright 2025-2026 @NightMean (https://github.com/NightMean)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ollitert.llm.server.service.http

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What a client gets from a stream through the real HTTP server. */
class StreamResponseIntegrationTest {

  @Test
  fun anErrorBeforeTheFirstOutputHasItsOwnStatusAndHeaders() = serve({ writer ->
    writer.respondInstead(HttpResponse.Json(400, """{"error":1}""", mapOf("x-should-retry" to "false")))
    writer.emit("data: late\n\n")
  }) { client ->
    val head = client.readHead()
    assertTrue(head, head.startsWith("HTTP/1.1 400"))
    assertTrue(head, "application/json" in head && "x-should-retry: false" in head)
    assertEquals("""{"error":1}""", client.readText())
  }

  @Test
  fun aSlowStreamSendsItsStatusBeforeItsOutput() {
    val hasHead = CompletableDeferred<Unit>()
    serve({ writer ->
      writer.start()
      hasHead.await()
      writer.emit("data: first\n\n")
      writer.respondInstead(HttpResponse.Json(500, "late"))
    }) { client ->
      val head = client.readHead()
      assertTrue(head, head.startsWith("HTTP/1.1 200") && "text/event-stream" in head)
      hasHead.complete(Unit)
      val body = client.readText()
      assertTrue(body, "data: first" in body && "late" !in body)
    }
  }

  @Test
  fun aStreamThatCrashesBeforeTheFirstOutputIsAServerError() = serve({ error("crash") }) { client ->
    val head = client.readHead()
    assertTrue(head, head.startsWith("HTTP/1.1 500"))
  }

  @Test
  fun aClientThatLeavesBeforeTheFirstOutputEndsTheStream() {
    val isWaiting = CountDownLatch(1)
    val hasEnded = CountDownLatch(1)
    serve({ writer ->
      val clientLeft = CompletableDeferred<Unit>()
      writer.onClientDisconnected { clientLeft.complete(Unit) }
      isWaiting.countDown()
      clientLeft.await()
      writer.emit("data: nobody reads this\n\n")
      hasEnded.countDown()
    }, closeClientAfter = isWaiting) { assertTrue(hasEnded.await(30, TimeUnit.SECONDS)) }
  }

  private fun serve(
    stream: suspend (SseWriter) -> Unit,
    closeClientAfter: CountDownLatch? = null,
    check: (BufferedReader) -> Unit,
  ) {
    val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
      install(HttpRequestLifecycle) { cancelCallOnClose = true }
      routing { get("/") { call.respondHttpResponse(HttpResponse.Sse(writer = stream)) } }
    }.start(wait = false)
    try {
      val port = runBlocking { server.engine.resolvedConnectors().first().port }
      Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 30_000
        // Ktor cannot see that a client left after "close".
        val connection = if (closeClientAfter == null) "close" else "keep-alive"
        socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: $connection\r\n\r\n".toByteArray())
        if (closeClientAfter != null) {
          assertTrue(closeClientAfter.await(30, TimeUnit.SECONDS))
          socket.close()
        }
        check(if (socket.isClosed) BufferedReader(java.io.StringReader("")) else socket.getInputStream().bufferedReader())
      }
    } finally {
      server.stop(0, 1000)
    }
  }

  private fun BufferedReader.readHead() = generateSequence { readLine()?.takeIf { it.isNotEmpty() } }.joinToString("\n")
}
