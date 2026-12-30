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

import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.service.inference.InferenceRunner
import com.ollitert.llm.server.service.inference.ModelLifecycle
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerCleanupCoordinatorTest {

  @After
  fun tearDown() {
    ServerCleanupCoordinator.resetAwaitTimeoutMsProvider()
  }

  @Test
  fun awaitCleanupReturnsTrueImmediatelyForNullOrCompletedLatch() {
    assertTrue(ServerCleanupCoordinator.awaitCleanup(null))
    assertTrue(ServerCleanupCoordinator.awaitCleanup(CountDownLatch(0)))
  }

  @Test
  fun awaitCleanupReturnsTrueWhenLatchFinishesWithinConfiguredTimeout() {
    ServerCleanupCoordinator.configureAwaitTimeoutMs { 5_000L }
    val latch = CountDownLatch(1)
    val worker = Thread { latch.countDown() }
    worker.start()
    try {
      assertTrue(ServerCleanupCoordinator.awaitCleanup(latch))
    } finally {
      worker.join(1_000L)
    }
  }

  @Test
  fun awaitCleanupReturnsFalseWhenConfiguredTimeoutExpires() {
    ServerCleanupCoordinator.configureAwaitTimeoutMs { 50L }
    val pendingCleanup = CountDownLatch(1)

    val completed = ServerCleanupCoordinator.awaitCleanup(pendingCleanup)

    assertFalse(completed)
  }

  @Test
  fun awaitCleanupHonorsExplicitTimeoutOverride() {
    ServerCleanupCoordinator.configureAwaitTimeoutMs { 60_000L }
    val pendingCleanup = CountDownLatch(1)

    val completed = ServerCleanupCoordinator.awaitCleanup(pendingCleanup, timeoutMs = 40L)

    assertFalse(completed)
  }

  @Test
  fun aStartFailsWhileTheOldModelIsStillInMemoryAndTheNextStartWorks() {
    ServerCleanupCoordinator.configureAwaitTimeoutMs { 20L }
    val runner = mockk<InferenceRunner>(relaxed = true)
    val generation = AtomicLong(1)
    val loader = createLoader(runner, generation)
    val model = Model(name = "new-model")
    val oldCleanup = CountDownLatch(1)
    mockkObject(ServerPrefs)
    try {
      every { ServerPrefs.isWarmupEnabled(any()) } returns true

      ServerMetrics.onServerStarting(8000, model.name)
      loader.loadModelOnThread(model, generation.get(), loadNotification(), oldCleanup)

      verify(exactly = 0) { runner.warmUpModel(any()) }
      assertEquals(ServerStatus.ERROR, ServerMetrics.status.value)
      assertEquals("still unloading", ServerMetrics.lastError.value)

      oldCleanup.countDown()
      ServerMetrics.onServerStarting(8000, model.name)
      loader.loadModelOnThread(model, generation.incrementAndGet(), loadNotification(), oldCleanup)

      verify(exactly = 1) { runner.warmUpModel(model) }
      assertEquals(ServerStatus.RUNNING, ServerMetrics.status.value)
    } finally {
      unmockkObject(ServerPrefs)
      ServerMetrics.resetForTesting()
      RequestLogStore.resetForTesting()
    }
  }

  @Test
  fun heatDuringWarmupStillLoadsTheModelButNotAfterAStop() {
    val runner = mockk<InferenceRunner>()
    val lifecycle = mockk<ModelLifecycle>(relaxed = true) { every { keepAliveLock } returns Any() }
    val generation = AtomicLong(1)
    val loader = createLoader(runner, generation, lifecycle)
    val model = Model(name = "new-model")
    mockkObject(ServerPrefs)
    try {
      every { ServerPrefs.isWarmupEnabled(any()) } returns true
      every { runner.warmUpModel(model) } answers {
        generation.incrementAndGet()
        false
      }

      loader.loadModelOnThread(model, generation.get(), loadNotification(), previousCleanup = null)

      verify(exactly = 0) { lifecycle.initializeEngine(any()) }

      every { runner.warmUpModel(model) } returns false
      loader.loadModelOnThread(model, generation.get(), loadNotification(), previousCleanup = null)

      verify(exactly = 1) { lifecycle.initializeEngine(model) }
      assertEquals(ServerStatus.RUNNING, ServerMetrics.status.value)
    } finally {
      unmockkObject(ServerPrefs)
      ServerMetrics.resetForTesting()
      RequestLogStore.resetForTesting()
    }
  }

  private fun createLoader(
    runner: InferenceRunner,
    generation: AtomicLong,
    lifecycle: ModelLifecycle = mockk(relaxed = true) { every { keepAliveLock } returns Any() },
  ) = ServerModelLoader(
    context = mockk(relaxed = true) { every { getString(R.string.error_previous_model_still_unloading) } returns "still unloading" },
    modelLifecycle = lifecycle,
    notificationManager = mockk(relaxed = true),
    getInferenceRunner = { runner },
    loadGeneration = generation,
    pendingReloadAfterLoad = AtomicReference(),
    onModelPublished = {},
    onRunningShown = {},
    onOomRecover = {},
    emitDebugStackTrace = { _, _, _ -> },
  )

  private fun loadNotification() = LoadNotificationState("127.0.0.1", true, mockk(), mockk(), mockk(), mockk(), "")
}
