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

package com.ollitert.llm.server.common

import android.os.SystemClock
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.maxTokensInt
import com.ollitert.llm.server.data.prefs.thinkingBudgetTokens
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Singleton holding live server metrics. Written by [ServerService], read by the UI layer.
 */
object ServerMetrics {

  // Registry of session-scoped fields — reset together in onServerStopped().
  // New metrics declared with sessionFlow()/sessionAtomic() are automatically included.
  private val sessionFlowResets = mutableListOf<() -> Unit>()
  private val sessionAtomicResets = mutableListOf<() -> Unit>()

  private fun <T> sessionFlow(default: T): MutableStateFlow<T> {
    val flow = MutableStateFlow(default)
    sessionFlowResets.add { flow.value = default }
    return flow
  }

  private fun sessionAtomic(): AtomicLong {
    val atomic = AtomicLong(0)
    sessionAtomicResets.add { atomic.set(0) }
    return atomic
  }

  private val stateMachine = ServerLifecycleStateMachine()
  val lifecycleState: StateFlow<ServerLifecycleState> = stateMachine.state

  private val _status = MutableStateFlow(ServerStatus.STOPPED)
  val status: StateFlow<ServerStatus> = _status.asStateFlow()

  /**
   * The currently-loaded model name (set during server start, cleared on stop).
   * Distinct from [ServerPrefs.getDefaultModelName] which is the user's configured default that
   * auto-loads on next start. They diverge when: (1) server is stopped (activeModelName=null,
   * default still set), (2) keep-alive reload picks a different model.
   */
  private val _activeModelName = sessionFlow<String?>(null)
  val activeModelName: StateFlow<String?> = _activeModelName.asStateFlow()

  // Not a session flow, because this model stays loaded while the server changes its main model.
  private val _secondaryModel = MutableStateFlow<SecondaryModelState>(SecondaryModelState.None)
  val secondaryModel: StateFlow<SecondaryModelState> = _secondaryModel.asStateFlow()

  // App-level state — not reset on server stop, only on resetForTesting()
  private val _port = MutableStateFlow(SERVER_DEFAULT_PORT)
  val port: StateFlow<Int> = _port.asStateFlow()

  private val _bindAddress = sessionFlow<String?>(null)
  val bindAddress: StateFlow<String?> = _bindAddress.asStateFlow()

  // True when the server is reachable only via loopback (no Wi-Fi IP detected).
  // UI uses this to label the endpoint as "loopback only" so users know remote LAN
  // clients can't reach it but on-device clients (termux, aichat) can.
  private val _isLoopbackOnly = sessionFlow(false)
  val isLoopbackOnly: StateFlow<Boolean> = _isLoopbackOnly.asStateFlow()

  /** [SystemClock.elapsedRealtime] when the server entered RUNNING state, or 0 if stopped. */
  private val _startedAtElapsedMs = sessionFlow(0L)
  val startedAtElapsedMs: StateFlow<Long> = _startedAtElapsedMs.asStateFlow()

  private val _requestCount = sessionAtomic()
  private val _requestCountFlow = sessionFlow(0L)
  val requestCount: StateFlow<Long> = _requestCountFlow.asStateFlow()

  private val _tokensGenerated = sessionAtomic()
  private val _tokensGeneratedFlow = sessionFlow(0L)
  val tokensGenerated: StateFlow<Long> = _tokensGeneratedFlow.asStateFlow()

  private val _tokensIn = sessionAtomic()
  private val _tokensInFlow = sessionFlow(0L)
  val tokensIn: StateFlow<Long> = _tokensInFlow.asStateFlow()

  private val _lastLatencyMs = sessionFlow(0L)
  val lastLatencyMs: StateFlow<Long> = _lastLatencyMs.asStateFlow()

  private val _peakLatencyMs = sessionFlow(0L)
  val peakLatencyMs: StateFlow<Long> = _peakLatencyMs.asStateFlow()

  private val _totalLatencyMs = sessionAtomic()
  private val _latencyCount = sessionAtomic()
  private val _avgLatencyMs = sessionFlow(0L)
  val avgLatencyMs: StateFlow<Long> = _avgLatencyMs.asStateFlow()

