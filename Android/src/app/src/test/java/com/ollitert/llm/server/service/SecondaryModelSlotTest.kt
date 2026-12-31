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

import android.content.Context
import android.os.SystemClock
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.availableName
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.service.inference.ModelAccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

private const val NAME = "embedding"
private const val IDLE_MS = 10 * 60_000L

@OptIn(ExperimentalCoroutinesApi::class)
class SecondaryModelSlotTest {
  private val context = mockk<Context> {
    every { getString(any()) } returns "text"
    every { getString(any(), any()) } returns "text"
  }

  private class FakeRuntime : SecondaryModelRuntime {
    var hasEnoughRam = true
    var canShareMemory = false
    var error = ""
    var onLoad: () -> Unit = {}
    val inMemory = mutableListOf<Model>()
    var loads = 0

    var filesInDownload = emptyMap<String, CompletableDeferred<Unit>>()

    override suspend fun awaitFile(modelName: String) { filesInDownload[modelName]?.await() }
    override suspend fun find(modelName: String, lastUsed: Model?) =
      Model(name = modelName, capabilities = setOf(ModelCapability.entries.find { it.name == modelName } ?: ModelCapability.EMBEDDING))
    override fun hasEnoughRam(model: Model) = hasEnoughRam
    override fun load(model: Model, isCancelled: () -> Boolean): String {
      loads++
      if (!canShareMemory) synchronized(inMemory) { assertEquals("Two models use the memory", emptyList<Model>(), inMemory) }
      onLoad()
      if (error.isEmpty()) synchronized(inMemory) { inMemory += model }
      return error
    }
    override fun refreshSettings(model: Model) = Unit
    override fun unload(model: Model) { synchronized(inMemory) { inMemory -= model } }
    override fun keepAliveMinutes() = 10
  }

  private val runtime = FakeRuntime()
  private val testScope = TestScope(UnconfinedTestDispatcher())
  private val slot = SecondaryModelSlot(context, ModelType.EMBEDDING, runtime, testScope)
  private val state get() = ServerMetrics.secondaryModels.value[ModelType.EMBEDDING]
  private var nowMs = 0L

  @Before
  fun setUp() {
    mockkStatic(SystemClock::class)
    every { SystemClock.elapsedRealtime() } answers { nowMs }
  }

  @After
  fun tearDown() {
    slot.close()
    awaitUnload()
    assertEquals("A model stays in memory", emptyList<Model>(), runtime.inMemory)
    ServerMetrics.resetForTesting()
    RequestLogStore.resetForTesting()
    unmockkAll()
  }

  private fun awaitUnload() = assertTrue(ServerCleanupCoordinator.awaitCleanup(ServerCleanupCoordinator.lastCleanup()))
  private fun acquire(name: String? = null) = slot.acquire(name)
  private fun refusal(name: String? = null) = (acquire(name) as ModelAccess.Refused).error

  private fun loadAndWaitUntilIdle() {
    slot.load(NAME)
    testScope.advanceTimeBy(IDLE_MS + 1)
    awaitUnload()
    assertTrue((state as SecondaryModelState.Running).isIdleUnloaded)
    assertEquals(emptyList<Model>(), runtime.inMemory)
  }

  /** With too little RAM, Android can close the app, and then the server stays off after an auto start. */
  @Test
  fun onlyAnAutoStartSkipsTheModelWhenRamIsLow() {
    fun isSkipped(isAutoStart: Boolean, hasEnoughRam: Boolean): Boolean {
      runtime.hasEnoughRam = hasEnoughRam
      slot.loadAfterMainModel(NAME, isAutoStart)
      slot.loadWaitingModel()
      return (state as? SecondaryModelState.Failed)?.isLowRam == true
    }
    assertEquals(true, isSkipped(isAutoStart = true, hasEnoughRam = false))
    assertEquals(false, isSkipped(isAutoStart = true, hasEnoughRam = true))
    // The user has already answered the question on the screen.
    assertEquals(false, isSkipped(isAutoStart = false, hasEnoughRam = false))
  }

  @Test
  fun aRequestLoadsAnIdleModelAgain() {
    loadAndWaitUntilIdle()

    // A request for another model must not use the memory.
    assertEquals(400, refusal("another model").statusCode)
    assertEquals(1, runtime.loads)

    var nameDuringReload: String? = null
    runtime.onLoad = { nameDuringReload = state.availableName }
    val access = acquire(NAME) as ModelAccess.Ready
    assertEquals(2, runtime.loads)
    // The API must not say that the model is gone while the request waits.
    assertEquals(NAME, nameDuringReload)
    assertEquals(listOf(access.model), runtime.inMemory)
    assertEquals(false, (state as SecondaryModelState.Running).isIdleUnloaded)
    access.close()
  }

