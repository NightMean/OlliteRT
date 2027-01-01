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

package com.ollitert.llm.server.runtime

import android.content.Context
import com.ollitert.llm.server.common.AppStateException
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.recordInferenceFailure
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ToolProvider
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.speech.TextToSpeechInstance
import kotlinx.coroutines.CoroutineScope
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

typealias ResultListener =
  (partialResult: String, done: Boolean, partialThinkingResult: String?) -> Unit

typealias CleanUpListener = () -> Unit

/** What the runtime tells when it ends an answer. */
data class AnswerEnd(
  /** The answer filled the context window, which cut it off. */
  val isContextFull: Boolean,
  /**
   * Tokens of the answer, its thinking, and the end token. Null if the runtime does not count them,
   * as on an NPU. With [isSpeculative] it can be a few tokens too high, because the last round also
   * counts the guesses after the end of the answer.
   */
  val generatedTokens: Int?,
  /** Speculative decoding gave several tokens at once. */
  val isSpeculative: Boolean = false,
)

/** Null for a message that does not end an answer. */
internal fun Message.answerEnd(): AnswerEnd? = finishReason?.let { answerEndOf(it, executorStats?.metrics.orEmpty()) }

internal fun answerEndOf(finishReason: String, metrics: Map<String, Double>): AnswerEnd {
  val speculativeTokens = metrics["mtp_emitted_tokens"]?.toInt()
  val counts = listOfNotNull(metrics["plain_steps"]?.toInt(), speculativeTokens)
  return AnswerEnd(
    isContextFull = finishReason == "max_tokens",
    generatedTokens = if (counts.isEmpty()) null else counts.sum(),
    isSpeculative = (speculativeTokens ?: 0) > 0,
  )
}

private const val TAG = "OlliteRT.ModelHelper"
private val CONVERSATION_STATUS = Regex("^Failed to create conversation(?: config)?: ([A-Z_]{1,32}): ")

data class LlmModelInstance(
  val engine: Engine,
  var conversation: Conversation,
  /** Replaces the model's own template in every conversation. See [ChatTemplateCompatibility]. */
  val chatTemplate: String? = null,
  /** Actual speculative decoding state active on [engine] (may be false after CPU fallback). */
  val speculativeDecodingEnabled: Boolean = false,
)

/**
 * High-level coordinator facade for native LiteRT-LM model execution, lifecycle,
 * and conversation session management.
 */
object ServerLlmModelHelper {
  private val cleanUpListeners: MutableMap<String, CleanUpListener> = ConcurrentHashMap()

  // Backwards-compatible typealiases for callers and tests
  typealias ConversationTurn = ConversationCacheTracker.ConversationTurn
  typealias ConversationCacheEntry = ConversationCacheTracker.ConversationCacheEntry
  typealias ConversationCacheClaim = ConversationCacheTracker.ConversationCacheClaim

  fun getCachedTurns(modelName: String): ConversationCacheEntry? =
    ConversationCacheTracker.getCachedTurns(modelName)

  fun claimCachedTurns(modelName: String): ConversationCacheClaim =
    ConversationCacheTracker.claimCachedTurns(modelName)

  fun updateCachedTurns(modelName: String, entry: ConversationCacheEntry) =
    ConversationCacheTracker.updateCachedTurns(modelName, entry)

  fun publishCachedTurns(modelName: String, generation: Long, entry: ConversationCacheEntry) =
    ConversationCacheTracker.publishCachedTurns(modelName, generation, entry)

  fun discardCachedTurns(modelName: String, generation: Long) =
    ConversationCacheTracker.discardCachedTurns(modelName, generation)

  fun invalidateCachedTurns(modelName: String) =
    ConversationCacheTracker.invalidateCachedTurns(modelName)

  /**
   * Initialize the native engine for [model].
   *
   * CONTRACT: [onDone] is invoked SYNCHRONOUSLY before this function returns —
   * callers may capture the error string in a local `var` set inside the
   * callback and read it immediately after the call. Do not make the callback
   * asynchronous without migrating every caller to a suspending/result API.
   */
  @OptIn(ExperimentalApi::class)
  fun initialize(
    context: Context,
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    onDone: (String) -> Unit,
    systemInstruction: Contents? = null,
    tools: List<ToolProvider> = listOf(),
    initialMessages: List<Message> = listOf(),
    enableConversationConstrainedDecoding: Boolean = false,
    coroutineScope: CoroutineScope? = null,
  ) {
    LiteRtEngineFactory.createAndInitEngine(
      context = context,
      model = model,
      supportImage = supportImage,
      supportAudio = supportAudio,
      systemInstruction = systemInstruction,
      tools = tools,
      initialMessages = initialMessages,
      enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
      onDone = onDone,
    )
  }