  // Request modality counters
  private val _textRequests = sessionAtomic()
  private val _textRequestsFlow = sessionFlow(0L)
  val textRequests: StateFlow<Long> = _textRequestsFlow.asStateFlow()

  private val _imageRequests = sessionAtomic()
  private val _imageRequestsFlow = sessionFlow(0L)
  val imageRequests: StateFlow<Long> = _imageRequestsFlow.asStateFlow()

  private val _audioRequests = sessionAtomic()
  private val _audioRequestsFlow = sessionFlow(0L)
  val audioRequests: StateFlow<Long> = _audioRequestsFlow.asStateFlow()

  private val _embeddingMetrics = sessionFlow(EmbeddingMetrics())
  val embeddingMetrics: StateFlow<EmbeddingMetrics> = _embeddingMetrics.asStateFlow()

  /** Call this in addition to the common counters, such as [incrementRequestCount] and [addTokensIn]. */
  fun recordEmbeddingRequest(tokensIn: Long, durationMs: Long) = _embeddingMetrics.update {
    EmbeddingMetrics(it.requests + 1, it.tokensIn + tokensIn, durationMs, it.totalMs + durationMs)
  }

  private val _speechToTextMetrics = sessionFlow(SpeechMetrics())
  private val _textToSpeechMetrics = sessionFlow(SpeechMetrics())

  private fun speechMetricsOf(type: ModelType) = when (type) {
    ModelType.SPEECH_TO_TEXT -> _speechToTextMetrics
    ModelType.TEXT_TO_SPEECH -> _textToSpeechMetrics
    ModelType.CHAT, ModelType.EMBEDDING -> error("$type is not a type of speech model")
  }

  fun speechMetrics(type: ModelType): StateFlow<SpeechMetrics> = speechMetricsOf(type).asStateFlow()

  fun recordSpeechRequest(type: ModelType, audioMs: Long, durationMs: Long) = speechMetricsOf(type).update {
    SpeechMetrics(it.requests + 1, it.audioMs + audioMs, audioMs, durationMs, it.totalMs + durationMs)
  }

  // Anthropic /v1/messages requests — counted in addition to the modality counter so
  // operators can see how many of their text requests come through the Anthropic API
  // versus the OpenAI API. Bumped from the Anthropic handler, not from recordModality.
  private val _messagesRequests = sessionAtomic()
  private val _messagesRequestsFlow = sessionFlow(0L)
  val messagesRequests: StateFlow<Long> = _messagesRequestsFlow.asStateFlow()

  fun incrementMessagesRequests() {
    _messagesRequestsFlow.value = _messagesRequests.incrementAndGet()
  }

  // Time to first token (TTFB) tracking
  private val _lastTtfbMs = sessionFlow(0L)
  val lastTtfbMs: StateFlow<Long> = _lastTtfbMs.asStateFlow()

  private val _totalTtfbMs = sessionAtomic()
  private val _ttfbCount = sessionAtomic()
  private val _avgTtfbMs = sessionFlow(0L)
  val avgTtfbMs: StateFlow<Long> = _avgTtfbMs.asStateFlow()

  // Per-request decode speed (tokens/sec for last completed request)
  private val _lastDecodeSpeed = sessionFlow(0.0)
  val lastDecodeSpeed: StateFlow<Double> = _lastDecodeSpeed.asStateFlow()

  // Peak decode speed — highest decode speed seen since server start
  private val _peakDecodeSpeed = sessionFlow(0.0)
  val peakDecodeSpeed: StateFlow<Double> = _peakDecodeSpeed.asStateFlow()

  // Prefill speed — input tokens processed per second (inputTokens / ttfbSeconds)
  private val _lastPrefillSpeed = sessionFlow(0.0)
  val lastPrefillSpeed: StateFlow<Double> = _lastPrefillSpeed.asStateFlow()

  // Inter-Token Latency — average ms between consecutive output tokens
  private val _lastItlMs = sessionFlow(0.0)
  val lastItlMs: StateFlow<Double> = _lastItlMs.asStateFlow()