  @Test
  fun aModelInUseIsNotIdle() {
    slot.load(NAME)
    val first = acquire() as ModelAccess.Ready
    val second = acquire() as ModelAccess.Ready
    first.close()
    first.close()
    testScope.advanceTimeBy(IDLE_MS * 2)
    assertEquals(1, runtime.inMemory.size)

    second.close()
    testScope.advanceTimeBy(IDLE_MS - 1)
    assertEquals(false, (state as SecondaryModelState.Running).isIdleUnloaded)
    testScope.advanceTimeBy(2)
    assertEquals(true, (state as SecondaryModelState.Running).isIdleUnloaded)
  }

  /** Nobody is at the phone to load the model again. */
  @Test
  fun aFailedReloadKeepsTheModelForALaterRequest() {
    loadAndWaitUntilIdle()
    runtime.error = "out of memory"
    assertEquals(30, refusal().retryAfterSeconds)
    // Not another load for each request.
    assertEquals(30, refusal().retryAfterSeconds)
    assertEquals(2, runtime.loads)
    assertTrue((state as SecondaryModelState.Running).isIdleUnloaded)

    runtime.error = ""
    nowMs += 30_000
    (acquire() as ModelAccess.Ready).close()
  }

  @Test
  fun aFailedAutoStartTriesAgainLater() {
    runtime.hasEnoughRam = false
    slot.loadAfterMainModel(NAME, isAutoStart = true)
    slot.loadWaitingModel()
    runtime.hasEnoughRam = true
    assertEquals(503, refusal().statusCode)
    assertEquals(0, runtime.loads)

    nowMs += 5 * 60_000
    (acquire() as ModelAccess.Ready).close()
  }

  @Test
  fun aFailedFirstLoadIsShownAndRefusesRequests() {
    runtime.error = "no memory"
    slot.load(NAME)
    assertEquals(NAME, (state as SecondaryModelState.Failed).modelName)
    assertEquals(503, refusal().statusCode)
    assertEquals(1, runtime.loads)
  }

  /** With real threads: the app must react while the runtime works, which can take a minute. */
  @Test(timeout = 20_000)
  fun aLoadBlocksOnlyTheRequestsThatNeedIt() {
    val realSlot = SecondaryModelSlot(context, ModelType.EMBEDDING, runtime)
    val isLoading = CountDownLatch(1)
    val canFinish = CountDownLatch(1)
    runtime.onLoad = {
      isLoading.countDown()
      canFinish.await()
    }
    realSlot.load(NAME)
    isLoading.await()
    val request = CompletableFuture.supplyAsync { realSlot.acquire(null) }
    // Both return although the first load still runs. The new model waits until the old one is gone.
    realSlot.load("other")
    assertEquals("other", (state as SecondaryModelState.Loading).modelName)
    assertEquals(false, request.isDone)
    canFinish.countDown()

    val access = realSlot.acquire(null) as ModelAccess.Ready
    assertEquals("other", access.model.name)
    assertEquals(listOf(access.model), runtime.inMemory)
    access.close()
    (request.get() as? ModelAccess.Ready)?.close()
    realSlot.close()
    assertEquals(SecondaryModelState.None, state)
  }

  @Test
  fun aLoadThatEndsAfterAStopIsDropped() {
    runtime.onLoad = { slot.unload() }
    slot.load(NAME)
    assertEquals(SecondaryModelState.None, state)
    assertEquals(emptyList<Model>(), runtime.inMemory)
    assertEquals(400, refusal().statusCode)
  }

  @Test
  fun anotherModelReplacesTheLoadedOne() {
    slot.load(NAME)
    slot.load("other")
    awaitUnload()
    assertEquals(listOf("other"), runtime.inMemory.map { it.name })
    assertEquals(400, refusal(NAME).statusCode)
  }

  @Test
  fun requestsWaitForTheChatModelFirst() {
    slot.loadAfterMainModel(NAME)
    assertEquals(503, refusal().statusCode)
    slot.loadWaitingModel()
    (acquire() as ModelAccess.Ready).close()
  }

