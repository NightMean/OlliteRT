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
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.benchmark
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.cleanUpLiteRtErrorMessage
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.withStableBenchmarkId
import com.ollitert.llm.server.di.IoDispatcher
import com.ollitert.llm.server.proto.BenchmarkResult
import com.ollitert.llm.server.proto.LlmBenchmarkBasicInfo
import com.ollitert.llm.server.proto.LlmBenchmarkResult
import com.ollitert.llm.server.proto.LlmBenchmarkStats
import com.ollitert.llm.server.runtime.CpuWeightCache
import com.ollitert.llm.server.runtime.LiteRtEngineFactory
import com.ollitert.llm.server.runtime.speculativeDecodingConfig
import com.ollitert.llm.server.proto.ValueSeries
import com.ollitert.llm.server.data.repository.DefaultServerStateRepository
import com.ollitert.llm.server.data.repository.ServerStateRepository

import com.ollitert.llm.server.ui.common.npuLabelResId
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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

@HiltViewModel
class BenchmarkViewModel
@Inject
constructor(
  @param:ApplicationContext private val appContext: Context,
  val protoDataStoreRepository: ProtoDataStoreRepository,
  private val serverStateRepository: ServerStateRepository = DefaultServerStateRepository(),
  @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
  protected val _uiState = MutableStateFlow(BenchmarkUiState())
  val uiState = _uiState.asStateFlow()
  private val persistenceWriter = BenchmarkPersistenceWriter(
    repository = protoDataStoreRepository,
    scope = viewModelScope,
    dispatcher = ioDispatcher,
  ) { operation, error ->
    Log.e(TAG, "Benchmark persistence failed: $operation", error)
  }

  init {
    viewModelScope.launch(ioDispatcher) {
      val storedResults = protoDataStoreRepository.getAllBenchmarkResults()
      Log.d(TAG, "Loaded ${storedResults.size} benchmark results")
      setBenchmarkResults(results = storedResults)
      collapseAll()
    }
  }

  fun dismissServerConflictWarning() {
    _uiState.update { it.copy(serverConflictWarning = false) }
  }

  fun dismissError() {
    _uiState.update { it.copy(errorMessage = null) }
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
    val serverActive = serverStateRepository.status.value.let { it == ServerStatus.RUNNING || it == ServerStatus.LOADING }
    if (serverActive) {
      _uiState.update { it.copy(serverConflictWarning = true) }
      return
    }
    viewModelScope.launch(Dispatchers.Default) {
      setRunning(running = true)
      setRunProgress(completedRunCount = 0)
      setTotalRunCount(totalRunCount = runCount)
      setShowResultsViewer(showResultsViewer = true)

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

      // The cache can be as large as the model. A killed app leaves it behind.
      appContext.cacheDir.listFiles { file -> file.name.startsWith(CACHE_DIR_PREFIX) }?.forEach { it.deleteRecursively() }
      var benchmarkCacheDir: File? = null
      try {
      val startMs = System.currentTimeMillis()
      val prefillSpeeds = mutableListOf<Double>()
      val decodeSpeeds = mutableListOf<Double>()
      val timesToFirstToken = mutableListOf<Double>()
      var firstInitTime = 0.0
      val nonFirstInitTimes = mutableListOf<Double>()
      // Create a temporary cache dir to run benchmark in.
      val timestamp = System.currentTimeMillis()
      val ownCacheDir = File(appContext.cacheDir, "$CACHE_DIR_PREFIX$timestamp")
      if (ownCacheDir.mkdirs()) {
        benchmarkCacheDir = ownCacheDir
      } else {
        Log.e(TAG, "Failed to create benchmark cache directory: ${ownCacheDir.absolutePath}")
      }
      val cacheDirPath = (benchmarkCacheDir ?: appContext.cacheDir).absolutePath
      Log.d(TAG, "Using benchmark cache dir: $cacheDirPath")
      val backend: Backend =
        when (accelerator.lowercase()) {
          "gpu" -> Backend.GPU()
          "npu",
          "tpu" -> Backend.NPU(nativeLibraryDir = appContext.applicationInfo.nativeLibraryDir)
          else -> Backend.CPU()
        }
      val modelPath = model.getPath(context = appContext)
      CpuWeightCache.storageError(appContext, backend, File(modelPath), File(cacheDirPath), hasMediaParts = false)
        ?.let { throw IOException(it) }
      for (i in 0 until runCount) {
        Log.d(TAG, "Start running #$i...")
        val benchmarkInfo =
          LiteRtEngineFactory.withNativeFlagScope(backend) {
            benchmark(
              modelPath = modelPath,
              backend = backend,
              prefillTokens = prefillTokens,
              decodeTokens = decodeTokens,
              cacheDir = cacheDirPath,
              speculativeDecodingConfig = speculativeDecodingConfig(speculativeDecoding),
            )
          }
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
        setRunProgress(completedRunCount = i + 1)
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
        Log.e(TAG, "Benchmark failed: ${e.message}", e)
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
        benchmarkCacheDir?.deleteRecursively()
        setRunning(running = false)
      }
    }
  }

  fun setShowResultsViewer(showResultsViewer: Boolean) {
    _uiState.update { _uiState.value.copy(showResultsViewer = showResultsViewer) }
  }

  fun setRunning(running: Boolean) {
    _uiState.update { _uiState.value.copy(running = running) }
  }

  fun setTotalRunCount(totalRunCount: Int) {
    _uiState.update { _uiState.value.copy(totalRunCount = totalRunCount) }
  }

  fun setRunProgress(completedRunCount: Int) {
    _uiState.update { _uiState.value.copy(completedRunCount = completedRunCount) }
  }

  fun addBenchmarkResult(result: BenchmarkResult): String {
    val storedResult = result.withStableBenchmarkId()
    val newResults = _uiState.value.results.toMutableList()
    // Add the new result to the beginning of the list.
    val newId = storedResult.id
    newResults.add(
      0,
      BenchmarkResultInfo(
        benchmarkResult = storedResult,
        id = newId,
        basicInfoExpanded = true,
        statsExpanded = true,
      ),
    )
    _uiState.update { _uiState.value.copy(results = newResults) }

    persistenceWriter.enqueue("add benchmark $newId") {
      addBenchmarkResult(storedResult)
      Log.d(TAG, "Benchmark result persisted to DataStore")
    }

    return newId
  }

  fun setBenchmarkResults(results: List<BenchmarkResult>) {
    _uiState.update {
      _uiState.value.copy(
        results =
          results.map { result ->
            val storedResult = result.withStableBenchmarkId()
            BenchmarkResultInfo(
              benchmarkResult = storedResult,
              expanded = false,
              id = storedResult.id,
              basicInfoExpanded = false,
              statsExpanded = true,
            )
          }
      )
    }
  }

  fun deleteBenchmarkResult(id: String) {
    val newResults = _uiState.value.results.toMutableList()
    val index = newResults.indexOfFirst { it.id == id }
    if (index != -1) {
      val deletedResult = newResults.removeAt(index)
      _uiState.update { _uiState.value.copy(results = newResults) }
      if (deletedResult.id == uiState.value.baselineResult?.id) {
        _uiState.update { _uiState.value.copy(baselineResult = null) }
      }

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
    if (id == uiState.value.baselineResult?.id) {
      clearBaseline()
    } else {
      val result = _uiState.value.results.firstOrNull { it.id == id }
      if (result == null) {
        Log.w(TAG, "Benchmark result with id $id not found.")
        return
      }
      _uiState.update { _uiState.value.copy(baselineResult = result) }
    }
  }

  fun clearBaseline() {
    _uiState.update { _uiState.value.copy(baselineResult = null) }
  }

  fun setExpanded(id: String, expanded: Boolean) {
    val newResults = _uiState.value.results.toMutableList()
    val index = newResults.indexOfFirst { it.id == id }
    if (index != -1) {
      newResults[index] =
        newResults[index].copy(
          expanded = expanded,
          basicInfoExpanded = expanded,
          statsExpanded = expanded,
        )
      _uiState.update { _uiState.value.copy(results = newResults) }
    } else {
      Log.w(TAG, "Benchmark result with id $id not found.")
    }
  }

  fun setBasicInfoExpanded(id: String, expanded: Boolean) {
    val newResults = _uiState.value.results.toMutableList()
    val index = newResults.indexOfFirst { it.id == id }
    if (index != -1) {
      newResults[index] = newResults[index].copy(basicInfoExpanded = expanded)
      _uiState.update { _uiState.value.copy(results = newResults) }
    } else {
      Log.w(TAG, "Benchmark result with id $id not found.")
    }
  }

  fun setStatsExpanded(id: String, expanded: Boolean) {
    val newResults = _uiState.value.results.toMutableList()
    val index = newResults.indexOfFirst { it.id == id }
    if (index != -1) {
      newResults[index] = newResults[index].copy(statsExpanded = expanded)
      _uiState.update { _uiState.value.copy(results = newResults) }
    } else {
      Log.w(TAG, "Benchmark result with id $id not found.")
    }
  }

  fun expandAll() {
    val newResults = _uiState.value.results.toMutableList()
    for (i in newResults.indices) {
      newResults[i] =
        newResults[i].copy(expanded = true, statsExpanded = true, basicInfoExpanded = true)
    }
    _uiState.update { _uiState.value.copy(results = newResults) }
  }

  fun collapseAll() {
    val newResults = _uiState.value.results.toMutableList()
    for (i in newResults.indices) {
      newResults[i] =
        newResults[i].copy(expanded = false, statsExpanded = false, basicInfoExpanded = false)
    }
    _uiState.update { _uiState.value.copy(results = newResults) }
  }

  fun setAggregation(id: String, aggregation: Aggregation) {
    val newResults = _uiState.value.results.toMutableList()
    val index = newResults.indexOfFirst { it.id == id }
    if (index >= 0) {
      newResults[index] = newResults[index].copy(aggregation = aggregation)
      if (uiState.value.baselineResult?.id == newResults[index].id) {
        _uiState.update { _uiState.value.copy(baselineResult = newResults[index]) }
      }
    }
    _uiState.update { _uiState.value.copy(results = newResults) }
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