  // Context utilization — last request's input tokens as % of model's max context window.
  // Displayed on the Status screen; uses estimated token counts (charLen / 4).
  private val _lastContextUtilization = sessionFlow(0.0)
  val lastContextUtilization: StateFlow<Double> = _lastContextUtilization.asStateFlow()

  // Cumulative timing counters for Prometheus /metrics endpoint (mirrors llama.cpp approach).
  // These track total wall-clock time spent in prefill and decode phases across all requests.
  private val _totalPrefillMs = sessionAtomic()
  val totalPrefillMs: Long get() = _totalPrefillMs.get()

  private val _totalDecodeMs = sessionAtomic()
  val totalDecodeMs: Long get() = _totalDecodeMs.get()

  // Error tracking — aggregate + per-category for Prometheus labeled metrics
  private val _errorCount = sessionAtomic()
  private val _errorCountFlow = sessionFlow(0L)
  val errorCount: StateFlow<Long> = _errorCountFlow.asStateFlow()

  private val _modelLoadErrors = sessionAtomic()
  private val _modelLoadErrorsFlow = sessionFlow(0L)
  val modelLoadErrors: StateFlow<Long> = _modelLoadErrorsFlow.asStateFlow()

  private val _inferenceErrors = sessionAtomic()
  private val _inferenceErrorsFlow = sessionFlow(0L)
  val inferenceErrors: StateFlow<Long> = _inferenceErrorsFlow.asStateFlow()

  private val _networkErrors = sessionAtomic()
  private val _networkErrorsFlow = sessionFlow(0L)
  val networkErrors: StateFlow<Long> = _networkErrorsFlow.asStateFlow()

  private val _systemErrors = sessionAtomic()
  private val _systemErrorsFlow = sessionFlow(0L)
  val systemErrors: StateFlow<Long> = _systemErrorsFlow.asStateFlow()

  /** Model load (warm-up) time in milliseconds. */
  private val _modelLoadTimeMs = sessionFlow(0L)
  val modelLoadTimeMs: StateFlow<Long> = _modelLoadTimeMs.asStateFlow()

  /** Epoch seconds when the model finished loading. Used as `created` in /v1/models responses. */
  private val _modelCreatedAtEpoch = sessionFlow(0L)
  val modelCreatedAtEpoch: StateFlow<Long> = _modelCreatedAtEpoch.asStateFlow()

  /** [SystemClock.elapsedRealtime] when model loading started, or 0 if not loading. */
  private val _loadingStartedAtElapsedMs = sessionFlow(0L)
  val loadingStartedAtElapsedMs: StateFlow<Long> = _loadingStartedAtElapsedMs.asStateFlow()

  /** [SystemClock.elapsedRealtime] when an idle keep-alive model reload started, or 0 if not reloading. */
  private val _keepAliveReloadStartedAtElapsedMs = sessionFlow(0L)
  val keepAliveReloadStartedAtElapsedMs: StateFlow<Long> = _keepAliveReloadStartedAtElapsedMs.asStateFlow()

  /** Current model-load detail used to distinguish recovery from ordinary startup. */
  private val _modelLoadPhase = sessionFlow(ModelLoadPhase.STARTING)
  val modelLoadPhase: StateFlow<ModelLoadPhase> = _modelLoadPhase.asStateFlow()

  /** Size of the active model in bytes, or 0 if none. */
  private val _activeModelSize = sessionFlow(0L)
  val activeModelSize: StateFlow<Long> = _activeModelSize.asStateFlow()

  /** Active accelerator backend (e.g. "GPU", "CPU") for the loaded model, or null if none. */
  private val _activeAccelerator = sessionFlow<String?>(null)
  val activeAccelerator: StateFlow<String?> = _activeAccelerator.asStateFlow()

  // Mirrors model.isThinkingEnabled for UI observation. Updated in ServerService
  // after model load and after config changes (updateConfigValues).
  private val _thinkingEnabled = sessionFlow(false)
  val thinkingEnabled: StateFlow<Boolean> = _thinkingEnabled.asStateFlow()

  private val _speculativeDecodingEnabled = sessionFlow(false)
  val speculativeDecodingEnabled: StateFlow<Boolean> = _speculativeDecodingEnabled.asStateFlow()

