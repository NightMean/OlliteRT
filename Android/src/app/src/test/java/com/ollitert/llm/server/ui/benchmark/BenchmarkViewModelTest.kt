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

package com.ollitert.llm.server.ui.benchmark

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.BenchmarkInfo
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.FakeProtoDataStoreRepository
import com.ollitert.llm.server.data.repository.ServerStateRepository
import com.ollitert.llm.server.data.storage.ModelDownloadLocks
import com.ollitert.llm.server.proto.BenchmarkResult
import com.ollitert.llm.server.proto.LlmBenchmarkBasicInfo
import com.ollitert.llm.server.proto.LlmBenchmarkResult
import com.ollitert.llm.server.runtime.CpuWeightCache
import com.ollitert.llm.server.runtime.LiteRtEngineFactory
import com.ollitert.llm.server.service.ServerCleanupCoordinator
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BenchmarkViewModelTest {

  private val testDispatcher = StandardTestDispatcher()
  private lateinit var fakeRepo: FakeProtoDataStoreRepository
  private lateinit var vm: BenchmarkViewModel

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    fakeRepo = FakeProtoDataStoreRepository()
    mockkStatic(Log::class)
    every { Log.d(any(), any()) } returns 0
    every { Log.i(any(), any()) } returns 0
    every { Log.e(any(), any()) } returns 0
    every { Log.e(any(), any(), any()) } returns 0
    every { Log.w(any<String>(), any<String>()) } returns 0
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
    unmockkStatic(Log::class)
  }

  private fun createVm(
    serverStatus: ServerStatus = ServerStatus.STOPPED,
    runLock: BenchmarkRunLock = BenchmarkRunLock(),
    cacheDir: File? = null,
    statusFlow: MutableStateFlow<ServerStatus> = MutableStateFlow(serverStatus),
  ) {
    val appContext = mockk<Context>(relaxed = true)
    every { appContext.getString(R.string.benchmark_busy) } returns "Benchmark already running"
    every { appContext.getString(R.string.benchmark_error_cache) } returns "Cannot create benchmark cache"
    every { appContext.getString(R.string.error_previous_model_still_unloading) } returns "Still unloading"
    if (cacheDir != null) every { appContext.cacheDir } returns cacheDir
    if (cacheDir != null) every { appContext.getExternalFilesDir(null) } returns cacheDir
    val serverStateRepo = mockk<ServerStateRepository>(relaxed = true)
    every { serverStateRepo.status } returns statusFlow
    every { serverStateRepo.secondaryModel } returns MutableStateFlow(SecondaryModelState.None)
    vm = BenchmarkViewModel(
      appContext = appContext,
      protoDataStoreRepository = fakeRepo,
      serverStateRepository = serverStateRepo,
      runLock = runLock,
      ioDispatcher = testDispatcher,
    )
  }

  private fun TestScope.createVmWithResults(vararg modelNames: String) {
    fakeRepo.storedResults.clear()
    fakeRepo.storedResults.addAll(modelNames.map { makeResult(it) })
    createVm()
    advanceUntilIdle()
  }

  // --- Init ---

  @Test
  fun initLoadsResultsFromRepository() = runTest(testDispatcher) {
    fakeRepo.storedResults.addAll(listOf(makeResult("a"), makeResult("b")))
    createVm()
    advanceUntilIdle()

    val state = vm.uiState.value
    assertEquals(2, state.results.size)
    assertFalse(state.results[0].expanded)
    assertFalse(state.results[1].expanded)
  }

  @Test
  fun initWithEmptyRepositoryStartsClean() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    assertTrue(vm.uiState.value.results.isEmpty())
    assertFalse(vm.uiState.value.running)
    assertFalse(vm.uiState.value.showResultsViewer)
  }

  // --- Add ---

  @Test
  fun addBenchmarkResultInsertsAtFront() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    val result = makeResult("new-model")
    val id = vm.addBenchmarkResult(result)

    val state = vm.uiState.value
    assertEquals(1, state.results.size)
    assertEquals(id, state.results[0].id)
    assertEquals("new-model", state.results[0].benchmarkResult.llmResult.basicInfo.modelName)
  }

  @Test
  fun addMultipleResultsPrependsEach() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    vm.addBenchmarkResult(makeResult("first"))
    vm.addBenchmarkResult(makeResult("second"))

    val names = vm.uiState.value.results.map { it.benchmarkResult.llmResult.basicInfo.modelName }
    assertEquals(listOf("second", "first"), names)
  }

  // --- Delete ---

  @Test
  fun deleteBenchmarkResultRemovesById() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    val id1 = vm.addBenchmarkResult(makeResult("a"))
    val id2 = vm.addBenchmarkResult(makeResult("b"))

    vm.deleteBenchmarkResult(id1)

    assertEquals(1, vm.uiState.value.results.size)
    assertEquals(id2, vm.uiState.value.results[0].id)
  }

  @Test
  fun deleteBaselineResultClearsBaseline() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    val id = vm.addBenchmarkResult(makeResult("baseline"))
    vm.setBaseline(id)
    assertEquals(id, vm.uiState.value.baselineResult?.id)

    vm.deleteBenchmarkResult(id)
    assertNull(vm.uiState.value.baselineResult)
  }

  @Test
  fun deleteNonExistentIdIsNoOp() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    vm.addBenchmarkResult(makeResult("keep"))
    vm.deleteBenchmarkResult("nonexistent")

    assertEquals(1, vm.uiState.value.results.size)
  }

  // --- Baseline ---

  @Test
  fun setBaselineToggles() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    val id = vm.addBenchmarkResult(makeResult("model"))

    vm.setBaseline(id)
    assertEquals(id, vm.uiState.value.baselineResult?.id)

    vm.setBaseline(id)
    assertNull(vm.uiState.value.baselineResult)
  }

  @Test
  fun setBaselineSwitchesToNewResult() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    val id1 = vm.addBenchmarkResult(makeResult("a"))
    val id2 = vm.addBenchmarkResult(makeResult("b"))

    vm.setBaseline(id1)
    assertEquals(id1, vm.uiState.value.baselineResult?.id)

    vm.setBaseline(id2)
    assertEquals(id2, vm.uiState.value.baselineResult?.id)
  }

  @Test
  fun clearBaselineRemoves() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    val id = vm.addBenchmarkResult(makeResult("m"))

    vm.setBaseline(id)
    vm.clearBaseline()
    assertNull(vm.uiState.value.baselineResult)
  }

  // --- Expand / Collapse ---

  @Test
  fun expandAllExpandsEveryResult() = runTest(testDispatcher) {
    createVmWithResults("a", "b")

    vm.expandAll()
    assertTrue(vm.uiState.value.results.all { it.expanded && it.basicInfoExpanded && it.statsExpanded })
  }

  @Test
  fun collapseAllCollapsesEveryResult() = runTest(testDispatcher) {
    createVmWithResults("a")

    vm.expandAll()
    vm.collapseAll()
    assertTrue(vm.uiState.value.results.all { !it.expanded && !it.basicInfoExpanded && !it.statsExpanded })
  }

  @Test
  fun setExpandedTogglesOneResult() = runTest(testDispatcher) {
    createVmWithResults("a", "b")

    val id = vm.uiState.value.results[0].id
    vm.setExpanded(id, true)

    assertTrue(vm.uiState.value.results[0].expanded)
    assertFalse(vm.uiState.value.results[1].expanded)
  }

  @Test
  fun setBasicInfoExpandedUpdatesOnly() = runTest(testDispatcher) {
    createVmWithResults("a")

    val id = vm.uiState.value.results[0].id
    vm.setBasicInfoExpanded(id, true)
    assertTrue(vm.uiState.value.results[0].basicInfoExpanded)

    vm.setBasicInfoExpanded(id, false)
    assertFalse(vm.uiState.value.results[0].basicInfoExpanded)
  }

  // --- Aggregation ---

  @Test
  fun setAggregationUpdatesResult() = runTest(testDispatcher) {
    createVmWithResults("a")

    val id = vm.uiState.value.results[0].id
    vm.setAggregation(id, Aggregation.MEDIAN)
    assertEquals(Aggregation.MEDIAN, vm.uiState.value.results[0].aggregation)
  }

  @Test
  fun setAggregationAlsoUpdatesBaseline() = runTest(testDispatcher) {
    createVmWithResults("a")

    val id = vm.uiState.value.results[0].id
    vm.setBaseline(id)
    vm.setAggregation(id, Aggregation.MAX)

    assertEquals(Aggregation.MAX, vm.uiState.value.baselineResult?.aggregation)
  }

  // --- UI State ---

  @Test
  fun setShowResultsViewerUpdatesState() = runTest(testDispatcher) {
    createVm()
    advanceUntilIdle()

    vm.setShowResultsViewer(true)
    assertTrue(vm.uiState.value.showResultsViewer)

    vm.setShowResultsViewer(false)
    assertFalse(vm.uiState.value.showResultsViewer)
  }

  @Test
  fun runBenchmarkWhenServerRunningSetsConflictWarning() = runTest(testDispatcher) {
    createVm(serverStatus = ServerStatus.RUNNING)
    advanceUntilIdle()

    vm.runBenchmark(
      model = Model(name = "test-model"),
      accelerator = "CPU",
      prefillTokens = 64,
      decodeTokens = 64,
      runCount = 2,
    )

    assertTrue(vm.uiState.value.serverConflictWarning)
    assertFalse(vm.uiState.value.running)
  }

  @Test
  fun runBenchmarkWhenServerLoadingSetsConflictWarning() = runTest(testDispatcher) {
    createVm(serverStatus = ServerStatus.LOADING)
    advanceUntilIdle()

    vm.runBenchmark(
      model = Model(name = "test-model"),
      accelerator = "CPU",
      prefillTokens = 64,
      decodeTokens = 64,
      runCount = 2,
    )

    assertTrue(vm.uiState.value.serverConflictWarning)
    assertFalse(vm.uiState.value.running)
  }

  @Test
  fun runBenchmarkReportsBusyWhenSharedLockHeldByAnotherRun() = runTest(testDispatcher) {
    val sharedLock = BenchmarkRunLock()
    assertTrue(sharedLock.mutex.tryLock())
    try {
      createVm(serverStatus = ServerStatus.STOPPED, runLock = sharedLock)
      advanceUntilIdle()

      vm.runBenchmark(
        model = Model(name = "test-model"),
        accelerator = "CPU",
        prefillTokens = 64,
        decodeTokens = 64,
        runCount = 2,
      )

      assertFalse(vm.uiState.value.running)
      assertEquals("Benchmark already running", vm.uiState.value.errorMessage)

      vm.dismissError()
      assertNull(vm.uiState.value.errorMessage)
    } finally {
      sharedLock.mutex.unlock()
    }
  }

  @Test
  fun runBenchmarkFailsFastAndUnlocksWhenCacheDirCannotBeCreated() = runTest(testDispatcher) {
    val sharedLock = BenchmarkRunLock()
    // Point cacheDir at a regular file so mkdir() inside it fails immediately.
    val regularFile = File.createTempFile("ollitert-bench-file", ".tmp")
    try {
      createVm(serverStatus = ServerStatus.STOPPED, runLock = sharedLock, cacheDir = regularFile)
      advanceUntilIdle()

      vm.runBenchmark(
        model = Model(name = "test-model"),
        accelerator = "CPU",
        prefillTokens = 64,
        decodeTokens = 64,
        runCount = 2,
      )
      // Re-entrant call while the first run is queued must be ignored silently.
      vm.runBenchmark(
        model = Model(name = "test-model"),
        accelerator = "CPU",
        prefillTokens = 64,
        decodeTokens = 64,
        runCount = 9,
      )
      assertEquals(2, vm.uiState.value.totalRunCount)

      advanceUntilIdle()

      assertFalse(vm.uiState.value.running)
      assertEquals("Cannot create benchmark cache", vm.uiState.value.errorMessage)
      assertFalse(sharedLock.mutex.isLocked)
    } finally {
      regularFile.delete()
    }
  }

  @Test
  fun runBenchmarkDoesNotLoadAModelNextToTheOneOfTheServer() = runTest(testDispatcher) {
    val model = Model(name = "test-model")
    val previousCleanup = ModelDownloadLocks.cleanupLatch.getAndSet(CountDownLatch(1))
    ServerCleanupCoordinator.configureAwaitTimeoutMs { 1L }
    try {
      val status = MutableStateFlow(ServerStatus.STOPPED)
      createVm(statusFlow = status)
      advanceUntilIdle()

      // A stopped server that has not released its model yet.
      vm.runBenchmark(model, "CPU", prefillTokens = 64, decodeTokens = 64, runCount = 2)
      advanceUntilIdle()
      assertEquals("Still unloading", vm.uiState.value.errorMessage)
      assertFalse(vm.uiState.value.running)

      // A server that starts while the benchmark waits.
      ModelDownloadLocks.cleanupLatch.set(null)
      vm.runBenchmark(model, "CPU", prefillTokens = 64, decodeTokens = 64, runCount = 2)
      status.value = ServerStatus.LOADING
      advanceUntilIdle()
      assertTrue(vm.uiState.value.serverConflictWarning)
      assertNull(vm.uiState.value.errorMessage)
    } finally {
      ModelDownloadLocks.cleanupLatch.set(previousCleanup)
      ServerCleanupCoordinator.resetAwaitTimeoutMsProvider()
    }
  }

  @Test
  fun benchmarkStopsWhenTheServerGetsAModelBetweenTwoRuns() = runTest(testDispatcher) {
    val cacheDir = Files.createTempDirectory("benchmark-test").toFile()
    val previousCleanup = ModelDownloadLocks.cleanupLatch.getAndSet(null)
    mockkObject(LiteRtEngineFactory, CpuWeightCache)
    every { CpuWeightCache.storageError(any(), any(), any(), any(), any()) } returns null
    try {
      val status = MutableStateFlow(ServerStatus.STOPPED)
      // It starts, or it stopped again and its model is still in the memory.
      for ((change, error) in listOf(
        { status.value = ServerStatus.LOADING } to null,
        { ModelDownloadLocks.cleanupLatch.set(CountDownLatch(1)) } to "Still unloading",
      )) {
        status.value = ServerStatus.STOPPED
        var runs = 0
        every { LiteRtEngineFactory.withNativeFlagScope<Any?>(any(), any()) } answers {
          // Only the first run gets a result here. The native code of another run fails in this test.
          if (runs++ > 0) secondArg<() -> Any?>()() else mockk<BenchmarkInfo>(relaxed = true).also { change() }
        }
        createVm(statusFlow = status, cacheDir = cacheDir)
        vm.runBenchmark(Model(name = "test-model"), "CPU", prefillTokens = 64, decodeTokens = 64, runCount = 3)
        advanceUntilIdle()

        assertEquals(error, vm.uiState.value.errorMessage)
        assertEquals(2, runs)
        assertEquals(error == null, vm.uiState.value.serverConflictWarning)
        assertFalse(vm.uiState.value.running)
      }
    } finally {
      ModelDownloadLocks.cleanupLatch.set(previousCleanup)
      unmockkObject(LiteRtEngineFactory, CpuWeightCache)
      cacheDir.deleteRecursively()
    }
  }

  @Test
  fun dismissServerConflictWarning() = runTest(testDispatcher) {
    createVm(serverStatus = ServerStatus.RUNNING)
    advanceUntilIdle()

    vm.runBenchmark(
      model = Model(name = "test-model"),
      accelerator = "CPU",
      prefillTokens = 64,
      decodeTokens = 64,
      runCount = 1,
    )
    assertTrue(vm.uiState.value.serverConflictWarning)

    vm.dismissServerConflictWarning()
    assertFalse(vm.uiState.value.serverConflictWarning)
  }

  // --- Helpers ---

  private fun makeResult(modelName: String): BenchmarkResult =
    BenchmarkResult.newBuilder()
      .setLlmResult(
        LlmBenchmarkResult.newBuilder()
          .setBasicInfo(
            LlmBenchmarkBasicInfo.newBuilder()
              .setModelName(modelName)
              .setStartMs(1000)
              .setEndMs(2000)
              .setAccelerator("GPU")
              .setPrefillTokens(128)
              .setDecodeTokens(256)
              .setNumberOfRuns(3)
              .setAppVersion("1.0.0")
              .build()
          )
          .build()
      )
      .build()
}
