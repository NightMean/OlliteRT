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

package com.ollitert.llm.server.service

import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.service.http.RequestBodyHeaderValidation
import com.ollitert.llm.server.service.http.isJsonContentType
import com.ollitert.llm.server.service.http.validateRequestBodyHeaders
import com.ollitert.llm.server.service.http.withGetLoggingForSettings
import com.ollitert.llm.server.service.inference.MAX_FILE_SIZE_BYTES
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class ServerControlContentTypeTest {
  @Test
  fun acceptsJsonWithCaseAndParameters() {
    assertTrue(isJsonContentType(listOf("application/json")))
    assertTrue(isJsonContentType(listOf("Application/JSON; charset=utf-8")))
    assertTrue(isJsonContentType(listOf("application/json; note=\"one,two\"")))
  }

  @Test
  fun rejectsMissingAmbiguousAndNonJsonContentTypes() {
    for (headers in listOf(
      emptyList(), listOf(""), listOf("text/plain"), listOf("application/x-www-form-urlencoded"),
      listOf("multipart/form-data; boundary=x"), listOf("application/json, text/plain"),
      listOf("text/plain, application/json"),
      listOf("application/json", "text/plain"), listOf("application"),
    )) {
      assertFalse("Expected rejection for $headers", isJsonContentType(headers))
    }
  }

  @Test
  fun validatesContentLengthAndTransferEncodingHeaders() {
    assertEquals(
      RequestBodyHeaderValidation.Valid(null),
      validateRequestBodyHeaders(emptyList(), emptyList()),
    )
    assertEquals(
      RequestBodyHeaderValidation.Valid(0L),
      validateRequestBodyHeaders(listOf("0"), emptyList()),
    )
    assertEquals(
      RequestBodyHeaderValidation.Valid(MAX_FILE_SIZE_BYTES),
      validateRequestBodyHeaders(listOf(MAX_FILE_SIZE_BYTES.toString()), emptyList()),
    )

    // Duplicate Content-Length headers are rejected with 400.
    val dupSame = validateRequestBodyHeaders(listOf("10", "10"), emptyList())
    assertTrue(dupSame is RequestBodyHeaderValidation.Invalid && dupSame.statusCode == 400)
    val dupDiff = validateRequestBodyHeaders(listOf("10", "20"), emptyList())
    assertTrue(dupDiff is RequestBodyHeaderValidation.Invalid && dupDiff.statusCode == 400)

    // Negative, signed, comma-separated, blank, and non-numeric values are rejected with 400.
    for (bad in listOf("-1", "+10", "10, 10", "abc", "", "  ")) {
      val result = validateRequestBodyHeaders(listOf(bad), emptyList())
      assertTrue("Expected 400 for '$bad', got $result", result is RequestBodyHeaderValidation.Invalid && result.statusCode == 400)
    }

    // Values exceeding MAX_FILE_SIZE_BYTES or Long.MAX_VALUE are rejected with 413.
    val tooLarge = validateRequestBodyHeaders(listOf((MAX_FILE_SIZE_BYTES + 1).toString()), emptyList())
    assertTrue(tooLarge is RequestBodyHeaderValidation.Invalid && tooLarge.statusCode == 413)
    val overflow = validateRequestBodyHeaders(listOf("99999999999999999999999"), emptyList())
    assertTrue(overflow is RequestBodyHeaderValidation.Invalid && overflow.statusCode == 413)

    // Any Transfer-Encoding is rejected on JSON routes even when Content-Length is also present.
    val chunkedOnly = validateRequestBodyHeaders(emptyList(), listOf("chunked"))
    assertTrue(chunkedOnly is RequestBodyHeaderValidation.Invalid && chunkedOnly.statusCode == 413)
    val bothHeaders = validateRequestBodyHeaders(listOf("10"), listOf("chunked"))
    assertTrue(bothHeaders is RequestBodyHeaderValidation.Invalid && bothHeaders.statusCode == 413)

    // Multipart routes allow Transfer-Encoding alone but still reject conflicting Content-Length + Transfer-Encoding.
    assertEquals(
      RequestBodyHeaderValidation.Valid(null),
      validateRequestBodyHeaders(emptyList(), listOf("chunked"), allowTransferEncoding = true),
    )
    val multipartConflict = validateRequestBodyHeaders(listOf("10"), listOf("chunked"), allowTransferEncoding = true)
    assertTrue(multipartConflict is RequestBodyHeaderValidation.Invalid && multipartConflict.statusCode == 400)
  }

  @Test
  fun withGetLoggingRethrowsCancellationAndFatalErrors() {
    RequestLogStore.resetForTesting()
    val cancellationRethrown = AtomicBoolean(false)
    val errorRethrown = AtomicBoolean(false)
    val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
      routing {
        get("/cancel") {
          try {
            withGetLoggingForSettings(call, false, null, null, { "log-cancel" }, { _, _, _ -> }) {
              throw CancellationException("client aborted")
            }
          } catch (_: CancellationException) {
            cancellationRethrown.set(true)
            call.respondText("cancelled", status = HttpStatusCode.OK)
          }
        }
        get("/error") {
          try {
            withGetLoggingForSettings(call, false, null, null, { "log-error" }, { _, _, _ -> }) {
              throw AssertionError("fatal error")
            }
          } catch (_: AssertionError) {
            errorRethrown.set(true)
            call.respondText("error", status = HttpStatusCode.OK)
          }
        }
        get("/exception") {
          withGetLoggingForSettings(call, false, null, null, { "log-ex" }, { _, _, _ -> }) {
            throw IllegalStateException("boom")
          }
        }
      }
    }.start(wait = false)
    try {
      val port = runBlocking { server.engine.resolvedConnectors().first().port }
      fun getStatus(path: String): Int {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        return try { conn.responseCode } finally { conn.disconnect() }
      }
      assertEquals(200, getStatus("/cancel"))
      assertTrue(cancellationRethrown.get())
      val cancelEntry = RequestLogStore.entries.value.first { it.id == "log-cancel" }
      assertFalse(cancelEntry.isPending)
      assertTrue(cancelEntry.isCancelled)
      assertEquals(499, cancelEntry.statusCode)

      assertEquals(200, getStatus("/error"))
      assertTrue(errorRethrown.get())
      val errorEntry = RequestLogStore.entries.value.first { it.id == "log-error" }
      assertFalse(errorEntry.isPending)
      assertEquals(500, errorEntry.statusCode)
      assertEquals(LogLevel.ERROR, errorEntry.level)

      assertEquals(500, getStatus("/exception"))
      val exEntry = RequestLogStore.entries.value.first { it.id == "log-ex" }
      assertFalse(exEntry.isPending)
      assertEquals(500, exEntry.statusCode)
      assertEquals(LogLevel.ERROR, exEntry.level)
    } finally {
      server.stop(100, 1000)
      RequestLogStore.resetForTesting()
    }
  }
}