  @OptIn(ExperimentalApi::class)
  fun resetConversation(
    context: Context,
    model: Model,
    supportImage: Boolean = false,
    supportAudio: Boolean = false,
    systemInstruction: Contents? = null,
    tools: List<ToolProvider> = listOf(),
    initialMessages: List<Message> = listOf(),
    enableConversationConstrainedDecoding: Boolean = false,
    /** Needed to pass a JSON schema to [runInference]. Slow, see [LiteRtEngineFactory.createConversation]. */
    enableResponseFormat: Boolean = false,
    conversationCacheGeneration: Long? = null,
    /** Sampler settings of one request. Null uses the saved settings of [model]. */
    requestConfig: Map<String, Any>?,
  ) {
    Log.d(TAG, "Resetting conversation for model '${model.name}'")
    closeConversation(model, conversationCacheGeneration)
    val instance = model.instance as? LlmModelInstance
      ?: throw AppStateException(context.getString(R.string.error_model_instance_not_initialized))

    try {
      instance.conversation = LiteRtEngineFactory.createConversation(
        engine = instance.engine,
        chatTemplate = instance.chatTemplate,
        model = model,
        requestConfig = requestConfig,
        systemInstruction = systemInstruction,
        tools = tools,
        initialMessages = initialMessages,
        enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
        enableResponseFormat = enableResponseFormat,
      )
    } catch (failure: Exception) {
      val detail = conversationFailureDetail(context, failure)
      val event = context.getString(R.string.logs_event_conversation_reset_failed, detail)
      Log.e(TAG, event, failure)
      try {
        RequestLogStore.addEvent(event, level = LogLevel.ERROR, modelName = model.name)
      } catch (logFailure: Exception) {
        Log.w(TAG, "Could not record conversation reset failure", logFailure)
      }

      // Rebuild an idle conversation so the next request can use this engine.
      // This request still fails before dispatch with its original setup error.
      var recovered = false
      try {
        instance.conversation = LiteRtEngineFactory.createIdleConversation(instance.engine)
        recovered = true
      } catch (recoveryFailure: Exception) {
        Log.w(TAG, "Could not recover conversation", recoveryFailure)
      } finally {
        if (!recovered) discardFailedInstance(model, instance)
      }
      throw AppStateException(context.getString(R.string.error_conversation_reset_failed, detail))
    } catch (fatal: Error) {
      discardFailedInstance(model, instance)
      throw fatal
    }
    Log.d(TAG, "Resetting done")
  }

  /**
   * Closes the conversation of a request that did not end normally, and waits until the runtime
   * stopped working on it. The next request makes its own conversation with [resetConversation].
   * Making it here too would cost more than a second for a model with audio input.
   */
  fun closeConversation(model: Model, conversationCacheGeneration: Long?) {
    if (conversationCacheGeneration != null) {
      discardCachedTurns(model.name, conversationCacheGeneration)
    } else {
      invalidateCachedTurns(model.name)
    }
    val conversation = (model.instance as? LlmModelInstance)?.conversation ?: return
    try {
      if (conversation.isAlive) conversation.close()
    } catch (e: Exception) {
      Log.w(TAG, "Conversation close failed", e)
    }
  }

  private fun discardFailedInstance(model: Model, instance: LlmModelInstance) {
    model.instance = null
    val listener = cleanUpListeners.remove(model.name)
    try {
      instance.engine.close()
    } catch (closeFailure: Exception) {
      Log.w(TAG, "Engine close failed after conversation reset", closeFailure)
    }
    try {
      listener?.invoke()
    } catch (listenerFailure: Exception) {
      Log.w(TAG, "Conversation cleanup listener failed", listenerFailure)
    }
    System.gc()
  }

  private fun conversationFailureDetail(context: Context, failure: Exception): String {
    if (failure !is LiteRtLmJniException) return failure.javaClass.simpleName
    // Native errors may contain client-supplied tool schemas or message text.
    val status = CONVERSATION_STATUS.find(failure.message.orEmpty())
      ?: return context.getString(R.string.error_conversation_litert_unknown)
    return context.getString(R.string.error_conversation_litert_status, status.groupValues[1])
  }

  /** Safe cleanup: close native resources with try-catch, null instance, hint GC. */
  fun safeCleanup(model: Model) {
    invalidateCachedTurns(model.name)
    try {
      cleanUp(model) {}
    } catch (e: Exception) {
      Log.w(TAG, "Error during model cleanup", e)
    }
    model.instance = null
    System.gc()
  }

  fun cleanUp(model: Model, onDone: () -> Unit) {
    (model.instance as? NonChatModelInstance)?.let { instance ->
      if (instance is TextToSpeechInstance) model.idleVoices = instance.voices
      try {
        instance.close()
      } catch (e: Exception) {
        Log.e(TAG, "Failed to close '${model.name}'", e)
      }
      model.instance = null
      onDone()
      return
    }
    val instance = model.instance as? LlmModelInstance ?: return

    try {
      if (instance.conversation.isAlive) instance.conversation.close()
    } catch (e: Exception) {
      Log.e(TAG, "Failed to close the conversation", e)
    }

    try {
      instance.engine.close()
    } catch (e: Exception) {
      Log.e(TAG, "Failed to close the engine", e)
    }

    cleanUpListeners.remove(model.name)?.invoke()
    model.instance = null

    onDone()
    Log.d(TAG, "Clean up done.")
  }

