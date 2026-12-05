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

import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.audio.AudioAccelerator
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import android.content.Context
import android.content.Intent
import android.util.Log
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.AudioTask
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.getDefaultSeed
import com.ollitert.llm.server.data.prefs.setDefaultSeed
import com.ollitert.llm.server.data.prefs.configTemperature
import com.ollitert.llm.server.data.prefs.configThinkingEnabled
import com.ollitert.llm.server.data.prefs.configTopK
import com.ollitert.llm.server.data.prefs.configTopP
import com.ollitert.llm.server.data.model.llmSupportThinking

import com.ollitert.llm.server.data.prefs.instanceCount
import com.ollitert.llm.server.data.prefs.maxTokensInt
import com.ollitert.llm.server.data.prefs.thinkingBudgetTokens
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val TAG = "OlliteRT.ServerControl"

/**
 * Handles REST API requests for server control, lifecycle, and runtime configuration
 * (/v1/server/stop, /v1/server/reload, /v1/server/thinking, /v1/server/config).
 */
class ServerControlHandler(
  private val serviceContext: Context,
  private val modelLifecycle: ModelLifecycle,
  private val inferenceLock: Any,
) {

  private val behaviorToggles = listOf(
    BooleanToggle("auto_truncate_history", "Auto Truncate History",
      ServerPrefs::isAutoTruncateHistory, ServerPrefs::setAutoTruncateHistory),
    BooleanToggle("auto_trim_prompts", "Auto Trim Prompts",
      ServerPrefs::isAutoTrimPrompts, ServerPrefs::setAutoTrimPrompts),
    BooleanToggle("warmup_enabled", "Warmup",
      ServerPrefs::isWarmupEnabled, ServerPrefs::setWarmupEnabled),
    BooleanToggle("keep_alive_enabled", "Keep Alive",
      ServerPrefs::isKeepAliveEnabled, ServerPrefs::setKeepAliveEnabled,
      onChanged = { v -> if (v) modelLifecycle.resetKeepAliveTimer() else modelLifecycle.cancelKeepAliveTimer() }),
    BooleanToggle("custom_prompts_enabled", "Custom Prompts",
      ServerPrefs::isCustomPromptsEnabled, ServerPrefs::setCustomPromptsEnabled),
  )

  /**
   * Handles POST /v1/server/stop — triggers graceful shutdown via the service Stop action.
   */
  fun handleServerStop(): HttpResponse {
    val stopIntent = Intent(serviceContext, ServerService::class.java).apply {
      action = ServerService.ACTION_STOP
    }
    return try {
      serviceContext.startService(stopIntent)
      httpOkJson("""{"success":true,"message":"Server stopping"}""")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to send stop intent", e)
      httpInternalError("Failed to stop server")
    }
  }

  /**
   * Handles POST /v1/server/reload — triggers a model reload.
   */
  fun handleServerReload(defaultModel: Model?, keepAliveUnloadedModelName: String?): HttpResponse {
    val modelName = defaultModel?.name ?: keepAliveUnloadedModelName
      ?: return httpBadRequest("No model loaded")
    val reloadPort = ServerMetrics.port.value
    ServerService.reload(serviceContext, reloadPort, modelName)
    val result = buildJsonObject {
      put("success", true)
      put("message", "Model reloading")
      put("model", modelName)
    }
    return httpOkJson(result.toString())
  }

  /**
   * Handles POST /v1/server/models/load — pins a second (embedding) model to
   * stay resident alongside the active chat model. Blocking: native engine init
   * runs 10-60s on the CIO worker thread (never the main looper).
   */
  fun handleModelLoad(body: String): HttpResponse {
    val obj = try {
      if (body.isBlank()) null else Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
      return httpBadRequest("Invalid JSON body: ${e.message?.take(200) ?: "parse error"}")
    }
    val name = obj?.get("name")?.jsonPrimitive?.content?.trim().orEmpty()
    if (name.isEmpty()) {
      return httpBadRequest("Missing required field: name (e.g. {\"name\": \"EmbeddingGemma-2-740M\"})")
    }
    return try {
      val err = modelLifecycle.loadSecondaryModel(name)
      if (err.isEmpty()) {
        // API-driven load: re-post the foreground notification so the second
        // model line appears without a GUI round-trip (same as the intent path).
        ServerService.refreshRunningNotification(serviceContext)
        httpOkJson(buildJsonObject {
          put("success", true)
          put("message", "Second model loaded")
          put("model", modelLifecycle.secondaryModel?.name ?: name)
        }.toString())
      } else {
        httpJsonError(400, err)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Second model load failed", e)
      httpInternalError("Second model load failed: ${e.message}")
    }
  }

  /** Handles POST /v1/server/models/unload — releases the pinned second model. */
  fun handleModelUnload(body: String): HttpResponse {
    val obj = try {
      if (body.isBlank()) null else Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
      return httpBadRequest("Invalid JSON body: ${e.message?.take(200) ?: "parse error"}")
    }
    val name = obj?.get("name")?.jsonPrimitive?.content?.trim()?.ifEmpty { null }
    return try {
      val err = modelLifecycle.unloadSecondaryModel(name)
      if (err.isEmpty()) {
        // Mirror the load path: drop the second model line from the notification.
        ServerService.refreshRunningNotification(serviceContext)
        httpOkJson("""{"success":true,"message":"Second model unloaded"}""")
      } else {
        httpJsonError(400, err)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Second model unload failed", e)
      httpInternalError("Second model unload failed: ${e.message}")
    }
  }

  /**
   * Handles POST /v1/server/audio/load — loads an allowlist card into the ASR or TTS engine slot.
   * Body: {"task": "asr"|"tts", "name": "<card name>", "accelerator": "cpu"|"gpu"|"npu" (optional)}.
   * The accelerator field forces the backend for this load; the engine falls back to CPU
   * automatically when the preferred backend fails to initialize. Omit it to keep the card's
   * Accelerator setting, or the spec default when that is unset. The legacy boolean `"gpu"`
   * field still works (true = GPU, false = CPU) and loses to `accelerator` when both are present.
   * An accelerator that differs from the resident engine's forces a reload. Blocking
   * MediaPipe/LiteRT-LM init runs on the CIO worker thread.
   */
  fun handleAudioLoad(body: String): HttpResponse {
    val obj = try {
      if (body.isBlank()) null else Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
      return httpBadRequest("Invalid JSON body: ${e.message?.take(200) ?: "parse error"}")
    }
    val task = obj?.get("task")?.jsonPrimitive?.content?.trim()?.uppercase().orEmpty()
    val name = obj?.get("name")?.jsonPrimitive?.content?.trim().orEmpty()
    val accRaw = obj?.get("accelerator")?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null }
    val gpu = obj?.get("gpu")?.jsonPrimitive?.booleanOrNull
    val accelerator = if (accRaw != null) {
      AudioAccelerator.parse(accRaw)
        ?: return httpBadRequest("Invalid accelerator \"$accRaw\" — use \"cpu\", \"gpu\" or \"npu\"")
    } else if (gpu != null) {
      // Legacy boolean knob: gpu true/false maps onto the accelerator enum.
      if (gpu) AudioAccelerator.GPU else AudioAccelerator.CPU
    } else {
      null
    }
    val audioTask = runCatching { AudioTask.valueOf(task) }.getOrNull()
    if (audioTask == null) {
      return httpBadRequest("Missing/invalid field: task (\"asr\" or \"tts\"), e.g. {\"task\": \"tts\", \"name\": \"Kokoro-82M TTS\"}")
    }
    if (name.isEmpty()) {
      return httpBadRequest("Missing required field: name (the model card name)")
    }
    return try {
      val err = kotlinx.coroutines.runBlocking { modelLifecycle.loadAudioModel(audioTask, name, accelerator) }
      if (err.isEmpty()) {
        ServerService.refreshRunningNotification(serviceContext)
        val backend = if (audioTask == AudioTask.ASR) {
          modelLifecycle.audioModelManager.currentAsrBackendLabel()
        } else {
          modelLifecycle.audioModelManager.currentTtsBackendLabel()
        }
        val residentAcc = if (audioTask == AudioTask.ASR) {
          modelLifecycle.audioModelManager.currentAsrAccelerator()
        } else {
          modelLifecycle.audioModelManager.currentTtsAccelerator()
        }
        httpOkJson(buildJsonObject {
          put("success", true)
          put("message", "${audioTask} model loaded")
          put("task", audioTask.name.lowercase())
          put("model", name)
          residentAcc?.let { put("accelerator", it.label) }
          backend?.let { put("backend", it) }
        }.toString())
      } else {
        httpJsonError(400, err)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Audio model load failed", e)
      httpInternalError("Audio model load failed: ${e.message}")
    }
  }

  /** Handles POST /v1/server/audio/unload — releases the card from the ASR or TTS engine slot. */
  fun handleAudioUnload(body: String): HttpResponse {
    val obj = try {
      if (body.isBlank()) null else Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
      return httpBadRequest("Invalid JSON body: ${e.message?.take(200) ?: "parse error"}")
    }
    val task = obj?.get("task")?.jsonPrimitive?.content?.trim()?.uppercase().orEmpty()
    val name = obj?.get("name")?.jsonPrimitive?.content?.trim()?.ifEmpty { null }
    val audioTask = runCatching { AudioTask.valueOf(task) }.getOrNull()
      ?: return httpBadRequest("Missing/invalid field: task (\"asr\" or \"tts\")")
    return try {
      val err = kotlinx.coroutines.runBlocking { modelLifecycle.unloadAudioModel(audioTask, name) }
      if (err.isEmpty()) {
        ServerService.refreshRunningNotification(serviceContext)
        httpOkJson("""{"success":true,"message":"Audio model unloaded","task":"${audioTask.name.lowercase()}"}""")
      } else {
        httpJsonError(400, err)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Audio model unload failed", e)
      httpInternalError("Audio model unload failed: ${e.message}")
    }
  }

  private data class ModelContext(
    val model: Model?,
    val isIdle: Boolean,
    val modelName: String,
    val modelPrefsKey: String,
  )

  private fun resolveModelContext(defaultModel: Model?, keepAliveUnloadedModelName: String?): ModelContext? {
    val model = defaultModel
    val isIdle = ServerMetrics.isIdleUnloaded.value
    val modelName = model?.name ?: keepAliveUnloadedModelName ?: return null
    val modelPrefsKey = model?.prefsKey ?: modelLifecycle.keepAliveUnloadedModelPrefsKey ?: return null
    return ModelContext(model, isIdle, modelName, modelPrefsKey)
  }

  /**
   * Handles POST /v1/server/thinking — toggle thinking mode on/off.
   */
  fun handleServerThinking(body: String, defaultModel: Model?, keepAliveUnloadedModelName: String?): HttpResponse {
    val ctx = resolveModelContext(defaultModel, keepAliveUnloadedModelName) ?: return httpBadRequest("No model loaded")
    val (model, isIdle, modelName, modelPrefsKey) = ctx
    if (model != null && !model.llmSupportThinking) {
      return httpBadRequest("Model does not support thinking")
    }
    val currentState: Boolean
    val requestedState: Boolean
    val updatedConfig: Map<String, Any>
    if (model != null) {
      synchronized(inferenceLock) {
        val config = model.configValues
        currentState = config.configThinkingEnabled() ?: false
        requestedState = parseThinkingRequestedState(body, currentState)
          ?: return httpBadRequest("Invalid JSON in request body")
        updatedConfig = config + (ConfigKeys.ENABLE_THINKING.id to requestedState)
        model.configValues = updatedConfig
      }
    } else {
      val config = ServerPrefs.getInferenceConfig(serviceContext, modelPrefsKey)
      currentState = config?.configThinkingEnabled() ?: false
      requestedState = parseThinkingRequestedState(body, currentState)
        ?: return httpBadRequest("Invalid JSON in request body")
      updatedConfig = (config ?: emptyMap()) + (ConfigKeys.ENABLE_THINKING.id to requestedState)
    }
    ServerPrefs.setInferenceConfig(serviceContext, modelPrefsKey, updatedConfig)
    ServerMetrics.setThinkingEnabled(requestedState)
    ServerMetrics.setInferenceSettings(updatedConfig)
    val oldLabel = if (currentState) "enabled" else "disabled"
    val newLabel = if (requestedState) "enabled" else "disabled"
    RequestLogStore.addEvent(
      "Config via REST API (1 change)",
      modelName = modelName,
      category = EventCategory.SETTINGS,
      body = "Thinking: $oldLabel → $newLabel",
    )
    val result = buildJsonObject {
      put("success", true)
      put("thinking_enabled", requestedState)
      put("model", modelName)
      put("model_loaded", !isIdle)
      if (isIdle) put("warning", "Model is idle-unloaded; thinking support cannot be verified until reload")
    }
    return httpOkJson(result.toString())
  }

  /**
   * Handles POST /v1/server/config — update inference settings.
   */
  fun handleServerConfig(body: String, defaultModel: Model?, keepAliveUnloadedModelName: String?): HttpResponse {
    val ctx = resolveModelContext(defaultModel, keepAliveUnloadedModelName) ?: return httpBadRequest("No model loaded")
    val (model, isIdle, modelName, modelPrefsKey) = ctx
    if (body.isBlank()) {
      val currentConfig = if (model != null) {
        synchronized(inferenceLock) { model.configValues }
      } else {
        ServerPrefs.getInferenceConfig(serviceContext, modelPrefsKey) ?: emptyMap()
      }
      return httpOkJson(
        PayloadBuilders.serverConfig(currentConfig, modelName, !isIdle, modelPrefsKey, serviceContext),
      )
    }
    val obj = try {
      Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
      return httpBadRequest("Invalid JSON body: ${e.message?.take(200) ?: "parse error"}")
    }
    return try {
      val reqTemperature = parseConfigDouble(obj, "temperature")
      val reqMaxTokens = parseConfigInt(obj, "max_tokens")
      val reqTopK = parseConfigInt(obj, "top_k")
      val reqTopP = parseConfigDouble(obj, "top_p")
      val reqThinking = parseConfigBool(obj, "thinking_enabled")
      val reqThinkingBudget = parseConfigInt(obj, "thinking_budget")
      val configUpdate: InferenceConfigUpdate
      if (model != null) {
        synchronized(inferenceLock) {
          configUpdate = mergeInferenceConfig(
            model.configValues, model, reqTemperature, reqMaxTokens, reqTopK, reqTopP, reqThinking, reqThinkingBudget,
          )
        }
      } else {
        val base = ServerPrefs.getInferenceConfig(serviceContext, modelPrefsKey) ?: emptyMap()
        configUpdate = mergeInferenceConfig(
          base, null, reqTemperature, reqMaxTokens, reqTopK, reqTopP, reqThinking, reqThinkingBudget,
        )
      }
      val changes = configUpdate.changes.toMutableList()
      val behaviorUpdates = parseBehaviorToggleUpdates(obj, changes)
      val specialUpdates = parseSpecialFieldUpdates(obj, modelPrefsKey, changes)
      if (changes.isEmpty()) {
        httpBadRequest("No recognized config fields")
      } else {
        // Apply only after all fields validate so an HTTP 400 is side-effect free.
        if (model != null && configUpdate.changes.isNotEmpty()) {
          synchronized(inferenceLock) { model.configValues = configUpdate.values }
        }
        applyBehaviorToggleUpdates(behaviorUpdates)
        applySpecialFieldUpdates(specialUpdates)
        configUpdate.thinkingEnabled?.let(ServerMetrics::setThinkingEnabled)
        ServerMetrics.setInferenceSettings(configUpdate.values)
        ServerPrefs.setInferenceConfig(serviceContext, modelPrefsKey, configUpdate.values)
        RequestLogStore.addEvent(
          "Config via REST API (${changes.size} ${if (changes.size == 1) "change" else "changes"})",
          modelName = modelName,
          category = EventCategory.SETTINGS,
          body = changes.joinToString("\n"),
        )
        httpOkJson(
          PayloadBuilders.serverConfig(configUpdate.values, modelName, !isIdle, modelPrefsKey, serviceContext, success = true),
        )
      }
    } catch (e: ConfigFieldException) {
      httpBadRequest(e.message ?: "Invalid config field '${e.fieldName}'")
    } catch (e: Exception) {
      httpBadRequest("Invalid request body: ${e.message?.take(200) ?: "unknown error"}")
    }
  }

  private fun mergeInferenceConfig(
    currentConfig: Map<String, Any>,
    model: Model?,
    reqTemperature: Double?,
    reqMaxTokens: Int?,
    reqTopK: Int?,
    reqTopP: Double?,
    reqThinking: Boolean?,
    reqThinkingBudget: Int? = null,
  ): InferenceConfigUpdate {
    val updated = currentConfig.toMutableMap()
    val changes = mutableListOf<String>()
    var thinkingEnabled: Boolean? = null
    reqTemperature?.let { raw ->
      val old = currentConfig.configTemperature()
      val v = clampTemperature(raw)
      updated[ConfigKeys.TEMPERATURE.id] = v
      changes.add("Temperature: ${old ?: "unset"} → $v")
    }
    reqMaxTokens?.let { raw ->
      val old = currentConfig.maxTokensInt()
      val v = clampMaxTokens(raw)
      updated[ConfigKeys.MAX_TOKENS.id] = v
      changes.add("Max Tokens: ${old ?: "unset"} → $v")
    }
    reqTopK?.let { raw ->
      val old = currentConfig.configTopK()
      val v = clampTopK(raw)
      updated[ConfigKeys.TOPK.id] = v
      changes.add("Top-K: ${old ?: "unset"} → $v")
    }
    reqTopP?.let { raw ->
      val old = currentConfig.configTopP()
      val v = clampTopP(raw)
      updated[ConfigKeys.TOPP.id] = v
      changes.add("Top-P: ${old ?: "unset"} → $v")
    }
    reqThinking?.let { v ->
      if (model == null || model.llmSupportThinking) {
        val old = currentConfig.configThinkingEnabled() ?: false
        updated[ConfigKeys.ENABLE_THINKING.id] = v
        thinkingEnabled = v
        changes.add("Thinking: ${if (old) "enabled" else "disabled"} → ${if (v) "enabled" else "disabled"}")
      }
    }
    reqThinkingBudget?.let { raw ->
      // Budget applies to thinking-capable models and is honored per turn with
      // no reload; 0 clears the override back to unlimited/template behavior.
      if (raw == 0) {
        val old = currentConfig.thinkingBudgetTokens()
        if (old != null) {
          updated.remove(ConfigKeys.THINKING_BUDGET.id)
          changes.add("Thinking Budget: $old → unset")
        }
      } else if (model == null || model.llmSupportThinking) {
        val clamped = raw.coerceIn(
          com.ollitert.llm.server.data.prefs.MIN_THINKING_BUDGET_TOKENS,
          com.ollitert.llm.server.data.prefs.MAX_THINKING_BUDGET_TOKENS,
        ).let { it }
        val old = currentConfig.thinkingBudgetTokens()
        updated[ConfigKeys.THINKING_BUDGET.id] = clamped
        changes.add("Thinking Budget: ${old ?: "unset"} → $clamped")
      }
      Unit
    }
    return InferenceConfigUpdate(updated.toMap(), changes, thinkingEnabled)
  }

  private fun parseThinkingRequestedState(body: String, currentState: Boolean): Boolean? {
    if (body.isNotBlank()) {
      val obj = try {
        Json.parseToJsonElement(body).jsonObject
      } catch (_: Exception) {
        return null
      }
      return obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: !currentState
    }
    return !currentState
  }

  private fun parseBehaviorToggleUpdates(
    obj: JsonObject,
    changes: MutableList<String>,
  ): List<BehaviorToggleUpdate> {
    val updates = mutableListOf<BehaviorToggleUpdate>()
    for (toggle in behaviorToggles) {
      parseConfigBool(obj, toggle.jsonKey)?.let { v ->
        val old = toggle.read(serviceContext)
        changes.add("${toggle.displayName}: ${if (old) "enabled" else "disabled"} → ${if (v) "enabled" else "disabled"}")
        updates.add(BehaviorToggleUpdate(toggle, v))
      }
    }
    return updates
  }

  private fun parseSpecialFieldUpdates(
    obj: JsonObject,
    modelPrefsKey: String,
    changes: MutableList<String>,
  ): SpecialFieldUpdates {
    val defaultSeed = parseDefaultSeedUpdate(obj)
    if (defaultSeed is DefaultSeedUpdate.Set) {
      val old = ServerPrefs.getDefaultSeed(serviceContext)
      changes.add("Default Seed: ${old ?: "unset"} → ${defaultSeed.value ?: "unset"}")
    }
    val keepAliveMinutes = parseConfigInt(obj, "keep_alive_minutes")?.also { v ->
      if (v < 1 || v > 7200) {
        throw ConfigFieldException("keep_alive_minutes", "integer from 1 to 7200")
      }
      val old = ServerPrefs.getKeepAliveMinutes(serviceContext)
      changes.add("Keep Alive Minutes: $old → $v")
    }
    val modelInstanceCount = parseConfigInt(obj, "model_instance_count")?.also { v ->
      if (v < 1 || v > 3) {
        throw ConfigFieldException("model_instance_count", "integer from 1 to 3")
      }
      val old = ServerPrefs.getInferenceConfig(serviceContext, modelPrefsKey)?.instanceCount()
        ?: ServerPrefs.getModelInstanceCount(serviceContext)
      changes.add("Model Instance Count: $old → $v")
    }
    val systemPrompt = parseConfigString(obj, "system_prompt")?.also { v ->
      val old = ServerPrefs.getSystemPrompt(serviceContext, modelPrefsKey)
      val oldDisplay = if (old.isBlank()) "(empty)" else "\"${old.take(40)}${if (old.length > 40) "…" else ""}\""
      val newDisplay = if (v.isBlank()) "(empty)" else "\"${v.take(40)}${if (v.length > 40) "…" else ""}\""
      changes.add("System Prompt: $oldDisplay → $newDisplay")
    }
    return SpecialFieldUpdates(defaultSeed, keepAliveMinutes, modelInstanceCount, systemPrompt, modelPrefsKey)
  }

  private fun applyBehaviorToggleUpdates(updates: List<BehaviorToggleUpdate>) {
    for ((toggle, value) in updates) {
      toggle.write(serviceContext, value)
      toggle.onChanged?.invoke(value)
    }
  }

  private fun applySpecialFieldUpdates(updates: SpecialFieldUpdates) {
    (updates.defaultSeed as? DefaultSeedUpdate.Set)?.let { ServerPrefs.setDefaultSeed(serviceContext, it.value) }
    updates.keepAliveMinutes?.let { minutes ->
      ServerPrefs.setKeepAliveMinutes(serviceContext, minutes)
      if (ServerPrefs.isKeepAliveEnabled(serviceContext)) modelLifecycle.resetKeepAliveTimer()
    }
    updates.modelInstanceCount?.let { count ->
      // Per-model: stored in the target model's inference config (same map the
      // settings sheet writes). Instance count only takes effect when the model
      // (re)initializes — trigger a reload when it actually changed and a model
      // is resident.
      val prefsKey = updates.modelPrefsKey
      val config = ServerPrefs.getInferenceConfig(serviceContext, prefsKey)?.toMutableMap() ?: mutableMapOf()
      val old = config.instanceCount()
      config[ConfigKeys.INSTANCE_COUNT.id] = count
      ServerPrefs.setInferenceConfig(serviceContext, prefsKey, config)
      if (count != old && modelLifecycle.defaultModel?.instance != null) {
        Log.i(TAG, "model_instance_count changed $old → $count — reloading model")
        ServerService.reload(serviceContext, ServerPrefs.getPort(serviceContext), modelLifecycle.defaultModel?.name)
      }
    }
    updates.systemPrompt?.let { ServerPrefs.setSystemPrompt(serviceContext, updates.modelPrefsKey, it) }
  }
}

private data class InferenceConfigUpdate(
  val values: Map<String, Any>,
  val changes: MutableList<String>,
  val thinkingEnabled: Boolean?,
)

private data class BehaviorToggleUpdate(val toggle: BooleanToggle, val value: Boolean)

private data class SpecialFieldUpdates(
  val defaultSeed: DefaultSeedUpdate,
  val keepAliveMinutes: Int?,
  val modelInstanceCount: Int?,
  val systemPrompt: String?,
  val modelPrefsKey: String,
)

private sealed interface BehaviorSetting {
  val jsonKey: String
  val displayName: String
}

private class BooleanToggle(
  override val jsonKey: String,
  override val displayName: String,
  val read: (Context) -> Boolean,
  val write: (Context, Boolean) -> Unit,
  val onChanged: ((Boolean) -> Unit)? = null,
) : BehaviorSetting

sealed interface DefaultSeedUpdate {
  data object Unchanged : DefaultSeedUpdate
  data class Set(val value: Int?) : DefaultSeedUpdate
}

fun parseDefaultSeedUpdate(obj: JsonObject): DefaultSeedUpdate {
  if (!obj.containsKey("default_seed")) return DefaultSeedUpdate.Unchanged
  val seedElement = obj.getValue("default_seed")
  if (seedElement is kotlinx.serialization.json.JsonNull) return DefaultSeedUpdate.Set(null)
  val seed = try {
    seedElement.jsonPrimitive.int
  } catch (e: IllegalArgumentException) {
    throw ConfigFieldException("default_seed", "a non-negative 32-bit integer or null", e)
  }
  if (seed < 0) throw ConfigFieldException("default_seed", "a non-negative 32-bit integer or null")
  return DefaultSeedUpdate.Set(seed)
}

class ConfigFieldException(
  val fieldName: String,
  expectedType: String,
  cause: Throwable? = null,
) : IllegalArgumentException("Invalid value for '$fieldName': expected $expectedType", cause)

fun parseConfigDouble(obj: JsonObject, field: String): Double? {
  if (!obj.containsKey(field)) return null
  val value = try {
    obj.getValue(field).jsonPrimitive.double
  } catch (e: Exception) {
    throw ConfigFieldException(field, "number", e)
  }
  if (!value.isFinite()) throw ConfigFieldException(field, "finite number")
  return value
}

fun parseConfigInt(obj: JsonObject, field: String): Int? {
  if (!obj.containsKey(field)) return null
  return try {
    obj.getValue(field).jsonPrimitive.int
  } catch (e: Exception) {
    throw ConfigFieldException(field, "integer", e)
  }
}

fun parseConfigBool(obj: JsonObject, field: String): Boolean? {
  if (!obj.containsKey(field)) return null
  return try {
    obj.getValue(field).jsonPrimitive.boolean
  } catch (e: Exception) {
    throw ConfigFieldException(field, "boolean", e)
  }
}

fun parseConfigString(obj: JsonObject, field: String): String? {
  if (!obj.containsKey(field)) return null
  return try {
    obj.getValue(field).jsonPrimitive.content
  } catch (e: Exception) {
    throw ConfigFieldException(field, "string", e)
  }
}

fun readBytesWithLimit(source: kotlinx.io.Source, maxBytes: Long): ByteArray {
  val buffer = kotlinx.io.Buffer()
  var totalRead = 0L
  while (true) {
    val chunk = source.readAtMostTo(buffer, minOf(8192L, maxBytes + 1 - totalRead))
    if (chunk == -1L) break
    totalRead += chunk
    if (totalRead > maxBytes) {
      throw java.io.IOException("File exceeds $maxBytes byte limit")
    }
  }
  return buffer.readByteArray()
}
