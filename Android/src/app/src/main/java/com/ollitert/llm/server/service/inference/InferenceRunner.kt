/*
 * Copyright 2025 Google LLC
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

package com.ollitert.llm.server.service.inference

import com.ollitert.llm.server.service.thermal.ThermalGuard

import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.maxContextTokens
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*
import com.ollitert.llm.server.service.http.*
import android.content.Context
import android.os.SystemClock
import androidx.annotation.WorkerThread
import com.google.ai.edge.litertlm.Contents
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.prefs.BLOCKING_TIMEOUT_SECONDS
import com.ollitert.llm.server.data.prefs.CHAT_COMPLETIONS_TIMEOUT_SECONDS
import com.ollitert.llm.server.data.model.CancelSource
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_SHORT_CHARS
import com.ollitert.llm.server.data.prefs.LOG_STREAMING_PREVIEW_DEBOUNCE_MS
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.RESPONSES_TIMEOUT_SECONDS
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.prefs.SSE_PING_INTERVAL_MS
import com.ollitert.llm.server.data.prefs.STREAM_OUTER_TIMEOUT_SAFETY_BUFFER_SECONDS
import com.ollitert.llm.server.data.prefs.WARMUP_MESSAGE
import com.ollitert.llm.server.data.model.llmSupportAudio
import com.ollitert.llm.server.data.model.llmSupportImage
import com.ollitert.llm.server.data.prefs.maxTokensInt
import com.ollitert.llm.server.runtime.AnswerEnd
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.service.formats.AnthropicMessagesFormat
import com.ollitert.llm.server.service.formats.ChatCompletionsFormat
import com.ollitert.llm.server.service.formats.CompletionsFormat
import com.ollitert.llm.server.service.formats.ResponsesApiFormat
import com.ollitert.llm.server.service.formats.StreamingFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Result of a blocking run. [text] is null when the run failed, and [error] tells why.
 * [thinking] stays apart from the answer so that stop sequences and tool-call parsing
 * see only the answer.
 */
internal data class LlmRunResult(
  val text: String?,
  val error: String?,
  val thinking: String? = null,
  val generatedChunks: Int = 0,
  val ttfbMs: Long = 0L,
  val totalMs: Long = 0L,
  val errorKind: ErrorKind? = null,
  /** Null if the runtime did not tell how it ended the answer. */
  val answerEnd: AnswerEnd? = null,
) {
  /** Adds the thinking in front of [answer] in the format that OpenAI-style clients get. */
  fun withThinking(answer: String): String =
    if (thinking.isNullOrEmpty()) answer else "<think>$thinking</think>$answer"
}

/**
 * Executes LLM inference (blocking and streaming) against a loaded model.
 * Handles model re-initialization for vision/audio, token counting, timeout,
 * tool call detection, stop sequences, and performance metrics recording.
 *
 * Separated from ServerService/KtorServer to isolate inference execution
 * from HTTP routing, service lifecycle, and notification concerns.
 *
 * Dependencies:
 * - [executor] / [inferenceLock]: serialized single-thread inference from ServerService
 * - [context]: for reading SharedPreferences (ServerPrefs)
 * - Callbacks for logging and system instruction — avoids coupling to the Service class
 * - Singletons: [ServerMetrics], [RequestLogStore], [ServerLlmModelHelper], [InferenceGateway],
 *   [ResponseRenderer], [PayloadBuilders], [ToolCallParser], [ErrorSuggestions]
 */
