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

import android.content.Context
import com.ollitert.llm.server.diagnostics.Log
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isThinkingEnabled
import com.ollitert.llm.server.data.model.llmSupportThinking
import com.ollitert.llm.server.data.prefs.thinkingBudgetTokens
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.AnswerEnd
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import java.util.concurrent.atomic.AtomicReference

/** Starts the error of a request whose model did not load. */
internal const val MODEL_INIT_FAILED = "model_init_failed:"

/**
 * The runtime refuses a message before it starts when it cannot make a grammar from the tools. The
 * reason is in many texts, such as "Invalid tool name", so this accepts each invalid argument.
 */
private val TOOL_GRAMMAR_FAILURE =
  Regex("^Failed to start nativeSendMessageAsync: (?:INVALID_ARGUMENT|INTERNAL: Failed to create LLGuidance constraint): ")

/**
 * Shared per-request dispatch state used by BOTH the blocking path
 * ([InferenceRunner.runLlm]) and the streaming path
 * ([InferenceStreamingCoordinator.streamInference]).
 *
 * Owns the request-scoped mutable state that must stay consistent across the
 * `resetConversation` / `runInference` / `recoverConversation` lifecycle hooks handed
 * to [InferenceGateway]: thinking-mode resolution, per-request sampler
 * settings, KV-cache incremental-reuse preparation, native tool-call capture,
 * and the system-instruction resolution rules. Extracting it here guarantees the two
 * execution paths cannot drift apart semantically.
 *
 * One instance per HTTP request. `resetConversation` and `recoverConversation` run
 * under the inference lock (invoked by the gateway); `capturedNativeToolCalls` is
 * atomic because it bridges the executor thread and the HTTP coroutine.
 */
