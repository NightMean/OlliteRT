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

import android.content.Context
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.CancelSource
import com.ollitert.llm.server.data.model.EMBEDDINGS_PATH
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.EmbeddingInputTooLongException
import com.ollitert.llm.server.runtime.EmbeddingModelInstance
import com.ollitert.llm.server.runtime.TextEmbedder
import com.ollitert.llm.server.service.inference.ModelAccess
import com.ollitert.llm.server.service.inference.InferenceRunner
import com.ollitert.llm.server.service.thermal.ThermalGuard
import com.ollitert.llm.server.service.thermal.ThermalSnapshot
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CountDownLatch

private const val LOG_ID = "log-1"

class EmbeddingsHandlerTest {
  /** Gives the length of the text and then its position in the vector. */
  private class FakeEmbedder : TextEmbedder {
    val started = CountDownLatch(1)
    val finished = CountDownLatch(1)

    override fun embed(text: String, vectorSize: Int?): FloatArray = when (text) {
      "slow" -> {
        started.countDown()
        finished.await()
        floatArrayOf(1f)
      }
      "long" -> throw EmbeddingInputTooLongException(3001, 2048, IllegalStateException())
      "broken" -> floatArrayOf(Float.NaN)
      else -> FloatArray(vectorSize ?: FULL_SIZE) { if (it == 0) text.length.toFloat() else it / 8f }
    }

    override fun close() = Unit
  }

  private val embedder = FakeEmbedder()
  private val model = Model(
    name = "Embedder \"2\"",
    capabilities = setOf(ModelCapability.EMBEDDING),
    embeddingSizes = EmbeddingSizes(vectorSizes = listOf(2, FULL_SIZE)),
  ).apply { instance = EmbeddingModelInstance(embedder, FULL_SIZE) }
  private val thermalGuard = ThermalGuard()
  private var reservations = 0
  private var countedRequests = 0
  private var requestedModel: String? = null

  private val runner = NonChatRequestRunner(
    context = mockk<Context>(relaxed = true),
    thermalGuard = thermalGuard,
    acquireModel = { _, name ->
      requestedModel = name
      reservations++
      ModelAccess.Ready(model, isMainModel = true) { reservations-- }
    },
    nextRequestId = { "r${++countedRequests}" },
    logEvent = {},
  )
  private val handler = EmbeddingsHandler(Json, runner)

  @Before
  fun setUp() {
    mockkObject(ServerPrefs)
    every { ServerPrefs.getTimeoutBlocking(any()) } returns 30L
    RequestLogStore.add(RequestLogEntry(id = LOG_ID, method = "POST", path = EMBEDDINGS_PATH, isPending = true))
  }

  @After
  fun tearDown() {
    embedder.finished.countDown()
    assertEquals("The model stays reserved", 0, reservations)
    unmockkAll()
    ServerMetrics.resetForTesting()
    RequestLogStore.resetForTesting()
  }

  private suspend fun sendBody(body: String) = handler.handle(body, {}, {}, LOG_ID) as HttpResponse.Json
  private fun send(input: String, more: String = "") = runBlocking { sendBody("""{"input":$input$more}""") }

