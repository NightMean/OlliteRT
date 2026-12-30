/*
 * Copyright 2026 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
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
import com.ollitert.llm.server.diagnostics.EngineCreationException
import com.ollitert.llm.server.diagnostics.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.benchmark
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.cleanUpLiteRtErrorMessage
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.activeName
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.service.ServerCleanupCoordinator
import com.ollitert.llm.server.data.repository.withStableBenchmarkId
import com.ollitert.llm.server.di.IoDispatcher
import com.ollitert.llm.server.proto.BenchmarkResult
import com.ollitert.llm.server.proto.LlmBenchmarkBasicInfo
import com.ollitert.llm.server.proto.LlmBenchmarkResult
import com.ollitert.llm.server.proto.LlmBenchmarkStats
import com.ollitert.llm.server.runtime.CpuWeightCache
import com.ollitert.llm.server.runtime.LiteRtEngineFactory
import com.ollitert.llm.server.runtime.npu.NpuRuntime
import com.ollitert.llm.server.runtime.speculativeDecodingConfig
import com.ollitert.llm.server.proto.ValueSeries
import com.ollitert.llm.server.data.repository.DefaultServerStateRepository
import com.ollitert.llm.server.data.repository.ServerStateRepository

import com.ollitert.llm.server.ui.common.npuLabelResId
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.sync.Mutex
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import kotlin.math.ceil
import kotlin.math.floor

private const val TAG = "OlliteRT.BenchmarkVM"
private const val CACHE_DIR_PREFIX = "benchmark_"

enum class Aggregation(val label: String) {
  AVG(label = "avg"),
  MEDIAN(label = "median"),
  MIN(label = "min"),
  MAX(label = "max"),
  // P25(label = "p25"),
  // P75(label = "p75"),
}

data class BenchmarkResultInfo(
  val id: String,
  val benchmarkResult: BenchmarkResult,
  val expanded: Boolean = false,
  val basicInfoExpanded: Boolean = true,
  val statsExpanded: Boolean = true,
  val aggregation: Aggregation = Aggregation.AVG,
)

data class BenchmarkUiState(
  val results: List<BenchmarkResultInfo> = listOf(),
  val baselineResult: BenchmarkResultInfo? = null,
  val showResultsViewer: Boolean = false,
  val running: Boolean = false,
  val totalRunCount: Int = 0,
  val completedRunCount: Int = 0,
  val serverConflictWarning: Boolean = false,
  val errorMessage: String? = null,
)

// Navigation can create a second ViewModel while a native run still owns the cache.
@Singleton
class BenchmarkRunLock @Inject constructor() {
  internal val mutex = Mutex()
}

@HiltViewModel
class BenchmarkViewModel
@Inject
constructor(
  @param:ApplicationContext private val appContext: Context,
  val protoDataStoreRepository: ProtoDataStoreRepository,
  private val serverStateRepository: ServerStateRepository = DefaultServerStateRepository(),
  private val runLock: BenchmarkRunLock,
  @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
  private val _uiState = MutableStateFlow(BenchmarkUiState())
  val uiState = _uiState.asStateFlow()
  private val persistenceWriter = BenchmarkPersistenceWriter(
    repository = protoDataStoreRepository,
    scope = viewModelScope,
    dispatcher = ioDispatcher,
  ) { operation, error ->
    Log.e(TAG, "Benchmark persistence failed: $operation", error)
  }

  private val loadHistory = viewModelScope.launch(ioDispatcher) {
    val results = protoDataStoreRepository.getAllBenchmarkResults().map { result ->
      val stored = result.withStableBenchmarkId()
      BenchmarkResultInfo(
        id = stored.id, benchmarkResult = stored, basicInfoExpanded = false, statsExpanded = false,
      )
    }
    _uiState.update { it.copy(results = results) }
  }

  fun dismissServerConflictWarning() {
    _uiState.update { it.copy(serverConflictWarning = false) }
  }

  fun dismissError() {
    _uiState.update { it.copy(errorMessage = null) }
  }

  private fun isServerActive(): Boolean =
    serverStateRepository.status.value.let { it == ServerStatus.RUNNING || it == ServerStatus.LOADING } ||
      // It keeps running after the main model has failed.
      serverStateRepository.secondModel.value.activeName != null

  private fun stopForServer() {
    _uiState.update { it.copy(serverConflictWarning = true, showResultsViewer = false) }
  }

  @OptIn(ExperimentalApi::class)
  fun runBenchmark(
    model: Model,
    accelerator: String,
    prefillTokens: Int,
    decodeTokens: Int,
    runCount: Int,
    speculativeDecoding: Boolean = false,
  ) {
    if (isServerActive()) {
      _uiState.update { it.copy(serverConflictWarning = true) }
      return
    }
    if (!runLock.mutex.tryLock()) {
      if (!uiState.value.running) {
        _uiState.update { it.copy(errorMessage = appContext.getString(R.string.benchmark_busy)) }
      }
      return
    }
    _uiState.update {
      it.copy(
        running = true,
        completedRunCount = 0,
        totalRunCount = runCount,
        showResultsViewer = true,
        errorMessage = null,
      )
    }
    viewModelScope.launch(ioDispatcher) {
      // Do not let a late read of the history overwrite a new result.
      loadHistory.join()
      val parts: List<String> =
        listOf(
          "- model: ${model.name}",
          "- accelerator: $accelerator",
          "- prefill tokens: $prefillTokens",
          "- decode tokens: $decodeTokens",
          "- runs: $runCount",
          "- speculative decoding: $speculativeDecoding",
        )
      Log.d(TAG, "Running benchmark: ${parts.joinToString("\n")}")

      var benchmarkCacheDir: File? = null
      try {
        // The server is "stopped" before its model has left the memory. Two models at the same
        // time can use all the memory of the phone, and Android then stops the app.
        if (!ServerCleanupCoordinator.awaitCleanup(ServerCleanupCoordinator.lastCleanup())) {
          throw IOException(appContext.getString(R.string.error_previous_model_still_unloading))
        }
        ensureActive()
        if (isServerActive()) {
          stopForServer()
          return@launch
        }
        // The cache can be as large as the model. A killed app leaves it behind.
        appContext.cacheDir.listFiles { file -> file.name.startsWith(CACHE_DIR_PREFIX) }?.forEach(::removeCache)
        val startMs = System.currentTimeMillis()
        val prefillSpeeds = mutableListOf<Double>()
        val decodeSpeeds = mutableListOf<Double>()
        val timesToFirstToken = mutableListOf<Double>()
        var firstInitTime = 0.0
        val nonFirstInitTimes = mutableListOf<Double>()
        val ownCacheDir = File(appContext.cacheDir, "$CACHE_DIR_PREFIX$startMs")
        if (!ownCacheDir.mkdir()) {
          throw IOException(appContext.getString(R.string.benchmark_error_cache))
        }
        benchmarkCacheDir = ownCacheDir
        val cacheDirPath = ownCacheDir.absolutePath
        Log.d(TAG, "Using benchmark cache dir: $cacheDirPath")
        val backend: Backend =
          when (accelerator.lowercase()) {
            "gpu" -> Backend.GPU()
            "npu",
            "tpu" -> Backend.NPU(nativeLibraryDir = NpuRuntime.libraryDir(appContext) { !isActive })
            else -> Backend.CPU()
          }
        val modelPath = model.getPath(context = appContext)
        CpuWeightCache.storageError(appContext, backend, File(modelPath), File(cacheDirPath), hasMediaParts = false)
          ?.let { throw IOException(it) }
        Log.noteWithState(TAG, "Benchmark of ${model.name} on $accelerator, $runCount runs, $prefillTokens + $decodeTokens tokens")
        for (i in 0 until runCount) {
          ensureActive()
          Log.d(TAG, "Start running #$i...")
          val benchmarkInfo =
            LiteRtEngineFactory.withNativeFlagScope(backend) {
              // The server can start between two runs, or stop again and still have its model in the
              // memory. It creates its engine under the same lock, so it cannot do that after this check.
              if (isServerActive() || ServerCleanupCoordinator.lastCleanup().let { it != null && it.count > 0 }) {
                null
              } else {
                benchmark(
                  modelPath = modelPath,
                  backend = backend,
                  prefillTokens = prefillTokens,
                  decodeTokens = decodeTokens,
                  cacheDir = cacheDirPath,
                  speculativeDecodingConfig = speculativeDecodingConfig(speculativeDecoding),
                )
              }
            }
          if (benchmarkInfo == null) {
            Log.w(TAG, "Benchmark stopped after $i of $runCount runs: the server uses a model")
            if (!isServerActive()) throw IOException(appContext.getString(R.string.error_previous_model_still_unloading))
            stopForServer()
            return@launch
          }
          ensureActive()
          Log.d(TAG, "Done #$i")

          val initTimeMs = benchmarkInfo.initTimeInSecond * 1000.0
          if (i == 0) {
            firstInitTime = initTimeMs
          } else {
            nonFirstInitTimes.add(initTimeMs)
          }
          prefillSpeeds.add(benchmarkInfo.lastPrefillTokensPerSecond)
          decodeSpeeds.add(benchmarkInfo.lastDecodeTokensPerSecond)
          timesToFirstToken.add(benchmarkInfo.timeToFirstTokenInSecond)

          // Mark finish for this run.
          _uiState.update { it.copy(completedRunCount = i + 1) }
        }
        val endMs = System.currentTimeMillis()

        val basicInfo =
          LlmBenchmarkBasicInfo.newBuilder()
            .setStartMs(startMs)
            .setEndMs(endMs)
            .setModelName(model.name)
            .setAccelerator(accelerator)
            .setPrefillTokens(prefillTokens)
            .setDecodeTokens(decodeTokens)
            .setNumberOfRuns(runCount)
            .setAppVersion(BuildConfig.VERSION_NAME)
            .setSpeculativeDecoding(speculativeDecoding)
            .build()
        val stats =
          LlmBenchmarkStats.newBuilder()
            .setPrefillSpeed(calculateValueSeries(prefillSpeeds))
            .setDecodeSpeed(calculateValueSeries(decodeSpeeds))
            .setTimeToFirstToken(calculateValueSeries(timesToFirstToken))
            .setFirstInitTimeMs(firstInitTime)
            .setNonFirstInitTimeMs(calculateValueSeries(nonFirstInitTimes))
            .build()

        val result =
          BenchmarkResult.newBuilder()
            .setLlmResult(
              LlmBenchmarkResult.newBuilder().setBasicInfo(basicInfo).setStats(stats).build()
            )
            .build()
        val newId = addBenchmarkResult(result = result)
        Log.d(TAG, "Benchmark completed: ${model.name}, $runCount runs, saved as $newId")
        collapseAll()
        setExpanded(id = newId, expanded = true)
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: Exception) {
        // A stopped library download exits the blocking code with an IOException.
        ensureActive()
        // A benchmark has no prompt of the user.
        Log.e(TAG, "Benchmark failed", EngineCreationException(e))
        val rawMsg = cleanUpLiteRtErrorMessage(e.message ?: appContext.getString(R.string.error_unknown))
        val userMsg = when {
          rawMsg.contains("Failed to create engine", ignoreCase = true) ->
            appContext.getString(R.string.benchmark_error_engine_init, appContext.getString(npuLabelResId))
          rawMsg.contains("out of memory", ignoreCase = true) || rawMsg.contains("OOM", ignoreCase = true) ->
            appContext.getString(R.string.benchmark_error_oom)
          else -> rawMsg
        }
        _uiState.update { it.copy(errorMessage = userMsg) }
      } finally {
        benchmarkCacheDir?.let(::removeCache)
      }
    }.invokeOnCompletion {
      // Also release the lock if the scope was cancelled before launch.
      _uiState.update { it.copy(running = false) }
      runLock.mutex.unlock()
    }
  }

  private fun removeCache(dir: File) {
    try {
      if (!dir.deleteRecursively()) Log.w(TAG, "Could not remove benchmark cache")
    } catch (e: SecurityException) {
      Log.w(TAG, "Benchmark cache cleanup denied", e)
    }
  }

  fun setShowResultsViewer(showResultsViewer: Boolean) {
    _uiState.update { state -> state.copy(showResultsViewer = showResultsViewer) }
  }

  fun addBenchmarkResult(result: BenchmarkResult): String {
    val storedResult = result.withStableBenchmarkId()
    val newId = storedResult.id
    val newEntry = BenchmarkResultInfo(
      benchmarkResult = storedResult,
      id = newId,
      basicInfoExpanded = true,
      statsExpanded = true,
    )
    // Add the new result to the beginning of the list.
    _uiState.update { state ->
      state.copy(results = listOf(newEntry) + state.results)
    }

    persistenceWriter.enqueue("add benchmark $newId") {
      addBenchmarkResult(storedResult)
      Log.d(TAG, "Benchmark result persisted to DataStore")
    }

    return newId
  }

  fun deleteBenchmarkResult(id: String) {
    val before = _uiState.getAndUpdate { state ->
      state.copy(
        results = state.results.filterNot { it.id == id },
        baselineResult = state.baselineResult?.takeUnless { it.id == id },
      )
    }
    if (before.results.any { it.id == id }) {
      persistenceWriter.enqueue("delete benchmark $id") { deleteBenchmarkResult(id = id) }
    } else {
      Log.w(TAG, "Benchmark result with id $id not found.")
    }
  }

  /** Whether the one-time "benchmark comparison help" sheet was already shown. */
  suspend fun isComparisonHelpSeen(): Boolean =
    protoDataStoreRepository.getHasSeenBenchmarkComparisonHelp()

  /** Marks the one-time "benchmark comparison help" sheet as shown. */
  suspend fun markComparisonHelpSeen() {
    protoDataStoreRepository.setHasSeenBenchmarkComparisonHelp(true)
  }

  fun setBaseline(id: String) {
    val before = _uiState.getAndUpdate { state ->
      val result = state.results.firstOrNull { it.id == id } ?: return@getAndUpdate state
      state.copy(baselineResult = result.takeUnless { state.baselineResult?.id == id })
    }
    if (before.results.none { it.id == id }) Log.w(TAG, "Benchmark result with id $id not found.")
  }

  fun clearBaseline() {
    _uiState.update { state -> state.copy(baselineResult = null) }
  }

  private fun updateResult(id: String, change: (BenchmarkResultInfo) -> BenchmarkResultInfo) {
    val before = _uiState.getAndUpdate { state ->
      val current = state.results.firstOrNull { it.id == id } ?: return@getAndUpdate state
      val updated = change(current)
      state.copy(
        results = state.results.map { if (it.id == id) updated else it },
        baselineResult = if (state.baselineResult?.id == id) updated else state.baselineResult,
      )
    }
    if (before.results.none { it.id == id }) Log.w(TAG, "Benchmark result with id $id not found.")
  }

  fun setExpanded(id: String, expanded: Boolean) = updateResult(id) {
    it.copy(expanded = expanded, basicInfoExpanded = expanded, statsExpanded = expanded)
  }

  fun setBasicInfoExpanded(id: String, expanded: Boolean) = updateResult(id) {
    it.copy(basicInfoExpanded = expanded)
  }

  fun setStatsExpanded(id: String, expanded: Boolean) = updateResult(id) {
    it.copy(statsExpanded = expanded)
  }

  fun expandAll() {
    _uiState.update { state ->
      state.copy(
        results = state.results.map {
          it.copy(expanded = true, statsExpanded = true, basicInfoExpanded = true)
        }
      )
    }
  }

  fun collapseAll() {
    _uiState.update { state ->
      state.copy(
        results = state.results.map {
          it.copy(expanded = false, statsExpanded = false, basicInfoExpanded = false)
        }
      )
    }
  }

  fun setAggregation(id: String, aggregation: Aggregation) = updateResult(id) {
    it.copy(aggregation = aggregation)
  }
}

internal fun calculateValueSeries(values: List<Double>): ValueSeries {
  if (values.isEmpty()) {
    return ValueSeries.getDefaultInstance()
  }

  val sortedValues = values.sorted()
  val size = sortedValues.size

  val min = sortedValues.first()
  val max = sortedValues.last()
  val avg = values.average()

  fun getPercentile(p: Double): Double {
    if (size == 1) return sortedValues[0]
    val index = p * (size - 1)
    val lower = floor(index).toInt()
    val upper = ceil(index).toInt()
    if (lower == upper) {
      return sortedValues[lower]
    }
    val weight = index - lower
    return sortedValues[lower] * (1 - weight) + sortedValues[upper] * weight
  }

  val median = getPercentile(0.5)
  val pct25 = getPercentile(0.25)
  val pct75 = getPercentile(0.75)

  return ValueSeries.newBuilder()
    .addAllValue(values)
    .setMin(min)
    .setMax(max)
    .setAvg(avg)
    .setMedium(median)
    .setPct25(pct25)
    .setPct75(pct75)
    .build()
}