internal class ConversationDispatchSession(
  private val context: Context,
  private val debugLogTag: String,
  private val incrementalReuseLabel: String,
  private val model: Model,
  private val requestId: String,
  private val images: List<ByteArray>,
  private val audioClips: List<ByteArray>,
  private val supportImage: Boolean,
  private val supportAudio: Boolean,
  enableThinkingOverride: Boolean?,
  private val suppressPerModelSystem: Boolean,
  private val buildSystemInstruction: (modelName: String) -> Contents?,
  private val configSnapshot: Map<String, Any>?,
  incrementalUserText: String?,
  conversationCacheGeneration: Long?,
  private val prepareConversation: (() -> ConversationPreparation)?,
  private val schemaInjectionProviders: List<com.google.ai.edge.litertlm.ToolProvider>,
  private val schemaInjectionMessages: List<com.google.ai.edge.litertlm.Message>,
  private val reinitIfNeeded: () -> String?,
  private val logId: String?,
  // Non-null = natively constrain the response to this JSON schema for this session.
  private val responseFormatSchema: String? = null,
  // Reasoning token budget override (Anthropic thinking.budget_tokens). Implies
  // thinking enabled for this turn via the native ThinkingConfig channel.
  private val thinkingBudgetTokens: Int? = null,
  // OpenAI frequency/presence penalties applied natively for this session.
  private val frequencyPenalty: Double? = null,
  private val presencePenalty: Double? = null,
  // Per-turn output token cap applied natively for this session.
  private val maxOutputToken: Int? = null,
) {
  /**
   * Per-request thinking override resolved against model capability. Forced-on requests
   * on a model without thinking support are silently downgraded to off (capability wins).
   * A positive per-request thinking budget implies thinking enabled unless explicitly disabled.
   */
  val enableThinking: Boolean =
    if (model.llmSupportThinking) {
      enableThinkingOverride
        ?: if (thinkingBudgetTokens != null && thinkingBudgetTokens > 0) true else model.isThinkingEnabled
    } else {
      false
    }

  // Pass an explicit Boolean (not a String) for both true and false on thinking-capable
  // models so Jinja templates whose default is true when undefined still disable thinking.
  val extraContext: Map<String, Any>?
    get() {
      val thinking = if (model.llmSupportThinking) mapOf("enable_thinking" to enableThinking) else emptyMap()
      return (preparedTemplateValues + thinking).ifEmpty { null }
    }

  /** Native tool calls captured during inference when schema injection is active. */
  val capturedNativeToolCalls = AtomicReference<List<com.google.ai.edge.litertlm.ToolCall>?>(null)

  /** How the runtime ended the answer. Null before the end, and after a stop or an error. */
  val answerEnd = AtomicReference<AnswerEnd?>(null)

  var preparedIncrementalUserText: String? = incrementalUserText
    private set
  var preparedCacheGeneration: Long? = conversationCacheGeneration
    private set
  private var preparedSystemInstruction: Contents? = null
  private var preparedSamplerConfig: Map<String, Any>? = null
  private var preparedTemplateValues: Map<String, Any> = emptyMap()

  /**
   * Prepares the conversation before dispatch: honours queued-cancellation, reinitializes
   * the model for vision/audio when needed, stages KV-cache incremental reuse, and resets the native conversation.
   * Runs under the inference lock.
   *
   * @param cancelledWhileQueued result of the caller's cancellation bridge check
   * @param onInferenceStarted invoked between model init and log update; callers hook
   *   their own started-markers here (metrics counter for blocking, [StreamState] for
   *   streaming)
   */
  fun resetConversation(cancelledWhileQueued: Boolean, onInferenceStarted: () -> Unit) {
    // Skip inference entirely if cancelled while queued.
    if (cancelledWhileQueued) {
      throw java.util.concurrent.CancellationException("cancelled_while_queued")
    }
    val initErr = reinitIfNeeded()
    if (initErr != null) throw RuntimeException("$MODEL_INIT_FAILED $initErr")
    onInferenceStarted()
    if (logId != null) RequestLogStore.update(logId) { it.copy(isGenerating = true) }
    prepareConversation?.invoke()?.let { prepared ->
      preparedIncrementalUserText = prepared.incrementalUserText
      preparedCacheGeneration = prepared.cacheGeneration
      preparedSystemInstruction = prepared.systemInstruction
      preparedSamplerConfig = prepared.samplerConfig
      preparedTemplateValues = prepared.templateValues
    }
    if (preparedIncrementalUserText != null) {
      Log.i(debugLogTag, "$incrementalReuseLabel requestId=$requestId model=${model.name} userTextLen=${preparedIncrementalUserText?.length}")
    } else {
      createConversation(limitToTools = schemaInjectionProviders.isNotEmpty())
    }
  }

  /** @param limitToTools The model can then write only calls that match the names and schemas of the tools. */
  private fun createConversation(limitToTools: Boolean) = ServerLlmModelHelper.resetConversation(
    context = context,
    model = model,
    supportImage = supportImage,
    supportAudio = supportAudio,
    systemInstruction = resolveSystemInstruction(),
    tools = schemaInjectionProviders,
    initialMessages = schemaInjectionMessages,
    enableConversationConstrainedDecoding = limitToTools,
    enableResponseFormat = responseFormatSchema != null,
    conversationCacheGeneration = preparedCacheGeneration,
    requestConfig = preparedSamplerConfig ?: configSnapshot,
  )

  /** Runs one native inference turn on the executor thread. Signature matches [InferenceGateway.InferenceFn]. */
  fun runInference(
    input: String,
    onPartial: (partial: String, done: Boolean, thought: String?) -> Unit,
    onError: (message: String) -> Unit,
  ) {
    try {
      sendMessage(input, onPartial, onError)
    } catch (e: LiteRtLmJniException) {
      // Workaround for LiteRT-LM 0.21.0: one tool with an unusual name, such as a property "$filter",
      // stops the grammar for all tools, and the request fails. The client may not even need that
      // tool, so answer without the grammar. The model can then make mistakes in tool calls more
      // easily. Remove this when the runtime accepts such names or skips only that tool.
      val canRetry = schemaInjectionProviders.isNotEmpty() && preparedIncrementalUserText == null
      if (!canRetry || !TOOL_GRAMMAR_FAILURE.containsMatchIn(e.message.orEmpty())) throw e
      Log.w(debugLogTag, "The runtime cannot limit the answer to the tools of this request, so it runs without the limit", e)
      createConversation(limitToTools = false)
      sendMessage(input, onPartial, onError)
    }
  }

  private fun sendMessage(
    input: String,
    onPartial: (partial: String, done: Boolean, thought: String?) -> Unit,
    onError: (message: String) -> Unit,
  ) {
    ServerLlmModelHelper.runInference(
      context = context,
      model = model,
      input = input,
      resultListener = { partial, done, thought -> onPartial(partial, done, thought) },
      cleanUpListener = {},
      onError = onError,
      images = images,
      audioClips = audioClips,
      extraContext = extraContext,
      incrementalUserText = preparedIncrementalUserText,
      conversationCacheGeneration = preparedCacheGeneration,
      onNativeToolCalls = if (schemaInjectionProviders.isNotEmpty()) { calls ->
        // The runtime sends each call of one answer in its own message.
        capturedNativeToolCalls.updateAndGet { it.orEmpty() + calls }
      } else null,
      onAnswerEnd = answerEnd::set,
      responseFormatSchema = responseFormatSchema,
      thinkingConfig = sdkThinkingConfig,
      repetitionPenaltyConfig = sdkRepetitionPenaltyConfig,
      maxOutputToken = maxOutputToken,
    )
  }

  /**
   * Native per-turn thinking channel config.
   *
   * When thinking is disabled on a thinking-capable model, explicitly emit
   * `ThinkingConfig(enableThinking = false)` so the native thinking channel is suppressed.
   * When enabled, an explicit request budget wins over the per-model budget; with neither,
   * thinking remains unbounded via the `enable_thinking` template context.
   */
  internal val sdkThinkingConfig: com.google.ai.edge.litertlm.ThinkingConfig?
    get() = when {
      !model.llmSupportThinking -> null
      !enableThinking -> com.google.ai.edge.litertlm.ThinkingConfig(enableThinking = false)
      thinkingBudgetTokens != null && thinkingBudgetTokens > 0 ->
        com.google.ai.edge.litertlm.ThinkingConfig(enableThinking = true, thinkingTokenBudget = thinkingBudgetTokens)
      else -> model.configValues.thinkingBudgetTokens()?.takeIf { it > 0 }
        ?.let { com.google.ai.edge.litertlm.ThinkingConfig(enableThinking = true, thinkingTokenBudget = it) }
    }

  /** Native repetition penalties; null when the request carries neither penalty. */
  private val sdkRepetitionPenaltyConfig: com.google.ai.edge.litertlm.RepetitionPenaltyConfig?
    get() = if (frequencyPenalty == null && presencePenalty == null) {
      null
    } else {
      com.google.ai.edge.litertlm.RepetitionPenaltyConfig(
        frequencyPenalty = frequencyPenalty?.toFloat(),
        presencePenalty = presencePenalty?.toFloat(),
      )
    }

  /**
   * Drops the conversation of a request that did not end normally; runs under the inference lock.
   * After an error it also makes a new one, which finds an engine that no longer works before
   * the next request needs it. After a stop that would only cost time.
   */
  fun recoverConversation(afterError: Boolean) {
    if (!afterError) {
      ServerLlmModelHelper.closeConversation(model, preparedCacheGeneration)
      return
    }
    ServerLlmModelHelper.resetConversation(
      context = context,
      model = model,
      supportImage = supportImage,
      supportAudio = supportAudio,
      systemInstruction = resolveSystemInstruction(),
      tools = schemaInjectionProviders,
      initialMessages = schemaInjectionMessages,
      conversationCacheGeneration = preparedCacheGeneration,
      requestConfig = null,
    )
  }

  /**
   * System-instruction precedence shared by reset and recovery: an explicit preparation
   * overrides everything; otherwise the per-model prompt is suppressed when the request
   * body already carries one; otherwise the configured per-model prompt is built.
   */
  private fun resolveSystemInstruction(): Contents? =
    if (prepareConversation != null) {
      preparedSystemInstruction
    } else if (suppressPerModelSystem) {
      null
    } else {
      buildSystemInstruction(model.prefsKey)
    }
}
