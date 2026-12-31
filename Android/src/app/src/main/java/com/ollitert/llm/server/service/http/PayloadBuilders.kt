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

package com.ollitert.llm.server.service.http

import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.SPEECH_PATH
import com.ollitert.llm.server.data.model.TRANSCRIPTIONS_PATH
import com.ollitert.llm.server.data.model.VOICES_PATH
import com.ollitert.llm.server.data.model.isSpeech
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.service.thermal.ThermalSnapshot
import com.ollitert.llm.server.service.thermal.toJson
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.availableName
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import android.content.Context
import android.os.SystemClock
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.common.BuildInfo
import com.ollitert.llm.server.data.model.EMBEDDINGS_PATH
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.allowlist.ModelCatalogMerger
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.getDefaultSeed
import com.ollitert.llm.server.data.prefs.configTemperature
import com.ollitert.llm.server.data.prefs.configSpeculativeDecodingEnabled
import com.ollitert.llm.server.data.prefs.configThinkingEnabled
import com.ollitert.llm.server.data.prefs.thinkingBudgetTokens
import com.ollitert.llm.server.data.prefs.configTopK
import com.ollitert.llm.server.data.prefs.configTopP
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.model.isSpeculativeDecodingEnabled
import com.ollitert.llm.server.data.model.isThinkingEnabled
import com.ollitert.llm.server.data.model.llmSupportAudio
import com.ollitert.llm.server.data.model.llmSupportImage
import com.ollitert.llm.server.data.model.llmSupportThinking
import com.ollitert.llm.server.data.prefs.maxTokensInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Snapshot of server status fields shared between /api/version and /health responses.
 */
private data class ServerStatusSnapshot(
  val status: com.ollitert.llm.server.common.ServerStatus,
  val isIdle: Boolean,
  val uptimeSeconds: Long?,
  val modelName: String?,
)

/**
 * Reads current server status, idle state, uptime, and resolved model name from
 * [ServerMetrics]. Used by both [PayloadBuilders.serverInfo] and [PayloadBuilders.health]
 * to avoid duplicating the same metric reads.
 */
private fun serverStatusSnapshot(activeModel: Model?, idleUnloadedModelName: String?): ServerStatusSnapshot {
  val status = ServerMetrics.status.value
  val isIdle = ServerMetrics.isIdleUnloaded.value
  val uptimeSeconds = if (ServerMetrics.startedAtElapsedMs.value > 0L)
    (SystemClock.elapsedRealtime() - ServerMetrics.startedAtElapsedMs.value) / 1000 else null
  val modelName = activeModel?.name ?: idleUnloadedModelName
  return ServerStatusSnapshot(status, isIdle, uptimeSeconds, modelName)
}

/**
 * Constructs an [LlmHttpModelItem] from an active [Model], populating capabilities
 * and update availability. Used by both modelDetail and modelsList endpoints.
 */
private fun Model.toModelItem(): LlmHttpModelItem = LlmHttpModelItem(
  id = name,
  created = ServerMetrics.modelCreatedAtEpoch.value,
  capabilities = LlmHttpModelCapabilities(
    image = llmSupportImage,
    audio = llmSupportAudio,
    thinking = isThinkingEnabled,
    speculative_decoding = isSpeculativeDecodingEnabled,
    embedding = isEmbedding,
    speech_to_text = type == ModelType.SPEECH_TO_TEXT,
    text_to_speech = type == ModelType.TEXT_TO_SPEECH,
  ),
  update_available = updatable && !downloadRefused,
)

/** The models that can answer requests, also if one must load again first. The main model comes first. */
private fun modelItems(activeModel: Model?, idleUnloadedModelName: String?): List<LlmHttpModelItem> {
  val main = activeModel?.toModelItem() ?: idleUnloadedModelName?.let {
    LlmHttpModelItem(
      id = it,
      created = ServerMetrics.modelCreatedAtEpoch.value,
      capabilities = ServerMetrics.mainModelType.value.let {
        LlmHttpModelCapabilities(
          embedding = it == ModelType.EMBEDDING,
          speech_to_text = it == ModelType.SPEECH_TO_TEXT,
          text_to_speech = it == ModelType.TEXT_TO_SPEECH,
        )
      },
    )
  }
  val secondState = ServerMetrics.secondaryModel.value
  val second = secondState.availableName?.let {
    LlmHttpModelItem(
      id = it,
      created = ServerMetrics.modelCreatedAtEpoch.value,
      capabilities = LlmHttpModelCapabilities(embedding = true),
      update_available = secondState.hasUpdate,
    )
  }
  return listOfNotNull(main, second)
}

