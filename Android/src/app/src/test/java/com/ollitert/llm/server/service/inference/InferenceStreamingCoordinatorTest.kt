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

package com.ollitert.llm.server.service.inference

import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.prefs.STREAM_START_LIMIT_MS
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.ResultListener
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.service.formats.ChatCompletionsFormat
import com.ollitert.llm.server.service.http.HttpResponse
import com.ollitert.llm.server.service.http.SseWriter
import com.ollitert.llm.server.service.thermal.ThermalGuard
import com.ollitert.llm.server.service.thermal.ThermalSnapshot
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceStreamingCoordinatorTest {

  /** The model never ends its answer here, so only the failure can end the request. */
  @Test
  fun aFullMemoryEndsTheRequestAndTheRuntime() {
    val sent = stream(
      generate = { onToken, _ -> onToken("too much", false, null) },
      beforeWrite = { text -> if ("too much" in text) throw OutOfMemoryError() },
    )

    assertEquals(ErrorKind.OOM, sent.entry.errorKind)
    assertTrue(sent.text, "\"error\"" in sent.text)
  }

  @Test
  fun anAnswerThatOverflowsTheBufferEndsWithAnError() {
    val sent = streamToStalledClient { onToken, _ ->
      repeat(STREAM_EVENT_CHANNEL_CAPACITY + 1) { onToken("x", false, null) }
    }

    assertEquals(ErrorKind.UNKNOWN, sent.entry.errorKind)
    assertTrue(sent.text, STREAM_OVERFLOW_ERROR in sent.text)
    assertFalse(sent.text, FINISHED in sent.text)
  }

  @Test
  fun aThermalPauseWithAFullBufferStillEndsWithItsError() {
    val sent = streamToStalledClient { onToken, guard ->
      repeat(STREAM_EVENT_CHANNEL_CAPACITY) { onToken("x", false, null) }
      guard.update(ThermalSnapshot(limitC = 42, batteryTenthsC = 430, androidStatus = 0, batteryHot = true))
    }

    assertEquals(ErrorKind.THERMAL, sent.entry.errorKind)
    assertTrue(sent.text, "\"error\"" in sent.text)
    assertFalse(sent.text, FINISHED in sent.text)
  }

  @Test
  fun aCompleteAnswerThatFillsTheBufferEndsNormally() {
    val sent = streamToStalledClient { onToken, _ ->
      repeat(STREAM_EVENT_CHANNEL_CAPACITY) { onToken("x", false, null) }
      onToken("last", true, null)
    }

    assertNull(sent.entry.errorKind)
    assertFalse(sent.entry.isCancelled)
    assertEquals(STREAM_EVENT_CHANNEL_CAPACITY, sent.text.split("\"x\"").size - 1)
    assertTrue(sent.text, "last" in sent.text && FINISHED in sent.text)
    assertFalse(sent.text, "\"error\"" in sent.text)
  }

  @Test
  fun anErrorBeforeTheFirstOutputIsTheResponseAndItsStatusIsInTheLog() {
    val sent = stream(
      generate = { _, _ -> error("Failed to start nativeSendMessageAsync: INTERNAL: Failed to apply template: target_lang is required") },
    )

    assertEquals(400, sent.response?.statusCode)
    assertEquals(400, sent.entry.statusCode)
    assertEquals(sent.response?.body, sent.entry.responseBody)
    assertEquals(ErrorKind.CHAT_TEMPLATE_FAILED, sent.entry.errorKind)
    assertEquals("", sent.text)
  }

  @Test
  fun anErrorAfterALongWaitGoesIntoTheStream() {
    val isStarted = CountDownLatch(1)
    val sent = stream(
      generate = { _, _ ->
        assertTrue(isStarted.await(30, TimeUnit.SECONDS))
        error("Failed to start nativeSendMessageAsync: INTERNAL: failed")
      },
      onStart = isStarted::countDown,
      startLimitMs = 1,
    )

    assertNull(sent.response)
    assertEquals(200, sent.entry.statusCode)
    assertEquals(ErrorKind.UNKNOWN_LITERT, sent.entry.errorKind)
    assertTrue(sent.text, "\"error\"" in sent.text)
  }

  private class Sent(val text: String, val entry: RequestLogEntry, val response: HttpResponse.Json?)

  /** The client stops reading at the first token, until [generate] is done. */
  private fun streamToStalledClient(generate: (ResultListener, ThermalGuard) -> Unit): Sent {
    val isStalled = CountDownLatch(1)
    val readsAgain = CountDownLatch(1)
    return stream(
      generate = { onToken, guard ->
        onToken("first", false, null)
        assertTrue(isStalled.await(30, TimeUnit.SECONDS))
        generate(onToken, guard)
        readsAgain.countDown()
      },
      beforeWrite = { text ->
        if ("first" in text) {
          isStalled.countDown()
          assertTrue(readsAgain.await(30, TimeUnit.SECONDS))
        }
      },
    )
  }

  /** Streams what [generate] gives, and checks that the request and the runtime end. */
  private fun stream(
    generate: (ResultListener, ThermalGuard) -> Unit,
    onStart: () -> Unit = {},
    startLimitMs: Long = STREAM_START_LIMIT_MS,
    beforeWrite: (String) -> Unit = {},
  ): Sent {
    val executor = Executors.newSingleThreadExecutor()
    val guard = ThermalGuard()
    mockkObject(ServerLlmModelHelper)
    try {
      every {
        ServerLlmModelHelper.resetConversation(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
      } just Runs
      every { ServerLlmModelHelper.stopResponse(any()) } just Runs
      every {
        ServerLlmModelHelper.runInference(
          any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
        )
      } answers { generate(arg(3), guard) }
      RequestLogStore.add(RequestLogEntry(id = "log", method = "POST", path = "/v1/chat/completions", isPending = true))
      val sent = StringBuilder()
      val writer = object : SseWriter {
        override val isCancelled = false
        override var isStarted = false
        var response: HttpResponse.Json? = null
        override suspend fun start() {
          isStarted = true
          onStart()
        }
        override suspend fun respondInstead(response: HttpResponse.Json) {
          assertFalse(isStarted)
          this.response = response
        }
        override suspend fun emit(text: String) {
          isStarted = true
          beforeWrite(text)
          sent.append(text)
        }
        override suspend fun finish() = Unit
      }
      val coordinator =
        InferenceStreamingCoordinator(mockk(relaxed = true), executor, Any(), {}, { _, _, _ -> }, { null }, InferenceRuntimeHealth(guard), startLimitMs)
      val stream = coordinator.streamInference(
        model = Model(name = "m").apply { instance = Any() }, prompt = "p", requestId = "r", endpoint = "/v1/chat/completions",
        format = ChatCompletionsFormat("m", 1L, stopSequences = null, tools = null, json = Json, includeUsage = false),
        timeoutSeconds = 60, images = emptyList(), audioClips = emptyList(), logId = "log", configSnapshot = null,
        prefs = RequestPrefsSnapshot(), responseFormatSchema = null, thinkingBudgetTokens = null, frequencyPenalty = null,
        presencePenalty = null, maxOutputToken = null,
      ) as HttpResponse.Sse

      runBlocking { withTimeout(60_000) { stream.writer(writer) } }

      val entry = RequestLogStore.entries.value.single()
      assertFalse(entry.isPending)
      executor.shutdown()
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS))
      if (entry.errorKind != null) verify { ServerLlmModelHelper.stopResponse(any()) }
      assertFalse(ServerMetrics.isInferring.value)
      return Sent(sent.toString(), entry, writer.response)
    } finally {
      executor.shutdownNow()
      unmockkObject(ServerLlmModelHelper)
      ServerMetrics.resetForTesting()
      RequestLogStore.resetForTesting()
    }
  }

  private companion object {
    const val FINISHED = "\"finish_reason\":\"stop\""
  }
}