  /** API-mutable inference values published as one immutable snapshot for compact consumers. */
  private val _inferenceSettings = sessionFlow(FloatingInferenceSettings())
  val inferenceSettings: StateFlow<FloatingInferenceSettings> = _inferenceSettings.asStateFlow()

  private val _mainModelType = sessionFlow(ModelType.CHAT)
  val mainModelType: StateFlow<ModelType> = _mainModelType.asStateFlow()

  /** The sizes of the main model if it is an embedding model, or null for another model. */
  private val _mainEmbeddingSettings = sessionFlow<EmbeddingSettings?>(null)
  val mainEmbeddingSettings: StateFlow<EmbeddingSettings?> = _mainEmbeddingSettings.asStateFlow()

  /** Human-readable error message when status is ERROR, or null. */
  private val _lastError = MutableStateFlow<String?>(null)
  val lastError: StateFlow<String?> = _lastError.asStateFlow()

  /** [lastError] for the diagnostic log, without text that a library or a client decides. */
  @Volatile
  var loggableLastError: String? = null
    get() = field.takeIf { lastError.value != null }
    private set

  /** Count of concurrent in-flight inference requests. */
  private val _inferringCount = AtomicInteger(0)

  /** True while at least one inference request is active. */
  private val _isInferring = sessionFlow(false)
  val isInferring: StateFlow<Boolean> = _isInferring.asStateFlow()

  // App-level state — not reset on server stop, only on resetForTesting()
  private val _availableUpdateVersion = MutableStateFlow<String?>(null)
  val availableUpdateVersion: StateFlow<String?> = _availableUpdateVersion.asStateFlow()

  /** URL of the GitHub Release page for the available update, or null. */
  private val _availableUpdateUrl = MutableStateFlow<String?>(null)
  val availableUpdateUrl: StateFlow<String?> = _availableUpdateUrl.asStateFlow()

  fun setAvailableUpdate(version: String?, url: String?) {
    _availableUpdateVersion.value = version
    _availableUpdateUrl.value = url
  }

  /**
   * True when the model was unloaded due to keep_alive idle timeout.
   * The server is still running (Ktor up, port bound) but the native Engine/Conversation
   * have been freed to reclaim RAM. The next inference request will auto-reload the model.
   *
   * Written by ModelLifecycle, read by the Status screen and the API.
   */
  private val _isIdleUnloaded = sessionFlow(false)
  val isIdleUnloaded: StateFlow<Boolean> = _isIdleUnloaded.asStateFlow()

  // ── Memory snapshot (updated periodically by UI-side polling) ──────────

  /** Native heap allocated bytes — dominated by LiteRT model weights. */
  private val _nativeHeapBytes = sessionFlow(0L)
  val nativeHeapBytes: StateFlow<Long> = _nativeHeapBytes.asStateFlow()

  /** JVM heap used bytes (totalMemory - freeMemory). */
  private val _appHeapUsedBytes = sessionFlow(0L)
  val appHeapUsedBytes: StateFlow<Long> = _appHeapUsedBytes.asStateFlow()

  /**
   * Total process PSS (Proportional Set Size) in bytes.
   * Includes JVM heap + native heap + mmap'd model pages resident in RAM.
   * This is the actual RAM footprint of the app — the same metric Android's
   * Settings > Apps > Memory shows. Measured via [android.os.Debug.getPss], see [MemoryReading].
   */
  private val _appTotalPssBytes = sessionFlow(0L)
  val appTotalPssBytes: StateFlow<Long> = _appTotalPssBytes.asStateFlow()

  /** Device available RAM from ActivityManager.MemoryInfo.availMem. */
  private val _deviceAvailRamBytes = sessionFlow(0L)
  val deviceAvailRamBytes: StateFlow<Long> = _deviceAvailRamBytes.asStateFlow()

  /** The RAM that the phone is sold with, see [MemoryReading]. */
  private val _deviceTotalRamBytes = sessionFlow(0L)
  val deviceTotalRamBytes: StateFlow<Long> = _deviceTotalRamBytes.asStateFlow()

