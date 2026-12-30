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

package com.ollitert.llm.server.service.http

import com.ollitert.llm.server.common.ErrorSuggestions
import com.ollitert.llm.server.common.ServerMetrics
import android.content.Context
import com.ollitert.llm.server.data.model.isSpeculativeDecodingEnabled
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.prefs.MAX_MAX_TOKENS
import com.ollitert.llm.server.data.prefs.MAX_TEMPERATURE
import com.ollitert.llm.server.data.prefs.MAX_TOPK
import com.ollitert.llm.server.data.prefs.MAX_TOPP
import com.ollitert.llm.server.data.prefs.MIN_MAX_TOKENS
import com.ollitert.llm.server.data.prefs.MIN_TEMPERATURE
import com.ollitert.llm.server.data.prefs.MIN_TOPK
import com.ollitert.llm.server.data.prefs.MIN_TOPP
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.prefs.SAMPLER_SEED_CONFIG_KEY
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.model.llmSupportAudio
import com.ollitert.llm.server.data.model.llmSupportImage
import com.ollitert.llm.server.data.model.maxContextTokens
import com.ollitert.llm.server.diagnostics.knownPartsOf
import com.ollitert.llm.server.service.inference.InferenceRunner
import com.ollitert.llm.server.service.inference.LlmRunResult
import com.ollitert.llm.server.service.inference.PromptCompactor
import com.ollitert.llm.server.service.inference.currentTurnStart
import com.ollitert.llm.server.service.inference.estimateTokens
import com.ollitert.llm.server.service.inference.estimateTokensLong

/** Returns (paramName, errorMessage) if n is invalid, null if valid. */
internal fun validateNParam(n: Int?): Pair<String, String>? {
  if (n != null && n < 1) return "n" to "Invalid value for n: must be >= 1."
  if (n != null && n > 1) return "n" to "This server does not support parallel completions (n > 1). Omit the parameter or set n=1."
  return null
}

/** Returns (paramName, errorMessage) if best_of is invalid, null if valid. */
internal fun validateBestOfParam(bestOf: Int?): Pair<String, String>? {
  if (bestOf != null && bestOf < 1) return "best_of" to "Invalid value for best_of: must be >= 1."
  if (bestOf != null && bestOf > 1) return "best_of" to "This server does not support best_of > 1. Omit the parameter or set best_of=1."
  return null
}

/** Returns (paramName, errorMessage) if a max-tokens parameter is <= 0, null if valid or omitted. */
internal fun validateMaxTokensParam(paramName: String, value: Int?): Pair<String, String>? {
  if (value != null && value <= 0) return paramName to "Invalid value for $paramName: must be >= 1."
  return null
}

/**
 * Error message if the current turn has media that [model] cannot read, null if it has none.
 * Clients send the complete history with each request, so an error for older media would end the
 * conversation after a change to a text-only model.
 */
internal fun unsupportedMediaError(model: Model, messages: List<ChatMessage>, endpointTakesAudio: Boolean = true): String? {
  val currentTurn = messages.drop(currentTurnStart(messages))
  fun has(type: String) = currentTurn.any { message -> message.content.parts.any { it.type == type } }
  return when {
    !model.llmSupportImage && has("image_url") -> "Model '${model.name}' does not support image input."
    !model.llmSupportAudio && has("input_audio") -> "Model '${model.name}' does not support audio input."
    !endpointTakesAudio && has("input_audio") -> "This endpoint does not support audio input. Use /v1/chat/completions."
    else -> null
  }
}

internal fun handleBlockingInferenceError(
  result: LlmRunResult,
  logId: String?,
  context: Context,
): HttpResponse {
  val llmError = result.error
  val (errorMsg, kind) = InferenceRunner.enrichLlmError(llmError ?: "llm error", context, result.errorKind)
  ServerMetrics.incrementErrorCount(kind.category)
  val suggestion = ErrorSuggestions.suggest(kind, context)
  if (logId != null) {
    val errorJson = ResponseRenderer.renderJsonError(errorMsg, suggestion, kind)
    val actualTokens = llmError?.let(InferenceRunner::extractActualTokenCounts)
    RequestLogStore.update(logId) {
      it.copy(
        responseBody = errorJson,
        level = LogLevel.ERROR,
        errorKind = kind,
        inputTokenEstimate = actualTokens?.first ?: it.inputTokenEstimate,
        maxContextTokens = actualTokens?.second ?: it.maxContextTokens,
        isExactTokenCount = actualTokens != null || it.isExactTokenCount,
      )
    }
  }
  if (kind == ErrorKind.THERMAL) return httpThermalPause(errorMsg)
  // The request itself is the problem here. With a 500, clients send the same request again.
  val isClientError = kind == ErrorKind.CONTEXT_OVERFLOW
  val response = httpJsonError(if (isClientError) 400 else 500, errorMsg, suggestion, kind)
    .copy(loggableError = llmError?.let(::knownPartsOf))
  // The OpenAI and Anthropic libraries send a request again after a 500. After a stop by the
  // user or a timeout, the phone would generate the same answer up to two more times. After a
  // server stop, a quick repeat usually fails, because the model is not loaded yet, and hides the reason.
  val mustNotRepeat = llmError == InferenceRunner.USER_STOPPED_MESSAGE ||
    llmError == InferenceRunner.SERVER_STOPPED_MESSAGE || kind == ErrorKind.TIMEOUT
  return if (mustNotRepeat) response.copy(extraHeaders = mapOf("x-should-retry" to "false")) else response
}