/** The start of the field names of each type that is not chat. */
private val HEALTH_KEYS = mapOf(
  ModelType.EMBEDDING to "embedding",
  ModelType.SPEECH_TO_TEXT to "speech_to_text",
  ModelType.TEXT_TO_SPEECH to "text_to_speech",
)

private val SecondaryModelState.hasUpdate get() = (this as? SecondaryModelState.Running)?.hasUpdate == true

/** The model of a [type] other than chat and its state, in the words of the main "status" field. */
private fun modelStatus(type: ModelType, mainName: String?, mainStatus: String): Pair<String, String>? {
  if (ServerMetrics.mainModelType.value == type) return mainName?.let { it to mainStatus }
  return if (type == ModelType.EMBEDDING) secondaryModelStatus() else null
}

private fun secondaryModelStatus(): Pair<String, String>? = when (val second = ServerMetrics.secondaryModel.value) {
  SecondaryModelState.None -> null
  is SecondaryModelState.Waiting -> second.modelName to "loading"
  is SecondaryModelState.Loading -> second.modelName to "loading"
  is SecondaryModelState.Running -> second.modelName to if (second.isIdleUnloaded) "idle" else "ok"
  is SecondaryModelState.Failed -> second.modelName to "error"
}

/**
 * Builds JSON payloads for informational and inference response endpoints.
 * Extracted from ServerService to isolate payload construction from service
 * lifecycle, model management, and HTTP concerns.
 *
 * Functions read from [ServerMetrics] (a singleton) and receive any mutable
 * service state (active model, idle model name) as parameters.
 */
object PayloadBuilders {

  // ── Info & Health ──────────────────────────────────────────────────────────

  /**
   * Builds the JSON response for GET /, GET /v1 and GET /api/version.
   * Includes server identity, version, status, loaded model, uptime, update
   * availability, and the full list of supported endpoints.
   */
  fun serverInfo(
    activeModel: Model?,
    inferenceAvailable: Boolean,
    idleUnloadedModelName: String? = null,
    modelCatalogMerger: ModelCatalogMerger? = null,
  ): String {
    val snapshot = serverStatusSnapshot(activeModel, idleUnloadedModelName)
    val info = buildMap {
      put("name", JsonPrimitive("OlliteRT"))
      put("version", JsonPrimitive(BuildConfig.VERSION_NAME))
      put("build", JsonPrimitive(BuildConfig.VERSION_CODE))
      put("git_hash", JsonPrimitive(BuildInfo.gitHash))
      // Report "idle" when model is unloaded due to keep_alive, matching /health behavior
      val statusStr = when {
        snapshot.isIdle -> "idle"
        else -> snapshot.status.name.lowercase()
      }
      put("status", JsonPrimitive(statusStr))
      put("inference_available", JsonPrimitive(inferenceAvailable))
      snapshot.modelName?.let { put("model", JsonPrimitive(it)) }
      snapshot.uptimeSeconds?.let { put("uptime_seconds", JsonPrimitive(it)) }
      // Surface cached update info from background UpdateCheckWorker (if a newer version was found)
      val latestVersion = ServerMetrics.availableUpdateVersion.value
      val updateUrl = ServerMetrics.availableUpdateUrl.value
      put("update_available", JsonPrimitive(latestVersion != null))
      if (latestVersion != null) {
        put("latest_version", JsonPrimitive(latestVersion.removePrefix("v")))
        if (updateUrl != null) put("release_url", JsonPrimitive(updateUrl))
      }
      if (modelCatalogMerger != null) {
        put("allowlist_content_version", JsonPrimitive(modelCatalogMerger.lastContentVersion))
        put("allowlist_source", JsonPrimitive(modelCatalogMerger.lastSource))
      }
      val modelUpdateAvailable = (activeModel != null && activeModel.updatable && !activeModel.downloadRefused) ||
        ServerMetrics.secondaryModel.value.hasUpdate
      put("model_update_available", JsonPrimitive(modelUpdateAvailable))
      put("compatibility", JsonPrimitive("openai"))
      put("endpoints", JsonArray(listOf(
        JsonPrimitive("/v1/chat/completions"),
        JsonPrimitive("/v1/completions"),
        JsonPrimitive("/v1/responses"),
        JsonPrimitive("/v1/messages"),
        JsonPrimitive("/v1/messages/count_tokens"),
        JsonPrimitive(TRANSCRIPTIONS_PATH),
        JsonPrimitive(SPEECH_PATH),
        JsonPrimitive(VOICES_PATH),
        JsonPrimitive(EMBEDDINGS_PATH),
        JsonPrimitive("/v1/models"),
        JsonPrimitive("/v1/models/{id}"),
        JsonPrimitive("/health"),
        JsonPrimitive("/metrics"),
        JsonPrimitive("/ping"),
        JsonPrimitive("/v1/server/stop"),
        JsonPrimitive("/v1/server/reload"),
        JsonPrimitive("/v1/server/thinking"),
        JsonPrimitive("/v1/server/config"),
      )))
    }
    return JsonObject(info).toString()
  }

