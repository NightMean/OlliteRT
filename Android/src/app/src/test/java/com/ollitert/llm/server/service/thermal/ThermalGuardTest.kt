/*
 * Copyright 2026 OlliteRT contributors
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

package com.ollitert.llm.server.service.thermal

import android.os.PowerManager
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.prefs.THERMAL_LIMIT
import com.ollitert.llm.server.data.prefs.THERMAL_RESUME_MARGIN_C
import com.ollitert.llm.server.service.inference.InferenceGateway
import com.ollitert.llm.server.service.inference.InferenceRuntimeHealth
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class ThermalGuardTest {
  private val limit = THERMAL_LIMIT.default
  private val threshold = limit * 10
  private val resume = (limit - THERMAL_RESUME_MARGIN_C) * 10
  private val guard = ThermalGuard()
  private val health = InferenceRuntimeHealth(guard)

  private fun update(battery: Int?, status: Int?, limitC: Int = limit): ThermalPause? {
    val state = evaluateThermalState(guard.state.value, limitC, ThermalReadings(battery, status))
    guard.update(state)
    return state.pause
  }

  @Test
  fun bothSignalsMustRecoverBeforeTheServerAcceptsWork() {
    assertNull(update(threshold - 1, PowerManager.THERMAL_STATUS_MODERATE))
    assertEquals(ThermalPause.BATTERY, update(threshold, null))
    assertEquals(ThermalPause.ANDROID, update(resume + 1, PowerManager.THERMAL_STATUS_SEVERE))
    val both = guard.state.value!!.refusalMessage()
    assertTrue(both.contains("Android") && both.contains("below ${resume / 10} °C"))
    assertEquals(ThermalPause.BATTERY, update(resume, PowerManager.THERMAL_STATUS_NONE))
    assertNull(update(resume - 1, PowerManager.THERMAL_STATUS_NONE))
    assertEquals(ThermalPause.ANDROID, update(null, PowerManager.THERMAL_STATUS_CRITICAL))
    assertFalse(guard.state.value!!.refusalMessage().contains("below"))
    assertNull(update(null, PowerManager.THERMAL_STATUS_LIGHT))
  }

  @Test
  fun repeatedReportsWarnWithoutInvalidatingAStableTemperature() {
    val history = BatteryHistory()
    val interval = TimeUnit.MINUTES.toMillis(30)
    history.record(threshold, 0)
    history.record(threshold, interval - 1)
    assertFalse(history.unchanged)
    history.record(threshold, interval)
    assertTrue(history.unchanged)
    assertEquals(ThermalPause.BATTERY, update(history.value, null))
    history.record(null, interval + 1)
    history.record(threshold, interval + 2)
    assertFalse(history.unchanged)
    history.record(resume - 1, interval * 3)
    assertFalse(history.unchanged)
  }

  @Test
  fun suspectColdReadingsCannotReleaseAHotBattery() {
    assertEquals(ThermalPause.BATTERY, update(threshold, null))
    for (reading in listOf(0, -999, null)) {
      assertEquals(ThermalPause.BATTERY, update(reading, PowerManager.THERMAL_STATUS_NONE))
      assertNull(guard.state.value?.batteryTenthsC)
      val message = guard.state.value!!.refusalMessage()
      assertTrue(message.contains("unavailable") && message.contains("below ${resume / 10} °C"))
    }
    assertNull(update(resume - 1, null))
    assertEquals(ThermalPause.UNAVAILABLE, update(0, -1))
    assertFalse(guard.state.value!!.refusalMessage().contains("°C"))
    assertNull(update(null, PowerManager.THERMAL_STATUS_NONE))
  }

  @Test
  fun missingSignalsAndLiveLimitChangesAreReevaluated() {
    assertEquals(ThermalPause.UNAVAILABLE, update(null, null))
    assertNull(update(threshold - 1, null))
    assertEquals(ThermalPause.BATTERY, update(threshold - 1, null, limit - 1))
    assertEquals(ThermalPause.BATTERY, update(null, PowerManager.THERMAL_STATUS_NONE, limit - 1))
    assertEquals(ThermalPause.BATTERY, update(threshold - 1, null, limit))
    assertNull(update(resume - 1, null, limit))
  }

  @Test
  fun aQueuedStreamEndsImmediatelyAndDoesNotStartAfterCooling() {
    lateinit var queued: Runnable
    val errors = mutableListOf<String>()
    InferenceGateway.executeStreaming(
      prompt = "hello",
      executor = Executor { queued = it },
      inferenceLock = Any(),
      resetConversation = { fail("queued generation was cancelled") },
      runInference = { _, _, _ -> fail("generation started") },
      cancelInference = { fail("no native generation to stop") },
      onToken = { _, _, _ -> fail("unexpected token") },
      onError = { errors.add(it) },
      runtimeHealth = health,
    )
    update(threshold, null)
    assertTrue(errors.single().contains("below ${resume / 10} °C"))
    assertFalse(health.hasActiveWork())
    update(resume - 1, null)
    queued.run()
    assertEquals(1, errors.size)
    assertFalse(health.hasActiveWork())
  }

  @Test
  fun warmupRetainsItsEngineUntilNativeStopFinishes() = runBlocking {
    val executor = Executors.newSingleThreadExecutor()
    val settled = CountDownLatch(1)
    try {
      val result = InferenceGateway.execute(
        prompt = "warmup",
        executor = executor,
        inferenceLock = Any(),
        resetConversation = {},
        runInference = { _, _, _ ->
          update(threshold, null)
          update(resume - 1, null)
        },
        cancelInference = {},
        onInferenceFinished = { settled.countDown() },
        elapsedMs = { 0L },
        isWarmup = true,
        runtimeHealth = health,
      )
      assertEquals(ErrorKind.THERMAL, result.errorKind)
      assertTrue(result.error!!.contains("$limit.0 °C"))
      assertEquals(0L, settled.count)
      assertFalse(health.hasActiveWork())
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun aBlockedNativeStopDoesNotHoldTheHttpResponse() = runBlocking {
    val executor = Executors.newSingleThreadExecutor()
    val release = CountDownLatch(1)
    try {
      val result = withTimeout(5_000) {
        InferenceGateway.execute(
          prompt = "test",
          executor = executor,
          inferenceLock = Any(),
          resetConversation = {},
          runInference = { _, _, _ -> update(threshold, null) },
          cancelInference = { release.await() },
          elapsedMs = { 0L },
          runtimeHealth = health,
        )
      }
      assertEquals(ErrorKind.THERMAL, result.errorKind)
      assertTrue(health.hasActiveWork())
    } finally {
      release.countDown()
      executor.shutdown()
      executor.awaitTermination(5, TimeUnit.SECONDS)
    }
    assertFalse(health.hasActiveWork())
  }

  @Test
  fun enablingProtectionStopsNativeWorkOnceAndBlocksNewWorkUntilCool() = runBlocking {
    var starts = 0
    var stops = 0
    suspend fun generate() = InferenceGateway.execute(
      prompt = "test",
      executor = Executor { it.run() },
      inferenceLock = Any(),
      resetConversation = {},
      runInference = { _, token, _ ->
        starts++
        if (starts == 1) {
          update(threshold, null)
          update(threshold + 1, null)
        }
        token("done", true, null)
      },
      cancelInference = { stops++ },
      elapsedMs = { 0L },
      runtimeHealth = health,
    )

    val interrupted = generate()
    val refused = generate()
    assertEquals(ErrorKind.THERMAL, interrupted.errorKind)
    assertEquals(ErrorKind.THERMAL, refused.errorKind)
    assertTrue(interrupted.error!!.contains("$limit.0 °C"))
    assertTrue(refused.error!!.contains("$limit.1 °C"))
    assertEquals(1, starts)
    assertEquals(1, stops)
    update(resume - 1, null)
    assertEquals("done", generate().output)
    assertFalse(health.hasActiveWork())
  }
}