internal fun resolveSamplerOverrides(
  model: Model,
  prefs: RequestPrefsSnapshot,
  temperature: Double?,
  topP: Double?,
  topK: Int?,
  maxTokens: Int?,
  seed: Int?,
  logId: String?,
  frequencyPenalty: Double? = null,
  presencePenalty: Double? = null,
): Map<String, Any>? {
  val ignore = prefs.ignoreClientSamplerParams
  val effectiveTemp = temperature.takeUnless { ignore }
  val effectiveTopP = topP.takeUnless { ignore }
  val effectiveTopK = topK.takeUnless { ignore }
  // The app setting is an intentional server-wide override; blank preserves the client seed.
  val effectiveSeed = prefs.defaultSeed ?: seed.takeUnless { ignore }
  if (ignore && logId != null) {
    val ignored = describeClientSamplerParams(temperature, topP, topK, maxTokens, seed, frequencyPenalty, presencePenalty)
    if (ignored != null) RequestLogStore.update(logId) { it.copy(ignoredClientParams = ignored) }
  }
  return buildPerRequestConfig(model, effectiveTemp, effectiveTopP, effectiveTopK, effectiveSeed)
}

internal fun describeClientSamplerParams(
  temperature: Double?,
  topP: Double?,
  topK: Int?,
  maxTokens: Int?,
  seed: Int? = null,
  frequencyPenalty: Double? = null,
  presencePenalty: Double? = null,
): String? = listOfNotNull(
  temperature?.let { "temperature=$it" },
  topP?.let { "top_p=$it" },
  topK?.let { "top_k=$it" },
  maxTokens?.let { "max_tokens=$it" },
  seed?.let { "seed=$it" },
  frequencyPenalty?.let { "frequency_penalty=$it" },
  presencePenalty?.let { "presence_penalty=$it" },
).joinToString(", ").ifEmpty { null }

/**
 * Builds a config snapshot with per-request sampler overrides applied.
 * Returns null if no overrides are needed. Extracted as a top-level function
 * so multiple endpoint handlers (chat completions, transcription) can share it.
 * Used for streaming requests where the config must be applied on the executor
 * thread, not the request-handling thread.
 */
internal fun buildPerRequestConfig(
  model: Model,
  temperature: Double? = null,
  topP: Double? = null,
  topK: Int? = null,
  seed: Int? = null,
): Map<String, Any>? {
  if (temperature == null && topP == null && topK == null && seed == null) return null
  val overridden = model.configValues.toMutableMap()
  temperature?.let { overridden[ConfigKeys.TEMPERATURE.id] = clampTemperature(it) }
  topP?.let { overridden[ConfigKeys.TOPP.id] = clampTopP(it) }
  topK?.let { overridden[ConfigKeys.TOPK.id] = clampTopK(it) }
  seed?.let { overridden[SAMPLER_SEED_CONFIG_KEY] = it }
  return overridden.toMap()
}

/** Seeds in the OpenAI API have 64 bits, but the runtime takes 32 bits. */
internal fun Long.toSamplerSeed(): Int =
  if (this in Int.MIN_VALUE..Int.MAX_VALUE) toInt() else (this and Int.MAX_VALUE.toLong()).toInt()

/**
 * The client's output limit for the runtime. The model's own Max Tokens setting is the
 * context size and must not change per request. Null, zero and negative values mean no limit.
 */
internal fun resolveMaxOutputTokens(prefs: RequestPrefsSnapshot, requested: Int?): Int? =
  requested?.takeIf { it > 0 && !prefs.ignoreClientSamplerParams }