  /**
   * Builds the JSON response for GET /health.
   * When [includeMetrics] is true (via ?metrics=true query param), appends a full
   * ServerMetrics snapshot — designed for Home Assistant REST sensor integration
   * so a single poll returns status + all performance metrics.
   */
  // IMPORTANT: When adding or changing fields here, also update the HA YAML template
  // in HomeAssistantCard.kt (haConfig buildString block) so the generated configuration stays in sync.
  internal fun health(
    activeModel: Model?,
    idleUnloadedModelName: String?,
    includeMetrics: Boolean = false,
    thermal: ThermalSnapshot? = null,
  ): String {
    val snapshot = serverStatusSnapshot(activeModel, idleUnloadedModelName)
    val info = buildMap {
      // Report "idle" when model is unloaded due to keep_alive — server is reachable but
      // the next inference request will have a cold-start delay while the model reloads.
      val statusStr = when {
        snapshot.isIdle -> "idle"
        snapshot.status == com.ollitert.llm.server.common.ServerStatus.RUNNING -> "ok"
        else -> snapshot.status.name.lowercase()
      }
      put("status", JsonPrimitive(statusStr))
      snapshot.modelName?.let { put("model", JsonPrimitive(it)) }
      for ((type, key) in HEALTH_KEYS) modelStatus(type, snapshot.modelName, statusStr)?.let { (name, status) ->
        put("${key}_model", JsonPrimitive(name))
        put("${key}_model_status", JsonPrimitive(status))
      }
      snapshot.uptimeSeconds?.let { put("uptime_seconds", JsonPrimitive(it)) }
      // Surface update availability in health response — lightweight boolean for monitoring dashboards
      put("update_available", JsonPrimitive(ServerMetrics.availableUpdateVersion.value != null))
      thermal?.let { put("thermal", it.toJson()) }

      if (includeMetrics) {
        put("version", JsonPrimitive(BuildConfig.VERSION_NAME))
        put("thinking_enabled", JsonPrimitive(ServerMetrics.thinkingEnabled.value))
        put("speculative_decoding_enabled", JsonPrimitive(ServerMetrics.speculativeDecodingEnabled.value))
        put("accelerator", JsonPrimitive(ServerMetrics.activeAccelerator.value ?: "unknown"))
        put("is_idle_unloaded", JsonPrimitive(ServerMetrics.isIdleUnloaded.value))
        val metricsMap = buildMap {
          put("requests_total", JsonPrimitive(ServerMetrics.requestCount.value))
          put("errors_total", JsonPrimitive(ServerMetrics.errorCount.value))
          put("prompt_tokens_total", JsonPrimitive(ServerMetrics.tokensIn.value))
          put("generation_tokens_total", JsonPrimitive(ServerMetrics.tokensGenerated.value))
          put("requests_text", JsonPrimitive(ServerMetrics.textRequests.value))
          put("requests_image", JsonPrimitive(ServerMetrics.imageRequests.value))
          put("requests_audio", JsonPrimitive(ServerMetrics.audioRequests.value))
          val embedding = ServerMetrics.embeddingMetrics.value
          put("requests_embedding", JsonPrimitive(embedding.requests))
          put("embedding_tokens_total", JsonPrimitive(embedding.tokensIn))
          put("embedding_latency_last_ms", JsonPrimitive(embedding.lastMs))
          put("embedding_latency_avg_ms", JsonPrimitive(embedding.avgMs))
          for ((type, key) in HEALTH_KEYS) if (type.isSpeech) {
            val speech = ServerMetrics.speechMetrics(type).value
            put("requests_$key", JsonPrimitive(speech.requests))
            put("${key}_audio_seconds_total", JsonPrimitive(speech.audioMs / 1000.0))
            put("${key}_latency_last_ms", JsonPrimitive(speech.lastMs))
            put("${key}_latency_avg_ms", JsonPrimitive(speech.avgMs))
          }
          put("ttfb_last_ms", JsonPrimitive(ServerMetrics.lastTtfbMs.value))
          put("ttfb_avg_ms", JsonPrimitive(ServerMetrics.avgTtfbMs.value))
          put("decode_tokens_per_second", JsonPrimitive(ServerMetrics.lastDecodeSpeed.value))
          put("decode_tokens_per_second_peak", JsonPrimitive(ServerMetrics.peakDecodeSpeed.value))
          put("prefill_tokens_per_second", JsonPrimitive(ServerMetrics.lastPrefillSpeed.value))
          put("inter_token_latency_ms", JsonPrimitive(ServerMetrics.lastItlMs.value))
          put("request_latency_last_ms", JsonPrimitive(ServerMetrics.lastLatencyMs.value))
          put("request_latency_avg_ms", JsonPrimitive(ServerMetrics.avgLatencyMs.value))
          put("request_latency_peak_ms", JsonPrimitive(ServerMetrics.peakLatencyMs.value))
          put("context_utilization_percent", JsonPrimitive(ServerMetrics.lastContextUtilization.value))
          put("model_load_time_seconds", JsonPrimitive(ServerMetrics.modelLoadTimeMs.value / 1000.0))
          put("is_inferring", JsonPrimitive(ServerMetrics.isInferring.value))
        }
        put("metrics", JsonObject(metricsMap))
      }
    }
    return JsonObject(info).toString()
  }