  private fun applyLifecycleState(state: ServerLifecycleState) {
    when (state) {
      is ServerLifecycleState.Stopped -> {
        _lastError.value = null
      }
      is ServerLifecycleState.Starting -> {
        _port.value = state.port
        _activeModelName.value = state.modelName
        _loadingStartedAtElapsedMs.value = state.loadingStartedAtElapsedMs
        _lastError.value = null
        _modelLoadPhase.value = ModelLoadPhase.STARTING
      }
      is ServerLifecycleState.Running -> {
        _port.value = state.port
        _activeModelName.value = state.modelName
        _bindAddress.value = state.bindAddress
        _isLoopbackOnly.value = state.isLoopbackOnly
        _startedAtElapsedMs.value = state.startedAtElapsedMs
        _modelCreatedAtEpoch.value = state.startedAtMs / 1000
        _loadingStartedAtElapsedMs.value = 0L
        _lastError.value = null
        _isIdleUnloaded.value = state.isIdleUnloaded
        _modelLoadPhase.value = ModelLoadPhase.STARTING
      }
      is ServerLifecycleState.Error -> {
        _startedAtElapsedMs.value = 0L
        _loadingStartedAtElapsedMs.value = 0L
        _activeModelName.value = state.modelName
        _lastError.value = state.message
        _modelLoadPhase.value = ModelLoadPhase.STARTING
      }
    }
    _status.value = state.status
  }

  @Synchronized fun onServerStarting(port: Int, modelName: String?) {
    clearSecondaryModelError(modelName)
    applyLifecycleState(stateMachine.process(ServerLifecycleEvent.StartRequested(port, modelName)))
  }

  @Synchronized fun onServerRunning(bindAddress: String?, isLoopbackOnly: Boolean = bindAddress == null) {
    applyLifecycleState(stateMachine.process(ServerLifecycleEvent.RunningEntered(bindAddress, isLoopbackOnly)))
  }

  /** The device got another address while the server runs. */
  @Synchronized fun onAddressChanged(bindAddress: String, isLoopbackOnly: Boolean) {
    if (stateMachine.state.value is ServerLifecycleState.Running) onServerRunning(bindAddress, isLoopbackOnly)
  }

  @Synchronized fun onServerStopped(preserveError: Boolean = false) {
    val current = stateMachine.state.value
    val finalState = if (preserveError && current is ServerLifecycleState.Error) {
      current
    } else {
      stateMachine.process(ServerLifecycleEvent.StopRequested)
    }
    _inferringCount.set(0)
    sessionAtomicResets.forEach { it() }
    sessionFlowResets.forEach { it() }
    applyLifecycleState(finalState)
    // A retained failure does not mean that its model is still held by the service.
    if (preserveError) _activeModelName.value = null
  }

  /** A [message] with the text of an exception needs its own [loggableMessage]. */
  @Synchronized fun onServerError(message: String? = null, loggableMessage: String? = message) {
    loggableLastError = loggableMessage
    // Without a main model, it would wait forever.
    if (_secondaryModel.value is SecondaryModelState.Waiting) _secondaryModel.value = SecondaryModelState.None
    applyLifecycleState(stateMachine.process(ServerLifecycleEvent.ErrorOccurred(message)))
  }

  @Synchronized fun clearErrorIfModel(modelName: String) {
    clearSecondaryModelError(modelName)
    val next = stateMachine.process(ServerLifecycleEvent.ClearErrorIfModel(modelName))
    if (next is ServerLifecycleState.Stopped) {
      _status.value = ServerStatus.STOPPED
      _lastError.value = null
      _activeModelName.value = null
    }
  }

  @Synchronized fun setSecondaryModel(state: SecondaryModelState) {
    _secondaryModel.value = state
  }

  private fun clearSecondaryModelError(modelName: String?) {
    val second = _secondaryModel.value
    if (second is SecondaryModelState.Failed && second.modelName == modelName) _secondaryModel.value = SecondaryModelState.None
  }

  fun incrementRequestCount() {
    _requestCountFlow.value = _requestCount.incrementAndGet()
  }

  fun addTokens(count: Long) {
    _tokensGeneratedFlow.value = _tokensGenerated.addAndGet(count)
  }

  fun addTokensIn(count: Long) {
    _tokensInFlow.value = _tokensIn.addAndGet(count)
  }