/** The limit that ends a response first: the client's output limit or the remaining context window. */
internal fun effectiveOutputLimit(
  maxOutputTokens: Int?,
  maxContextTokens: Int?,
  promptTokens: Int = 0,
): Int? {
  val contextCeiling = maxContextTokens?.let { (it - promptTokens.coerceAtLeast(0)).coerceAtLeast(1) }
  return listOfNotNull(maxOutputTokens, contextCeiling).minOrNull()
}

/**
 * Tokens to compare with the output limit. The runtime sends one piece per token, which is
 * exact, but with speculative decoding a piece can have several tokens. [estimatedTokens]
 * must include the thinking, because the limit applies to it also.
 */
internal fun countForLimit(model: Model, estimatedTokens: Int, generatedChunks: Int): Int =
  if (model.isSpeculativeDecodingEnabled) maxOf(estimatedTokens, generatedChunks) else generatedChunks

/** Finish reason for a blocking response. [answer] is the text after stop sequences. */
internal fun LlmRunResult.finishReason(
  answer: String,
  maxOutputTokens: Int?,
  model: Model,
  promptTokens: Int = 0,
): String =
  FinishReason.of(
    FinishReason.reachedLimit(
      countForLimit(model, estimateTokens(answer) + estimateTokens(thinking.orEmpty()), generatedChunks),
      effectiveOutputLimit(maxOutputTokens, model.maxContextTokens, promptTokens),
    ),
  )

/** Clamps an OpenAI penalty to its range. Null when it has no effect or the user ignores client values. */
internal fun resolvePenalty(prefs: RequestPrefsSnapshot, requested: Double?): Double? =
  requested?.takeUnless { prefs.ignoreClientSamplerParams }?.coerceIn(-2.0, 2.0)?.takeIf { it != 0.0 }

private fun customSystemPrompt(context: Context, model: Model): String =
  if (ServerPrefs.isCustomPromptsEnabled(context)) ServerPrefs.getSystemPrompt(context, model.prefsKey).ifBlank { "" } else ""

/** The part of the context that the Custom System Prompt of [model] uses. The runtime gets it separately. */
internal fun customSystemPromptChars(context: Context, model: Model): Int = customSystemPrompt(context, model).length

/** Everything that uses the context: the Custom System Prompt of [model] and [prompt]. Only for token counts. */
internal fun promptToCount(context: Context, model: Model, prompt: String): String =
  customSystemPrompt(context, model) + prompt

internal fun recordContextUtilization(logId: String?, prompt: String, maxContext: Int?) {
  if (logId == null) return
  val inputEst = estimateTokensLong(prompt)
  val maxCtx = (maxContext ?: 0).toLong()
  RequestLogStore.update(logId) { it.copy(inputTokenEstimate = inputEst, maxContextTokens = maxCtx) }
}

internal fun clampTemperature(value: Double): Float =
  value.toFloat().coerceIn(MIN_TEMPERATURE, MAX_TEMPERATURE)

internal fun clampTopP(value: Double): Float =
  value.toFloat().coerceIn(MIN_TOPP, MAX_TOPP)

internal fun clampTopK(value: Int): Int =
  value.coerceIn(MIN_TOPK, MAX_TOPK)

internal fun clampMaxTokens(value: Int): Int =
  value.coerceIn(MIN_MAX_TOKENS, MAX_MAX_TOKENS)

/**
 * Logs compaction details and updates the request log entry when prompt compaction was applied.
 *
 * @param maxContext When non-null, appends estimatedTokens and maxContext to the log line.
 *   The /generate endpoint passes null because it logs context utilization separately.
 * @param updateLog Callback receiving (details, compactedPrompt); invoked only when logId is non-null.
 */
internal fun logCompactionResult(
  result: PromptCompactor.CompactionResult,
  requestId: String,
  endpoint: String,
  logId: String?,
  maxContext: Int?,
  logEvent: (String) -> Unit,
  updateLog: (details: String, compactedPrompt: String) -> Unit = { _, _ -> },
) {
  if (!result.compacted) return
  val details = result.strategies.joinToString(", ")
  val tokenSuffix = if (maxContext != null) {
    " estimatedTokens=${estimateTokens(result.prompt)} maxContext=$maxContext"
  } else ""
  logEvent("prompt_compacted id=$requestId endpoint=$endpoint strategies=[$details]$tokenSuffix")
  if (logId != null) updateLog(details, result.prompt)
}

internal fun compactionLogUpdater(logId: String?): (String, String) -> Unit = { details, compactedPrompt ->
  if (logId != null) {
    RequestLogStore.update(logId) { it.copy(isCompacted = true, compactionDetails = details, compactedPrompt = compactedPrompt) }
  }
}