  @Test
  fun answersInTheFormatOfOpenAi() {
    val response = send("""["abcdefgh","x"]""", ""","model":"Embedder 2","user":"u"""")
    assertEquals(200, response.statusCode)
    assertEquals("Embedder 2", requestedModel)
    val root = Json.parseToJsonElement(response.body).jsonObject
    assertEquals("list", root.getValue("object").jsonPrimitive.content)
    assertEquals(model.name, root.getValue("model").jsonPrimitive.content)
    val data = root.getValue("data").jsonArray.map { it.jsonObject }
    assertEquals(listOf(0, 1), data.map { it.getValue("index").jsonPrimitive.int })
    val vectors = data.map { item -> item.getValue("embedding").jsonArray.map { it.jsonPrimitive.float } }
    assertEquals(listOf(listOf(8f, 0.125f, 0.25f), listOf(1f, 0.125f, 0.25f)), vectors)
    assertEquals(3, root.getValue("usage").jsonObject.getValue("total_tokens").jsonPrimitive.int)
    assertEquals(1, ServerMetrics.embeddingMetrics.value.requests)
    assertEquals(model.name, RequestLogStore.entries.value.single().modelName)
  }

  /** The OpenAI library for Python asks for this format by default. */
  @Test
  fun answersWithBase64() {
    val body = send("\"abcd\"", ""","encoding_format":"base64"""").body
    val item = Json.parseToJsonElement(body).jsonObject.getValue("data").jsonArray.single().jsonObject
    val bytes = Base64.getDecoder().decode(item.getValue("embedding").jsonPrimitive.content)
    val numbers = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    assertEquals(listOf(4f, 0.125f, 0.25f), List(numbers.remaining()) { numbers.get() })
  }

  @Test
  fun usesTheVectorSizeOfTheClientOrOfTheUser() {
    fun size(more: String = ""): Int {
      val item = Json.parseToJsonElement(send("\"a\"", more).body).jsonObject.getValue("data").jsonArray.single()
      return item.jsonObject.getValue("embedding").jsonArray.size
    }
    assertEquals(FULL_SIZE, size())
    assertEquals(2, size(""","dimensions":2"""))
    model.configValues = mapOf(ConfigKeys.VECTOR_SIZE.id to 2)
    assertEquals(2, size())
    assertEquals(FULL_SIZE, size(""","dimensions":$FULL_SIZE"""))
    val refused = send("\"a\"", ""","dimensions":1""")
    assertEquals(400, refused.statusCode)
    assertTrue(refused.body, "supports 2 or 3" in refused.body)
  }

  @Test
  fun refusesWhatItCannotRead() {
    val requests = listOf(
      "{", "[]", "{}", """{"input":null}""", """{"input":[]}""", """{"input":""}""", """{"input":["a",""]}""",
      """{"input":[1,2]}""", """{"input":[[1,2]]}""", """{"input":{"text":"a"}}""", """{"input":"a","model":1}""",
      """{"input":"a","encoding_format":"int8"}""", """{"input":"a","dimensions":0}""", """{"input":"a","dimensions":"2"}""",
      """{"input":[${List(MAX_EMBEDDING_INPUTS + 1) { "\"a\"" }.joinToString()}]}""",
    )
    requests.forEach { assertEquals(it.take(60), 400, runBlocking { sendBody(it) }.statusCode) }
    assertEquals("refused requests count too", requests.size, countedRequests)
  }

  @Test
  fun tellsTheClientWhyATextFails() {
    val tooLong = send("""["a","long"]""")
    assertEquals(400, tooLong.statusCode)
    assertEquals(ErrorKind.CONTEXT_OVERFLOW, tooLong.errorKind)
    assertTrue(tooLong.body, "3001" in tooLong.body && "2048" in tooLong.body)
    val entry = RequestLogStore.entries.value.single()
    assertEquals(3001L to true, entry.inputTokenEstimate to entry.isExactTokenCount)

    assertEquals(500, send("\"broken\"").statusCode)
    assertEquals(2, ServerMetrics.errorCount.value)

    every { ServerPrefs.getTimeoutBlocking(any()) } returns 0L
    val timeout = send("\"slow\"")
    assertEquals(ErrorKind.TIMEOUT, timeout.errorKind)
    assertEquals("false", timeout.extraHeaders["x-should-retry"])
  }

  @Test
  fun aStopEndsARequestWhileTheRuntimeStillWorks() {
    val byUser = stopWhileRunning { RequestLogStore.cancelRequest(LOG_ID) }
    assertTrue(byUser.body, InferenceRunner.USER_STOPPED_MESSAGE in byUser.body)
    assertTrue(RequestLogStore.entries.value.single().cancelledByUser)
  }

  @Test
  fun aServerStopEndsARequestWhileTheRuntimeStillWorks() {
    val byServer = stopWhileRunning { RequestLogStore.cancelAllPending(CancelSource.SERVER) }
    assertTrue(byServer.body, InferenceRunner.SERVER_STOPPED_MESSAGE in byServer.body)
  }

  @Test
  fun heatEndsARequestAndRefusesTheNextOne() {
    val hot = ThermalSnapshot(limitC = 40, batteryTenthsC = 450, androidStatus = null, batteryHot = true)
    val stopped = stopWhileRunning { thermalGuard.update(hot) }
    assertEquals(503 to ErrorKind.THERMAL, stopped.statusCode to stopped.errorKind)
    assertEquals(503, send("\"a\"").statusCode)
  }

  private fun stopWhileRunning(stop: () -> Unit): HttpResponse.Json = runBlocking {
    val request = async(Dispatchers.IO) { sendBody("""{"input":["slow","a"]}""") }
    embedder.started.await()
    stop()
    request.await()
  }

  private companion object {
    const val FULL_SIZE = 3
  }
}