  fun recordLatency(ms: Long) {
    _lastLatencyMs.value = ms
    // Synchronized: MutableStateFlow.value read-compare-write isn't atomic without explicit locking.
    synchronized(this) {
      if (ms > _peakLatencyMs.value) _peakLatencyMs.value = ms
    }
    val totalMs = _totalLatencyMs.addAndGet(ms)
    val count = _latencyCount.incrementAndGet()
    _avgLatencyMs.value = totalMs / count
  }

  fun recordModality(hasImages: Boolean, hasAudio: Boolean) {
    when {
      hasImages -> _imageRequestsFlow.value = _imageRequests.incrementAndGet()
      hasAudio -> _audioRequestsFlow.value = _audioRequests.incrementAndGet()
      else -> _textRequestsFlow.value = _textRequests.incrementAndGet()
    }
  }

  /** Increment both the aggregate and per-category error counters. */
  fun incrementErrorCount(category: ErrorCategory) {
    _errorCountFlow.value = _errorCount.incrementAndGet()
    when (category) {
      ErrorCategory.MODEL_LOAD -> _modelLoadErrorsFlow.value = _modelLoadErrors.incrementAndGet()
      ErrorCategory.INFERENCE -> _inferenceErrorsFlow.value = _inferenceErrors.incrementAndGet()
      ErrorCategory.NETWORK -> _networkErrorsFlow.value = _networkErrors.incrementAndGet()
      ErrorCategory.SYSTEM -> _systemErrorsFlow.value = _systemErrors.incrementAndGet()
    }
  }

  fun setActiveModelSize(bytes: Long) {
    _activeModelSize.value = bytes
  }

  fun setActiveAccelerator(accelerator: String?) {
    _activeAccelerator.value = accelerator
  }

  fun onCpuFallbackStarted() {
    _modelLoadPhase.value = ModelLoadPhase.RETRYING_CPU
  }

  fun setThinkingEnabled(enabled: Boolean) {
    _thinkingEnabled.value = enabled
  }

  fun setSpeculativeDecodingEnabled(enabled: Boolean) {
    _speculativeDecodingEnabled.value = enabled
  }

  /**
   * Publishes only the model values the REST configuration endpoint can alter.
   * The producer calls this after its existing validation/atomic config write succeeds.
   */
  fun setInferenceSettings(configValues: Map<String, Any>) {
    val thinkingEnabled = configValues[ConfigKeys.ENABLE_THINKING.id] as? Boolean
    _inferenceSettings.value = FloatingInferenceSettings(
      temperature = (configValues[ConfigKeys.TEMPERATURE.id] as? Number)?.toDouble(),
      maxTokens = configValues.maxTokensInt(),
      topK = (configValues[ConfigKeys.TOPK.id] as? Number)?.toInt(),
      topP = (configValues[ConfigKeys.TOPP.id] as? Number)?.toDouble(),
      thinkingEnabled = thinkingEnabled,
      // Report only an explicitly configured budget; absent means unbounded thinking.
      thinkingBudget = configValues.thinkingBudgetTokens(),
    )
  }

  /** @param embeddingSettings null for a model that is not an embedding model */
  fun setMainModel(type: ModelType, embeddingSettings: EmbeddingSettings? = null) {
    _mainModelType.value = type
    _mainEmbeddingSettings.value = embeddingSettings
  }

  fun recordModelLoadTime(ms: Long) {
    _modelLoadTimeMs.value = ms
  }

  /** Record time to first token in milliseconds. Values <= 0 are ignored. */
  fun recordTtfb(ms: Long) {
    if (ms <= 0) return
    _lastTtfbMs.value = ms
    val totalMs = _totalTtfbMs.addAndGet(ms)
    val count = _ttfbCount.incrementAndGet()
    _avgTtfbMs.value = totalMs / count
  }