  // ── /v1/server/config ──────────────────────────────────────────────────────

  fun serverConfig(
    inferenceConfig: Map<String, Any>,
    modelName: String,
    isModelLoaded: Boolean,
    modelPrefsKey: String,
    context: Context,
    success: Boolean? = null,
    warning: String? = null,
  ): String {
    val json = buildJsonObject {
      if (success != null) put("success", JsonPrimitive(success))
      if (warning != null) put("warning", JsonPrimitive(warning))
      put("model", JsonPrimitive(modelName))
      put("model_loaded", JsonPrimitive(isModelLoaded))
      put("accelerator", JsonPrimitive(inferenceConfig[ConfigKeys.ACCELERATOR.id]?.toString() ?: Accelerator.GPU.label))
      put("temperature", JsonPrimitive(inferenceConfig.configTemperature()?.toDouble() ?: 0.0))
      put("max_tokens", JsonPrimitive(inferenceConfig.maxTokensInt() ?: 0))
      put("top_k", JsonPrimitive(inferenceConfig.configTopK() ?: 0))
      put("top_p", JsonPrimitive(inferenceConfig.configTopP()?.toDouble() ?: 0.0))
      put("thinking_enabled", JsonPrimitive(inferenceConfig.configThinkingEnabled() ?: false))
      put("thinking_budget", JsonPrimitive(inferenceConfig.thinkingBudgetTokens() ?: 0))
      ServerMetrics.mainEmbeddingSettings.value?.vectorSize?.let { put("vector_size", JsonPrimitive(it)) }
      // Keep the field present after a clear so clients can distinguish an
      // intentionally random seed from a server that lacks this setting.
      put("default_seed", ServerPrefs.getDefaultSeed(context)?.let(::JsonPrimitive) ?: JsonNull)
      put("speculative_decoding_enabled", JsonPrimitive(inferenceConfig.configSpeculativeDecodingEnabled() ?: false))
      put("auto_truncate_history", JsonPrimitive(ServerPrefs.isAutoTruncateHistory(context)))
      put("auto_trim_prompts", JsonPrimitive(ServerPrefs.isAutoTrimPrompts(context)))
      put("warmup_enabled", JsonPrimitive(ServerPrefs.isWarmupEnabled(context)))
      put("keep_alive_enabled", JsonPrimitive(ServerPrefs.isKeepAliveEnabled(context)))
      put("keep_alive_minutes", JsonPrimitive(ServerPrefs.getKeepAliveMinutes(context)))
      put("custom_prompts_enabled", JsonPrimitive(ServerPrefs.isCustomPromptsEnabled(context)))
      put("system_prompt", JsonPrimitive(ServerPrefs.getSystemPrompt(context, modelPrefsKey)))
    }
    return json.toString()
  }