  /** Together they can take all the memory. Each load, also the RAM check before it, must see the model before it. */
  @Test(timeout = 20_000)
  fun modelsOfDifferentTypesLoadOneAfterTheOtherAndRunTogether() {
    val types = listOf(ModelType.EMBEDDING, ModelType.SPEECH_TO_TEXT, ModelType.TEXT_TO_SPEECH)
    val slots = SecondaryModelSlots(context, runtime)
    val isLoading = AtomicBoolean()
    val order = mutableListOf<Int>()
    runtime.canShareMemory = true
    runtime.onLoad = {
      assertTrue("Two models load at the same time", isLoading.compareAndSet(false, true))
      order += runtime.inMemory.size
      Thread.sleep(20)
      isLoading.set(false)
    }
    types.forEach { slots[it].loadAfterMainModel(it.name) }
    slots.onMainModelLoaded(ModelType.CHAT)
    types.forEach { (slots[it].acquire(null) as ModelAccess.Ready).close() }
    assertEquals(listOf(0, 1, 2), order)
    assertEquals(types.map { it.name }, runtime.inMemory.map { it.name })

    // Only one model of each type can run.
    slots.retryAfterMainModel("another listener")
    val cleanup = slots.prepareForMainModel(ModelType.SPEECH_TO_TEXT)
    assertTrue(ServerCleanupCoordinator.awaitCleanup(cleanup))
    assertEquals(listOf("EMBEDDING", "TEXT_TO_SPEECH"), runtime.inMemory.map { it.name })

    slots[ModelType.SPEECH_TO_TEXT].loadAfterMainModel("late listener")
    slots.onMainModelLoaded(ModelType.SPEECH_TO_TEXT)
    awaitUnload()
    assertEquals(listOf("EMBEDDING", "TEXT_TO_SPEECH"), runtime.inMemory.map { it.name })
    assertEquals(listOf("EMBEDDING", "TEXT_TO_SPEECH"), ServerMetrics.secondaryModels.value.activeNames)
    slots.close()
  }

  /** A download can take an hour. */
  @Test
  fun aModelInDownloadDoesNotBlockTheOtherModels() {
    val slots = SecondaryModelSlots(context, runtime, testScope)
    val download = CompletableDeferred<Unit>()
    runtime.canShareMemory = true
    runtime.filesInDownload = mapOf("EMBEDDING" to download)
    slots[ModelType.EMBEDDING].load("EMBEDDING")
    slots[ModelType.SPEECH_TO_TEXT].load("SPEECH_TO_TEXT")
    assertEquals(listOf("SPEECH_TO_TEXT"), runtime.inMemory.map { it.name })
    download.complete(Unit)
    assertEquals(listOf("SPEECH_TO_TEXT", "EMBEDDING"), runtime.inMemory.map { it.name })
    slots.close()
  }

  /** The main model needs its RAM first. Else Android can close the app when both do not fit. */
  @Test
  fun aLoadThatHasNotStartedWaitsForANewMainModel() {
    val slots = SecondaryModelSlots(context, runtime, testScope)
    val speech = slots[ModelType.SPEECH_TO_TEXT]
    fun speechState() = ServerMetrics.secondaryModels.value[ModelType.SPEECH_TO_TEXT]
    runtime.canShareMemory = true
    runtime.onLoad = {
      if (runtime.loads == 1) {
        speech.loadWaitingModel()
        assertTrue(speechState() is SecondaryModelState.Loading)
        slots.retryAfterMainModel("chat")
      }
    }
    slots[ModelType.EMBEDDING].loadAfterMainModel("EMBEDDING")
    speech.loadAfterMainModel("SPEECH_TO_TEXT", isAutoStart = true)
    slots[ModelType.EMBEDDING].loadWaitingModel()
    assertEquals(SecondaryModelState.Waiting("SPEECH_TO_TEXT", isAutoStart = true), speechState())
    assertEquals(listOf("EMBEDDING"), runtime.inMemory.map { it.name })

    slots.onMainModelLoaded(ModelType.CHAT)
    assertEquals(listOf("EMBEDDING", "SPEECH_TO_TEXT"), runtime.inMemory.map { it.name })
    slots.close()
  }

  /** A client can reload only the server, so this must bring back both models. */
  @Test
  fun aNewStartOfTheServerTriesTheEmbeddingModelAgain() {
    slot.loadAfterMainModel(NAME)
    ServerMetrics.onServerError("the chat model failed")
    assertEquals(SecondaryModelState.None, state)
    slot.retryAfterMainModel("chat")
    assertEquals(SecondaryModelState.Waiting(NAME), state)

    runtime.error = "no memory"
    slot.loadWaitingModel()
    assertTrue(state is SecondaryModelState.Failed)
    slot.retryAfterMainModel("chat")
    // The user is not at the phone, so this must not risk that Android closes the app.
    assertEquals(SecondaryModelState.Waiting(NAME, isAutoStart = true), state)
    runtime.error = ""
    slot.loadWaitingModel()

    slot.retryAfterMainModel("chat")
    assertTrue(state is SecondaryModelState.Running)
    slot.unload()
    slot.retryAfterMainModel("chat")
    assertEquals(SecondaryModelState.None, state)
  }
}