  /**
   * Record per-request performance metrics derived from timing data.
   * Called once per completed request with all available timing info.
   *
   * @param inputTokens  estimated input token count via [estimateTokens]
   * @param outputTokens estimated output token count via [estimateTokens]
   * @param ttfbMs       time to first token (ms) — approximates prefill time
   * @param generationMs time from first token to last token (totalMs - ttfbMs)
   * @param maxContextTokens model's max context window size (0 if unknown)
   */
  fun recordInferenceMetrics(
    inputTokens: Long,
    outputTokens: Long,
    ttfbMs: Long,
    generationMs: Long,
    maxContextTokens: Long = 0,
  ) {
    // Accumulate cumulative timing for Prometheus counters
    if (ttfbMs > 0) _totalPrefillMs.addAndGet(ttfbMs)
    if (generationMs > 0) _totalDecodeMs.addAndGet(generationMs)

    // Decode speed: output tokens / generation time (excludes prefill)
    if (outputTokens > 0 && generationMs > 0) {
      val decodeSpeed = outputTokens.toDouble() / (generationMs.toDouble() / 1000.0)
      _lastDecodeSpeed.value = decodeSpeed
      synchronized(this) {
        if (decodeSpeed > _peakDecodeSpeed.value) _peakDecodeSpeed.value = decodeSpeed
      }
    }

    // Prefill speed: input tokens / TTFB (TTFB ≈ prefill time at HTTP layer)
    if (inputTokens > 0 && ttfbMs > 0) {
      _lastPrefillSpeed.value = inputTokens.toDouble() / (ttfbMs.toDouble() / 1000.0)
    }

    // Inter-Token Latency: average ms between consecutive output tokens
    if (outputTokens > 1 && generationMs > 0) {
      _lastItlMs.value = generationMs.toDouble() / (outputTokens.toDouble() - 1)
    }

    // Context utilization: input tokens as % of max context window
    if (maxContextTokens > 0 && inputTokens > 0) {
      _lastContextUtilization.value = (inputTokens.toDouble() / maxContextTokens.toDouble()) * 100.0
    }
  }

  @Synchronized fun onInferenceStarted() {
    _inferringCount.incrementAndGet()
    _isInferring.value = true
    stateMachine.process(ServerLifecycleEvent.InferenceStarted)
  }

  @Synchronized fun onInferenceCompleted() {
    val count = _inferringCount.decrementAndGet().coerceAtLeast(0)
    if (count == 0) _inferringCount.set(0)
    _isInferring.value = count > 0
    if (count == 0) {
      stateMachine.process(ServerLifecycleEvent.InferenceCompleted)
    }
  }

  @Synchronized fun onModelIdleUnloaded() {
    _isIdleUnloaded.value = true
    stateMachine.process(ServerLifecycleEvent.ModelIdleUnloaded)
  }

  @Synchronized fun onModelReloadedFromIdle() {
    _isIdleUnloaded.value = false
    stateMachine.process(ServerLifecycleEvent.ModelReloadedFromIdle)
  }

  fun onKeepAliveReloadStarted() {
    _keepAliveReloadStartedAtElapsedMs.value = SystemClock.elapsedRealtime()
  }

  fun onKeepAliveReloadFinished() {
    _keepAliveReloadStartedAtElapsedMs.value = 0L
  }

  /**
   * Stores a [MemoryReading]. Comes from each /metrics request, and every few seconds from
   * [com.ollitert.llm.server.ui.navigation.OlliteRTBottomNavBar] while the app is open.
   */
  fun updateMemorySnapshot(
    nativeHeapBytes: Long,
    appHeapUsedBytes: Long,
    appTotalPssBytes: Long,
    deviceAvailRamBytes: Long,
    deviceTotalRamBytes: Long,
  ) {
    _nativeHeapBytes.value = nativeHeapBytes
    _appHeapUsedBytes.value = appHeapUsedBytes
    _appTotalPssBytes.value = appTotalPssBytes
    _deviceAvailRamBytes.value = deviceAvailRamBytes
    _deviceTotalRamBytes.value = deviceTotalRamBytes
  }

  /**
   * Reset ALL mutable state for test isolation.
   * Calls [onServerStopped] (which resets server-session state) then also resets
   * app-level state that [onServerStopped] intentionally preserves.
   */
  @Synchronized fun resetForTesting() {
    onServerStopped()
    stateMachine.reset()
    _secondaryModel.value = SecondaryModelState.None
    _availableUpdateVersion.value = null
    _availableUpdateUrl.value = null
    _port.value = SERVER_DEFAULT_PORT
  }
}