  // ── /v1/models ────────────────────────────────────────────────────────────

  /**
   * Builds the JSON response for GET /v1/models/{id}.
   * Returns null if no active or idle-unloaded model has this ID.
   */
  fun modelDetail(activeModel: Model?, modelId: String, json: Json, idleUnloadedModelName: String? = null): String? {
    if (modelId.isBlank()) return null
    val item = modelItems(activeModel, idleUnloadedModelName).firstOrNull { it.id.equals(modelId, ignoreCase = true) }
      ?: return null
    return json.encodeToString(LlmHttpModelItem.serializer(), item)
  }

  /**
   * Builds the JSON response for GET /v1/models.
   * Reports the main model and the embedding model next to it. A model that keep_alive has
   * unloaded counts too, because it serves the next request.
   */
  fun modelsList(activeModel: Model?, idleUnloadedModelName: String?, json: Json): String =
    json.encodeToString(LlmHttpModelList(data = modelItems(activeModel, idleUnloadedModelName)))

  /**
   * Builds the JSON response for GET /v1/models when the client speaks the Anthropic
   * protocol (detected via the `anthropic-version` header — the path is shared with
   * OpenAI clients). Reports only a chat model, because Anthropic has no API for the other types:
   * active model, else idle-unloaded model name, else an empty list.
   */
  fun anthropicModelsList(activeModel: Model?, idleUnloadedModelName: String?): String {
    val modelId = chatModelName(activeModel, idleUnloadedModelName)
    return buildAnthropicModelsListJson(modelId, ServerMetrics.modelCreatedAtEpoch.value)
  }

  /** Like [modelDetail], in the shape that Anthropic clients read. Null when [modelId] is not the current model. */
  fun anthropicModelDetail(activeModel: Model?, modelId: String, idleUnloadedModelName: String?): String? {
    val currentId = chatModelName(activeModel, idleUnloadedModelName)
    if (currentId == null || !currentId.equals(modelId, ignoreCase = true)) return null
    return buildAnthropicModelJson(currentId, ServerMetrics.modelCreatedAtEpoch.value)
  }

  private fun chatModelName(activeModel: Model?, idleUnloadedModelName: String?): String? =
    if (ServerMetrics.mainModelType.value != ModelType.CHAT) null else activeModel?.name ?: idleUnloadedModelName

  private fun buildAnthropicModelJson(modelId: String, createdAtEpochSeconds: Long): String {
    val escapedId = BridgeUtils.escapeSseText(modelId)
    // Instant.toString() renders ISO-8601 with a trailing Z, matching the API.
    val createdAt = java.time.Instant.ofEpochSecond(createdAtEpochSeconds).toString()
    return """{"type":"model","id":"$escapedId","display_name":"$escapedId","created_at":"$createdAt"}"""
  }

  /**
   * Pure JSON assembly for the Anthropic models list — split out from
   * [anthropicModelsList] so it stays unit-testable on the JVM without Android
   * dependencies. Shape mirrors GET /v1/models on api.anthropic.com.
   */
  internal fun buildAnthropicModelsListJson(modelId: String?, createdAtEpochSeconds: Long): String {
    val escapedId = BridgeUtils.escapeSseText(modelId.orEmpty())
    val dataJson = if (modelId != null) "[${buildAnthropicModelJson(modelId, createdAtEpochSeconds)}]" else "[]"
    val firstLastJson = if (modelId != null) {
      """"first_id":"$escapedId","last_id":"$escapedId""""
    } else {
      """"first_id":null,"last_id":null"""
    }
    return """{"data":$dataJson,$firstLastJson,"has_more":false}"""
  }

  // ── Response factories ────────────────────────────────────────────────────
  // Token counts in all response builders below are **estimates** via estimateTokens().
  // LiteRT LM SDK has no standalone tokenizer API — see Usage class doc for details.

  /**
   * Build performance timings from the most recent inference metrics.
   * Safe to call right after runLlm() completes — inference is serialized via [inferenceLock],
   * so the ServerMetrics "last" values are guaranteed to be from the current request.
   *
   * Returns null if no valid timing data is available (e.g. TTFB was 0).
   */
  fun buildTimings(promptTokens: Int, completionTokens: Int): InferenceTimings? {
    return buildTimingsFromValues(promptTokens, completionTokens, ServerMetrics.lastTtfbMs.value, ServerMetrics.lastLatencyMs.value)
  }

