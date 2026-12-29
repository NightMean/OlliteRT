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
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.ResultListener
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.service.formats.ChatCompletionsFormat
import com.ollitert.llm.server.service.http.HttpResponse
import com.ollitert.llm.server.service.http.SseWriter
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceStreamingCoordinatorTest {

  /** The model never ends its answer here, so only the failure can end the request. */
  @Test
  fun aFullMemoryEndsTheRequestAndTheRuntime() {
    val executor = Executors.newSingleThreadExecutor()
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
      } answers { arg<ResultListener>(3)("too much", false, null) }
      RequestLogStore.add(RequestLogEntry(id = "log", method = "POST", path = "/v1/chat/completions", isPending = true))
      val sent = StringBuilder()
      val writer = object : SseWriter {
        override val isCancelled = false
        override suspend fun emit(text: String) {
          if ("too much" in text) throw OutOfMemoryError()
          sent.append(text)
        }
        override suspend fun finish() = Unit
      }
      val coordinator =
        InferenceStreamingCoordinator(mockk(relaxed = true), executor, Any(), {}, { _, _, _ -> }, { null }, InferenceRuntimeHealth())
      val stream = coordinator.streamInference(
        model = Model(name = "m").apply { instance = Any() }, prompt = "p", requestId = "r", endpoint = "/v1/chat/completions",
        format = ChatCompletionsFormat("m", 1L, stopSequences = null, tools = null, json = Json, includeUsage = false),
        timeoutSeconds = 60, images = emptyList(), audioClips = emptyList(), logId = "log", configSnapshot = null,
        prefs = RequestPrefsSnapshot(), responseFormatSchema = null, thinkingBudgetTokens = null, frequencyPenalty = null,
        presencePenalty = null, maxOutputToken = null,
      ) as HttpResponse.Sse

      runBlocking { stream.writer(writer) }

      val entry = RequestLogStore.entries.value.single()
      assertFalse(entry.isPending)
      assertEquals(ErrorKind.OOM, entry.errorKind)
      assertTrue(sent.toString(), "\"error\"" in sent)
      executor.shutdown()
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS))
      verify { ServerLlmModelHelper.stopResponse(any()) }
      assertFalse(ServerMetrics.isInferring.value)
    } finally {
      executor.shutdownNow()
      unmockkObject(ServerLlmModelHelper)
      ServerMetrics.resetForTesting()
      RequestLogStore.resetForTesting()
    }
  }
}