  fun stopResponse(model: Model) {
    val instance = model.instance as? LlmModelInstance ?: return
    try {
      instance.conversation.cancelProcess()
    } catch (_: IllegalStateException) {
      Log.d(TAG, "stopResponse: conversation already closed, skipping cancel")
    }
  }

  fun runInference(
    context: Context,
    model: Model,
    input: String,
    resultListener: ResultListener,
    cleanUpListener: CleanUpListener,
    onError: (message: String) -> Unit = {},
    images: List<ByteArray> = listOf(),
    audioClips: List<ByteArray> = listOf(),
    coroutineScope: CoroutineScope? = null,
    extraContext: Map<String, Any>? = null,
    onNativeToolCalls: ((List<com.google.ai.edge.litertlm.ToolCall>) -> Unit)? = null,
    onAnswerEnd: ((AnswerEnd) -> Unit)? = null,
    incrementalUserText: String? = null,
    conversationCacheGeneration: Long? = null,
    // When non-null, the response is natively constrained to this JSON schema
    // (LiteRT-LM ResponseFormat) — requires enableResponseFormat=true in resetConversation.
    responseFormatSchema: String? = null,
    // When non-null, natively controls the thinking channel for this turn
    // (enable flag + reasoning token budget).
    thinkingConfig: com.google.ai.edge.litertlm.ThinkingConfig? = null,
    // When non-null, applies native repetition/presence/frequency penalties.
    repetitionPenaltyConfig: com.google.ai.edge.litertlm.RepetitionPenaltyConfig? = null,
    // Per-turn output token cap applied natively on top of the engine-level
    // maxNumTokens so client max_tokens requests are honored exactly.
    maxOutputToken: Int? = null,
  ) {
    val instance = model.instance as? LlmModelInstance
    if (instance == null) {
      onError(context.getString(R.string.error_model_instance_not_initialized))
      return
    }

    cleanUpListeners.putIfAbsent(model.name, cleanUpListener)
    val conversation = instance.conversation
    val sdkResponseFormat = responseFormatSchema?.let {
      com.google.ai.edge.litertlm.ResponseFormat.json(it)
    }

    // Incremental path: send just the new user turn as a Message.user
    if (incrementalUserText != null) {
      conversation.sendMessageStream(
        Message.user(incrementalUserText),
        object : MessageCallback {
          override fun onMessage(message: Message) {
            if (onNativeToolCalls != null && message.toolCalls.isNotEmpty()) {
              onNativeToolCalls.invoke(message.toolCalls)
            }
            message.answerEnd()?.let { onAnswerEnd?.invoke(it) }
            resultListener(message.toString(), false, message.channels["thought"])
          }
          override fun onDone() { resultListener("", true, null) }
          override fun onError(throwable: Throwable) {
            if (conversationCacheGeneration != null) {
              discardCachedTurns(model.name, conversationCacheGeneration)
            } else {
              invalidateCachedTurns(model.name)
            }
            if (throwable is CancellationException) {
              Log.i(TAG, "The inference is cancelled (incremental).")
              resultListener("", true, null)
            } else {
              Log.e(TAG, "Incremental inference onError for '${model.name}'", throwable)
              onError("Error: ${throwable.message}")
              recordInferenceFailure("inference", "Inference with '${model.name}' failed", throwable)
            }
          }
        },
        extraContext ?: emptyMap(),
        maxOutputToken = maxOutputToken,
        repetitionPenaltyConfig = repetitionPenaltyConfig,
        thinkingConfig = thinkingConfig,
        responseFormat = sdkResponseFormat,
      )
      return
    }

    val contents = MultimodalContentBuilder.buildContents(
      input = input,
      images = images,
      audioClips = audioClips,
    )

    conversation.sendMessageStream(
      contents,
      object : MessageCallback {
        override fun onMessage(message: Message) {
          if (onNativeToolCalls != null && message.toolCalls.isNotEmpty()) {
            onNativeToolCalls.invoke(message.toolCalls)
          }
          message.answerEnd()?.let { onAnswerEnd?.invoke(it) }
          resultListener(message.toString(), false, message.channels["thought"])
        }

        override fun onDone() {
          resultListener("", true, null)
        }

        override fun onError(throwable: Throwable) {
          if (throwable is CancellationException) {
            Log.i(TAG, "The inference is cancelled.")
            resultListener("", true, null)
          } else {
            Log.e(TAG, "Inference onError for '${model.name}'", throwable)
            onError("Error: ${throwable.message}")
            recordInferenceFailure("inference", "Inference with '${model.name}' failed", throwable)
          }
        }
      },
      extraContext ?: emptyMap(),
      maxOutputToken = maxOutputToken,
      repetitionPenaltyConfig = repetitionPenaltyConfig,
      thinkingConfig = thinkingConfig,
      responseFormat = sdkResponseFormat,
    )
  }
}