class InferenceRunner(
  private val context: Context,
  private val executor: ExecutorService,
  private val inferenceLock: Any,
  private val logEvent: (String) -> Unit,
  private val emitDebugStackTrace: (Throwable, source: String, modelName: String?) -> Unit,
  private val buildSystemInstruction: (modelName: String) -> Contents?,
  thermalGuard: ThermalGuard,
) {

  private val runtimeHealth = InferenceRuntimeHealth(thermalGuard)

  fun hasActiveWork(): Boolean = runtimeHealth.hasActiveWork()

  fun isQuarantined(): Boolean = runtimeHealth.isQuarantined()

  private val streamingCoordinator = InferenceStreamingCoordinator(
    context = context,
    executor = executor,
    inferenceLock = inferenceLock,
    logEvent = logEvent,
    emitDebugStackTrace = emitDebugStackTrace,
    buildSystemInstruction = buildSystemInstruction,
    runtimeHealth = runtimeHealth,
  )

  private fun reinitIfNeeded(
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
  ): String? = InferenceModelPreparer.reinitIfNeeded(
    context = context,
    model = model,
    supportImage = supportImage,
    supportAudio = supportAudio,
    buildSystemInstruction = buildSystemInstruction,
  )

  // ── Blocking inference ───────────────────────────────────────────────────

  /**
   * Run a single blocking inference pass.
   *
   * Called by endpoint handlers for non-streaming /generate, /v1/chat/completions,
   * /v1/completions, and /v1/responses.
   */
  internal suspend fun runLlm(
    model: Model,
    prompt: String,
    requestId: String,
    endpoint: String,
    timeoutSeconds: Long = BLOCKING_TIMEOUT_SECONDS,
    // For token counts, when the runtime gets a part of the prompt separately.
    countedPrompt: String? = null,
    images: List<ByteArray> = emptyList(),
    audioClips: List<ByteArray> = emptyList(),
    eagerVisionInit: Boolean = false,
    logId: String? = null,
    configSnapshot: Map<String, Any>? = null,
    prefs: RequestPrefsSnapshot? = null,
    schemaInjectionProviders: List<com.google.ai.edge.litertlm.ToolProvider> = emptyList(),
    schemaInjectionMessages: List<com.google.ai.edge.litertlm.Message> = emptyList(),
    onNativeToolCalls: ((List<ToolCall>) -> Unit)? = null,
    // When true the per-model system prompt is suppressed — the request body already
    // carries an explicit system prompt (Anthropic /v1/messages `system` field) and we
    // do not want both layered.
    suppressPerModelSystem: Boolean = false,
    // Per-request thinking override. null = use the model's persisted setting; true/false
    // forces thinking on/off for this request only. Forced-on requests on a model that
    // does NOT support thinking are silently downgraded to off (the capability gate wins).
    enableThinkingOverride: Boolean? = null,
    // KV-cache reuse: when non-null, dispatch via Message.user(text) on the existing
    // Conversation (skipping resetConversation) so the SDK only prefills the new turn.
    incrementalUserText: String? = null,
    conversationCacheGeneration: Long? = null,
    prepareConversation: (() -> ConversationPreparation)? = null,
    // Non-null = natively constrain the response to this JSON schema (constrained decoding).
    responseFormatSchema: String? = null,
    thinkingBudgetTokens: Int? = null,
    frequencyPenalty: Double? = null,
    presencePenalty: Double? = null,
    // No default: a caller that forgets the limit must not compile.
    maxOutputToken: Int?,
    isWarmup: Boolean = false,
  ): LlmRunResult {
    if (!isWarmup) {
      // Track input tokens (rough estimate: ~4 chars per token)
      ServerMetrics.addTokensIn(estimateTokensLong(countedPrompt ?: prompt))
      ServerMetrics.recordModality(hasImages = images.isNotEmpty(), hasAudio = audioClips.isNotEmpty())
    }

    val supportImage = model.llmSupportImage && (images.isNotEmpty() || eagerVisionInit)
    val supportAudio = model.llmSupportAudio

    val cancellationBridge = RequestCancellationBridge()
    val cancelSource = AtomicReference<CancelSource?>(null)
    val inferenceActuallyStarted = AtomicBoolean(false)
    // Register cancel callback before any lock acquisition so queued requests are cancellable.
    if (logId != null) {
      RequestLogStore.registerCancellation(logId) { source ->
        cancelSource.compareAndSet(null, source)
        cancellationBridge.request() != CancellationRequestStatus.REJECTED
      }
    }

    val session = ConversationDispatchSession(
      context = context,
      debugLogTag = TAG,
      incrementalReuseLabel = "INCREMENTAL_REUSE_BLOCKING",
      model = model,
      requestId = requestId,
      images = images,
      audioClips = audioClips,
      supportImage = supportImage,
      supportAudio = supportAudio,
      enableThinkingOverride = enableThinkingOverride,
      suppressPerModelSystem = suppressPerModelSystem,
      buildSystemInstruction = buildSystemInstruction,
      configSnapshot = configSnapshot,
      incrementalUserText = incrementalUserText,
      conversationCacheGeneration = conversationCacheGeneration,
      prepareConversation = prepareConversation,
      schemaInjectionProviders = schemaInjectionProviders,
      schemaInjectionMessages = schemaInjectionMessages,
      reinitIfNeeded = { reinitIfNeeded(model, supportImage, supportAudio) },
      logId = logId,
      responseFormatSchema = responseFormatSchema,
      thinkingBudgetTokens = thinkingBudgetTokens,
      frequencyPenalty = frequencyPenalty,
      presencePenalty = presencePenalty,
      maxOutputToken = maxOutputToken,
    )

    val result = InferenceGateway.execute(
      prompt = prompt,
      timeoutSeconds = timeoutSeconds,
      executor = executor,
      inferenceLock = inferenceLock,
      resetConversation = {
        session.resetConversation(cancellationBridge.cancellationWasAccepted()) {
          inferenceActuallyStarted.set(true)
          ServerMetrics.onInferenceStarted()
        }
      },
      runInference = session::runInference,
      cancelInference = { ServerLlmModelHelper.stopResponse(model) },
      recoverConversation = session::recoverConversation,
      onInferenceFinished = {
        if (inferenceActuallyStarted.get()) ServerMetrics.onInferenceCompleted()
      },
      elapsedMs = { SystemClock.elapsedRealtime() },
      onCaughtThrowable = { t -> emitDebugStackTrace(t, "execute", model.name) },
      onExecutionReady = cancellationBridge::attach,
      isWarmup = isWarmup,
      runtimeHealth = runtimeHealth,
    )
    if (logId != null) RequestLogStore.unregisterCancellation(logId)

    val nativeCalls = session.capturedNativeToolCalls.get()
    val convertedNativeCalls = if (nativeCalls.isNullOrEmpty()) emptyList() else SchemaInjectionBridge.convertNativeToolCalls(nativeCalls)
    if (convertedNativeCalls.isNotEmpty()) onNativeToolCalls?.invoke(convertedNativeCalls)

    if (result.error == "client_disconnected") {
      return handleCancellation(result, logId, requestId, endpoint, prefs, logSuffix = "client_disconnected=true", returnMessage = "Client disconnected")
    }

    if (cancellationBridge.cancellationWasAccepted()) {
      val byServer = cancelSource.get() == CancelSource.SERVER
      return handleCancellation(
        result, logId, requestId, endpoint, prefs,
        logSuffix = if (byServer) "server_stopped=true" else "user_stopped=true",
        returnMessage = if (byServer) SERVER_STOPPED_MESSAGE else USER_STOPPED_MESSAGE,
      )
    }

    return if (result.error != null) {
      // Error counting is done by the caller after classifying the error via enrichLlmError()
      logEvent("request_error id=$requestId endpoint=$endpoint error=${InferenceMetricsCollector.loggableError(result.error, result.errorKind)} totalMs=${result.totalMs} ttfbMs=${result.ttfbMs} outputChars=${result.output?.length ?: 0}")
      LlmRunResult(text = null, error = result.error, errorKind = result.errorKind)
    } else {
      val outputLen = result.output?.length ?: 0
      val thinkingLen = result.thinking?.length ?: 0
      // Rough token estimate: ~4 chars per token (include thinking tokens + native tool-call args).
      val inputTokens = estimateTokensLong(countedPrompt ?: prompt)
      val outputTokens = estimateTokensLongByLength(outputLen) +
        estimateTokensLongByLength(thinkingLen) +
        estimateTokensLong(convertedNativeCalls.joinToString("") { it.function.arguments })
      val maxCtx = model.maxContextTokens?.toLong() ?: 0L
      if (!isWarmup) {
        ServerMetrics.addTokens(outputTokens)
        ServerMetrics.recordLatency(result.totalMs)
        ServerMetrics.recordTtfb(result.ttfbMs)
        if (result.ttfbMs > 0) {
          ServerMetrics.recordInferenceMetrics(inputTokens, outputTokens, result.ttfbMs, result.totalMs - result.ttfbMs, maxCtx)
        }
      }
      emitDebugInferenceLog(inputTokens, outputTokens, result.ttfbMs, result.totalMs - result.ttfbMs, result.totalMs, model.name, prefs)
      logEvent("request_done id=$requestId endpoint=$endpoint totalMs=${result.totalMs} ttfbMs=${result.ttfbMs} outputChars=$outputLen")
      LlmRunResult(
        text = result.output.orEmpty(),
        error = null,
        thinking = result.thinking,
        generatedChunks = result.generatedChunks,
        ttfbMs = result.ttfbMs,
        totalMs = result.totalMs,
        answerEnd = session.answerEnd.get(),
      )
    }
  }

  // ── Streaming events & state management ───────────────────────────────────
  // StreamEvent and StreamState are defined in InferenceStreamingLoop.kt

  // ── Streaming inference: /v1/responses ───────────────────────────────────

  internal fun streamLlm(
    model: Model,
    prompt: String,
    requestId: String,
    endpoint: String,
    timeoutSeconds: Long = RESPONSES_TIMEOUT_SECONDS,
    images: List<ByteArray> = emptyList(),
    audioClips: List<ByteArray> = emptyList(),
    logId: String? = null,
    configSnapshot: Map<String, Any>? = null,
    json: Json,
    tools: List<ToolSpec>? = null,
    prefs: RequestPrefsSnapshot? = null,
    schemaInjectionProviders: List<com.google.ai.edge.litertlm.ToolProvider> = emptyList(),
    schemaInjectionMessages: List<com.google.ai.edge.litertlm.Message> = emptyList(),
    suppressPerModelSystem: Boolean = false,
    enableThinkingOverride: Boolean? = null,
    prepareConversation: (() -> ConversationPreparation)? = null,
    maxOutputToken: Int?,
    countedPrompt: String = prompt,
  ): HttpResponse {
    val now = BridgeUtils.epochSeconds()
    val format = ResponsesApiFormat(model.name, now, json, tools, hasSchemaInjection = schemaInjectionProviders.isNotEmpty())
    return streamInference(
      model = model,
      prompt = prompt,
      requestId = requestId,
      endpoint = endpoint,
      format = format,
      timeoutSeconds = timeoutSeconds,
      images = images,
      audioClips = audioClips,
      logId = logId,
      configSnapshot = configSnapshot,
      prefs = prefs,
      schemaInjectionProviders = schemaInjectionProviders,
      schemaInjectionMessages = schemaInjectionMessages,
      suppressPerModelSystem = suppressPerModelSystem,
      enableThinkingOverride = enableThinkingOverride,
      prepareConversation = prepareConversation,
      maxOutputToken = maxOutputToken,
      countedPrompt = countedPrompt,
    )
  }

  // ── Streaming inference: /v1/chat/completions ────────────────────────────

  internal fun streamChatLlm(
    model: Model,
    prompt: String,
    requestId: String,
    endpoint: String,
    timeoutSeconds: Long = CHAT_COMPLETIONS_TIMEOUT_SECONDS,
    images: List<ByteArray> = emptyList(),
    audioClips: List<ByteArray> = emptyList(),
    logId: String? = null,
    includeUsage: Boolean = false,
    stopSequences: List<String>? = null,
    tools: List<ToolSpec>? = null,
    configSnapshot: Map<String, Any>? = null,
    json: Json,
    prefs: RequestPrefsSnapshot? = null,
    schemaInjectionProviders: List<com.google.ai.edge.litertlm.ToolProvider> = emptyList(),
    schemaInjectionMessages: List<com.google.ai.edge.litertlm.Message> = emptyList(),
    suppressPerModelSystem: Boolean = false,
    enableThinkingOverride: Boolean? = null,
    incrementalUserText: String? = null,
    conversationCacheGeneration: Long? = null,
    prepareConversation: (() -> ConversationPreparation)? = null,
    onConversationFinished: ConversationFinishedListener = { _, _, _ -> },
    // Non-null = natively constrain the response to this JSON schema (constrained decoding).
    responseFormatSchema: String? = null,
    thinkingBudgetTokens: Int? = null,
    frequencyPenalty: Double? = null,
    presencePenalty: Double? = null,
    maxOutputToken: Int?,
    countedPrompt: String = prompt,
    suppressThinkingOutput: Boolean = false,
  ): HttpResponse {
    val now = BridgeUtils.epochSeconds()
    val format = ChatCompletionsFormat(
      model.name,
      now,
      stopSequences,
      tools,
      json,
      includeUsage,
      hasSchemaInjection = schemaInjectionProviders.isNotEmpty(),
      suppressThinkingOutput = suppressThinkingOutput,
    )
    return streamInference(model, prompt, requestId, endpoint, format, timeoutSeconds, images, audioClips, logId, configSnapshot, prefs, schemaInjectionProviders, schemaInjectionMessages, suppressPerModelSystem, enableThinkingOverride, incrementalUserText, conversationCacheGeneration, prepareConversation, onConversationFinished, responseFormatSchema, thinkingBudgetTokens, frequencyPenalty, presencePenalty, maxOutputToken, countedPrompt)
  }

  // ── Streaming inference: /v1/completions ───────────────────────────────

  fun streamCompletions(
    model: Model,
    prompt: String,
    requestId: String,
    endpoint: String,
    timeoutSeconds: Long = CHAT_COMPLETIONS_TIMEOUT_SECONDS,
    logId: String? = null,
    includeUsage: Boolean = false,
    stopSequences: List<String>? = null,
    configSnapshot: Map<String, Any>? = null,
    json: Json,
    prefs: RequestPrefsSnapshot? = null,
    suppressPerModelSystem: Boolean = false,
    frequencyPenalty: Double? = null,
    presencePenalty: Double? = null,
    maxOutputToken: Int?,
    countedPrompt: String = prompt,
  ): HttpResponse {
    val now = BridgeUtils.epochSeconds()
    val format = CompletionsFormat(model.name, now, stopSequences, json, includeUsage)
    return streamInference(
      model = model,
      prompt = prompt,
      requestId = requestId,
      endpoint = endpoint,
      format = format,
      timeoutSeconds = timeoutSeconds,
      images = emptyList(),
      audioClips = emptyList(),
      logId = logId,
      configSnapshot = configSnapshot,
      prefs = prefs,
      suppressPerModelSystem = suppressPerModelSystem,
      frequencyPenalty = frequencyPenalty,
      presencePenalty = presencePenalty,
      maxOutputToken = maxOutputToken,
      countedPrompt = countedPrompt,
    )
  }

  // ── Streaming inference: /v1/messages (Anthropic) ───────────────────────

  internal fun streamMessagesLlm(
    model: Model,
    prompt: String,
    requestId: String,
    endpoint: String = "/v1/messages",
    timeoutSeconds: Long = CHAT_COMPLETIONS_TIMEOUT_SECONDS,
    images: List<ByteArray> = emptyList(),
    audioClips: List<ByteArray> = emptyList(),
    logId: String? = null,
    stopSequences: List<String>? = null,
    tools: List<ToolSpec>? = null,
    configSnapshot: Map<String, Any>? = null,
    prefs: RequestPrefsSnapshot? = null,
    schemaInjectionProviders: List<com.google.ai.edge.litertlm.ToolProvider> = emptyList(),
    schemaInjectionMessages: List<com.google.ai.edge.litertlm.Message> = emptyList(),
    suppressPerModelSystem: Boolean = false,
    enableThinkingOverride: Boolean? = null,
    requestModelId: String,
    incrementalUserText: String? = null,
    conversationCacheGeneration: Long? = null,
    prepareConversation: (() -> ConversationPreparation)? = null,
    onConversationFinished: ConversationFinishedListener = { _, _, _ -> },
    thinkingBudgetTokens: Int? = null,
    frequencyPenalty: Double? = null,
    presencePenalty: Double? = null,
    maxOutputToken: Int?,
    countedPrompt: String = prompt,
  ): HttpResponse {
    val format = AnthropicMessagesFormat(
      modelName = model.name,
      requestModelId = requestModelId,
      stopSequences = stopSequences,
      tools = tools,
      hasSchemaInjection = schemaInjectionProviders.isNotEmpty(),
      estimatedInputTokens = estimateTokens(countedPrompt),
      requestId = requestId,
    )
    return streamInference(
      model, prompt, requestId, endpoint, format, timeoutSeconds, images, audioClips,
      logId, configSnapshot, prefs, schemaInjectionProviders, schemaInjectionMessages,
      suppressPerModelSystem, enableThinkingOverride, incrementalUserText,
      conversationCacheGeneration,
      prepareConversation,
      onConversationFinished,
      responseFormatSchema = null, // Anthropic /v1/messages has no response_format concept
      thinkingBudgetTokens = thinkingBudgetTokens,
      frequencyPenalty = frequencyPenalty,
      presencePenalty = presencePenalty,
      maxOutputToken = maxOutputToken,
      countedPrompt = countedPrompt,
    )
  }

  // ── Unified streaming implementation ────────────────────────────────────

  private fun streamInference(
    model: Model,
    prompt: String,
    requestId: String,
    endpoint: String,
    format: StreamingFormat,
    timeoutSeconds: Long,
    images: List<ByteArray>,
    audioClips: List<ByteArray>,
    logId: String?,
    configSnapshot: Map<String, Any>?,
    prefs: RequestPrefsSnapshot? = null,
    schemaInjectionProviders: List<com.google.ai.edge.litertlm.ToolProvider> = emptyList(),
    schemaInjectionMessages: List<com.google.ai.edge.litertlm.Message> = emptyList(),
    suppressPerModelSystem: Boolean = false,
    enableThinkingOverride: Boolean? = null,
    incrementalUserText: String? = null,
    conversationCacheGeneration: Long? = null,
    prepareConversation: (() -> ConversationPreparation)? = null,
    onConversationFinished: ConversationFinishedListener = { _, _, _ -> },
    responseFormatSchema: String? = null,
    thinkingBudgetTokens: Int? = null,
    frequencyPenalty: Double? = null,
    presencePenalty: Double? = null,
    maxOutputToken: Int?,
    countedPrompt: String = prompt,
  ): HttpResponse = streamingCoordinator.streamInference(
    model = model,
    prompt = prompt,
    countedPrompt = countedPrompt,
    requestId = requestId,
    endpoint = endpoint,
    format = format,
    timeoutSeconds = timeoutSeconds,
    images = images,
    audioClips = audioClips,
    logId = logId,
    configSnapshot = configSnapshot,
    prefs = prefs,
    schemaInjectionProviders = schemaInjectionProviders,
    schemaInjectionMessages = schemaInjectionMessages,
    suppressPerModelSystem = suppressPerModelSystem,
    enableThinkingOverride = enableThinkingOverride,
    incrementalUserText = incrementalUserText,
    conversationCacheGeneration = conversationCacheGeneration,
    prepareConversation = prepareConversation,
    onConversationFinished = onConversationFinished,
    responseFormatSchema = responseFormatSchema,
    thinkingBudgetTokens = thinkingBudgetTokens,
    frequencyPenalty = frequencyPenalty,
    presencePenalty = presencePenalty,
    maxOutputToken = maxOutputToken,
  )

  // ── Cancellation helper ──────────────────────────────────────────────────

  private fun handleCancellation(
    result: InferenceResult,
    logId: String?,
    requestId: String,
    endpoint: String,
    prefs: RequestPrefsSnapshot?,
    logSuffix: String,
    returnMessage: String,
  ): LlmRunResult = InferenceWarmupHelper.handleCancellation(
    context = context,
    result = result,
    logId = logId,
    requestId = requestId,
    endpoint = endpoint,
    prefs = prefs,
    logSuffix = logSuffix,
    returnMessage = returnMessage,
    logEvent = logEvent,
  )

  // ── Warmup ───────────────────────────────────────────────────────────────

  /**
   * Warm up the model with a short test inference.
   * Used during model loading to pre-fill caches and verify the model works.
   */
  // Safe to use runBlocking: only called from OlliteRT-ModelLoad thread, never main thread.
  @WorkerThread
  fun warmUpModel(model: Model): Boolean {
    return InferenceWarmupHelper.warmUpModel(context, model) { m, p, reqId, ep, timeout, eagerVision ->
      runLlm(m, p, reqId, ep, timeoutSeconds = timeout, eagerVisionInit = eagerVision, maxOutputToken = null, isWarmup = true)
    }
  }

  // ── Verbose debug logging ────────────────────────────────────────────────

  /**
   * Emit verbose debug log entries for per-request timing and memory usage.
   * Only logs when the verbose debug toggle is enabled in Settings.
   */
  private fun emitDebugInferenceLog(
    inputTokens: Long,
    outputTokens: Long,
    ttfbMs: Long,
    generationMs: Long,
    totalMs: Long,
    modelName: String?,
    prefs: RequestPrefsSnapshot? = null,
  ) {
    if (modelName != null) {
      InferenceMetricsCollector.logVerboseInferenceDetails(
        context = context,
        prefs = prefs,
        modelName = modelName,
        inputTokens = inputTokens.toInt(),
        outputTokens = outputTokens.toInt(),
        ttfbMs = ttfbMs,
        generationMs = generationMs,
        totalMs = totalMs,
      )
    }
  }

  companion object {
    private const val TAG = "OlliteRT.Inference"

    internal const val USER_STOPPED_MESSAGE = "Generation stopped by user in OlliteRT"

    /** For a server stop, a reload or a model switch. */
    internal const val SERVER_STOPPED_MESSAGE =
      "The server stopped or changed the model before the answer was complete. Send the request again."

    /**
     * Truncates model output at the first occurrence of any stop sequence.
     * Returns (truncated text, was truncation applied, the stop string that matched
     * — null when nothing matched). The matched string is needed by the Anthropic
     * /v1/messages response, which echoes it back in the `stop_sequence` field.
     */
    fun applyStopSequences(text: String, stopSequences: List<String>?): Triple<String, Boolean, String?> =
      InferenceStopCondition.applyStopSequences(text, stopSequences)

    /**
     * Injects a JSON mode instruction into the prompt when response_format is requested.
     */
    fun applyResponseFormat(prompt: String, responseFormat: ResponseFormat?): String =
      InferenceStopCondition.applyResponseFormat(prompt, responseFormat)

    /**
     * Classify an opaque LLM error string and return the enriched message with a
     * recovery suggestion appended (if one is available for the classified error kind).
     *
     * Also returns the [ErrorKind] so callers can use it for metrics and API responses.
     */
    fun enrichLlmError(error: String, context: Context, kind: ErrorKind? = null): Pair<String, ErrorKind> =
      InferenceMetricsCollector.enrichLlmError(error, context, kind)

    /**
     * Extract actual token counts from LiteRT error messages.
     * Only for the error of the runtime itself, because a reply can quote the request.
     * Returns (actualInputTokens, maxContextTokens) or null if not a context overflow error.
     */
    fun extractActualTokenCounts(error: String): Pair<Long, Long>? =
      InferenceMetricsCollector.extractActualTokenCounts(error)
  }
}
