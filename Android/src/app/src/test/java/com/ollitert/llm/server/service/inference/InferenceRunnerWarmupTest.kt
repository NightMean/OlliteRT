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

import com.ollitert.llm.server.service.thermal.ThermalGuard

import android.os.SystemClock
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.ResultListener
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceRunnerWarmupTest {

  @Test
  fun theWarmupDoesNotCountAsARequest() {
    val executor = Executors.newSingleThreadExecutor()
    var nowMs = 1_000L
    mockkStatic(SystemClock::class)
    mockkObject(ServerPrefs, ServerLlmModelHelper)
    ServerMetrics.resetForTesting()
    try {
      every { SystemClock.elapsedRealtime() } answers { synchronized(executor) { nowMs += 10; nowMs } }
      every { ServerPrefs.getTimeoutWarmup(any()) } returns 5L
      every { ServerPrefs.isEagerVisionInit(any()) } returns false
      every {
        ServerLlmModelHelper.resetConversation(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
      } just Runs
      every {
        ServerLlmModelHelper.runInference(
          any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
        )
      } answers {
        val onResult = arg<ResultListener>(3)
        onResult("Hello there", false, null)
        onResult("", true, null)
      }
      val runner = InferenceRunner(mockk(relaxed = true), executor, Any(), {}, { _, _, _ -> }, { null }, ThermalGuard())
      val model = Model(name = "m").apply { instance = Any() }

      runner.warmUpModel(model)

      assertEquals(0L, ServerMetrics.tokensIn.value)
      assertEquals(0L, ServerMetrics.textRequests.value)
      assertEquals(0L, ServerMetrics.tokensGenerated.value)
      assertEquals(0L, ServerMetrics.lastLatencyMs.value)
      assertEquals(0L, ServerMetrics.lastTtfbMs.value)
      assertEquals(0L, ServerMetrics.totalPrefillMs)
      assertFalse(ServerMetrics.isInferring.value)

      runBlocking { runner.runLlm(model, "Hello", "r1", "/generate", maxOutputToken = null) }

      assertEquals(1L, ServerMetrics.tokensIn.value)
      assertEquals(1L, ServerMetrics.textRequests.value)
      assertTrue(ServerMetrics.lastTtfbMs.value > 0L)
    } finally {
      executor.shutdownNow()
      unmockkObject(ServerPrefs, ServerLlmModelHelper)
      unmockkStatic(SystemClock::class)
      ServerMetrics.resetForTesting()
      RequestLogStore.resetForTesting()
    }
  }
}