  /**
   * Build performance timings from explicit timing values (for streaming paths
   * where timing data is computed locally, not read from ServerMetrics).
   */
  fun buildTimingsFromValues(promptTokens: Int, completionTokens: Int, ttfbMs: Long, totalMs: Long): InferenceTimings? {
    if (ttfbMs <= 0 || totalMs <= 0) return null
    val promptMs = ttfbMs.toDouble()
    val predictedMs = (totalMs - ttfbMs).toDouble()
    return InferenceTimings(
      prompt_n = promptTokens,
      prompt_ms = promptMs,
      prompt_per_token_ms = if (promptTokens > 0) promptMs / promptTokens else 0.0,
      prompt_per_second = if (promptMs > 0) promptTokens * 1000.0 / promptMs else 0.0,
      predicted_n = completionTokens,
      predicted_ms = predictedMs,
      predicted_per_token_ms = if (completionTokens > 0) predictedMs / completionTokens else 0.0,
      predicted_per_second = if (predictedMs > 0) completionTokens * 1000.0 / predictedMs else 0.0,
    )
  }

  fun emptyChatResponse(modelName: String) = ChatResponse(
    id = BridgeUtils.generateChatCompletionId(), created = BridgeUtils.epochSeconds(), model = modelName,
    choices = listOf(ChatChoice(0, ChatMessage("assistant", ChatContent("")), finish_reason = FinishReason.STOP)),
    usage = Usage(0, 0),
  )

  fun chatResponseWithText(
    modelName: String,
    text: String,
    promptLen: Int = 0,
    finishReason: String = FinishReason.STOP,
    timings: InferenceTimings? = null,
    completionTokensOverride: Int? = null,
  ): ChatResponse {
    val promptTokens = estimateTokensByLength(promptLen)
    val completionTokens = completionTokensOverride ?: estimateTokens(text)
    return ChatResponse(
      id = BridgeUtils.generateChatCompletionId(), created = BridgeUtils.epochSeconds(), model = modelName,
      choices = listOf(ChatChoice(0, ChatMessage("assistant", ChatContent(text)), finish_reason = finishReason)),
      usage = Usage(promptTokens, completionTokens),
      timings = timings,
    )
  }

  fun chatResponseWithToolCalls(modelName: String, toolCalls: List<ToolCall>, promptLen: Int = 0, timings: InferenceTimings? = null, text: String = ""): ChatResponse {
    val promptTokens = estimateTokensByLength(promptLen)
    val completionTokens = estimateTokens(text) + estimateTokens(toolCalls.joinToString("") { it.function.arguments })
    return ChatResponse(
      id = BridgeUtils.generateChatCompletionId(), created = BridgeUtils.epochSeconds(), model = modelName,
      choices = listOf(ChatChoice(0, ChatMessage("assistant", ChatContent(text), tool_calls = toolCalls), finish_reason = FinishReason.TOOL_CALLS)),
      usage = Usage(promptTokens, completionTokens),
      timings = timings,
    )
  }

  fun responsesResponseWithText(modelName: String, text: String, promptLen: Int = 0, reachedMaxTokens: Boolean = false) = ResponsesResponse(
    id = BridgeUtils.generateResponseId(), created = BridgeUtils.epochSeconds(), model = modelName,
    status = if (reachedMaxTokens) "incomplete" else "completed",
    incompleteDetails = if (reachedMaxTokens) IncompleteDetails("max_output_tokens") else null,
    output = listOf(
      RespMessage(content = listOf(RespContent(text = text)), status = if (reachedMaxTokens) "incomplete" else "completed"),
    ),
    usage = ResponsesUsage(
      input_tokens = estimateTokensByLength(promptLen),
      output_tokens = estimateTokens(text),
    ),
  )

  fun responsesResponseWithToolCalls(modelName: String, toolCalls: List<ToolCall>, promptLen: Int = 0, text: String = "") = ResponsesResponse(
    id = BridgeUtils.generateResponseId(), created = BridgeUtils.epochSeconds(), model = modelName,
    output = listOfNotNull(text.ifEmpty { null }?.let { RespMessage(content = listOf(RespContent(text = it))) }) + toolCalls.map { tc ->
      RespFunctionCall(call_id = tc.id, name = tc.function.name, arguments = tc.function.arguments)
    },
    usage = ResponsesUsage(
      input_tokens = estimateTokensByLength(promptLen),
      output_tokens = estimateTokens(text) + estimateTokens(toolCalls.joinToString("") { it.function.arguments }),
    ),
  )
}
