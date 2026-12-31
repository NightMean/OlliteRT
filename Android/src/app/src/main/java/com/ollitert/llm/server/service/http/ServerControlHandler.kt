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
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.isChat
import com.ollitert.llm.server.data.model.maxContextTokens
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import android.content.Context
import android.content.Intent
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isNpu
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.getDefaultSeed
import com.ollitert.llm.server.data.prefs.setDefaultSeed
import com.ollitert.llm.server.data.prefs.configTemperature
import com.ollitert.llm.server.data.prefs.configThinkingEnabled
import com.ollitert.llm.server.data.prefs.configTopK
import com.ollitert.llm.server.data.prefs.configTopP
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.model.llmSupportThinking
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.ollitert.llm.server.service.inference.label

private const val TAG = "OlliteRT.ServerControl"

/**
 * Handles REST API requests for server control, lifecycle, and runtime configuration
 * (/v1/server/stop, /v1/server/reload, /v1/server/thinking, /v1/server/config).
 */
class ServerControlHandler(
  private val serviceContext: Context,
  private val modelLifecycle: ModelLifecycle,
) {
  // Held from reading to saving the config, so that two requests cannot lose each other's
  // change. A generation holds the inference lock until it ends, so it is not used here.
  private val configLock = Any()

  private val behaviorToggles = listOf(
    BooleanToggle("auto_truncate_history", "Auto Truncate History",
      ServerPrefs::isAutoTruncateHistory, ServerPrefs::setAutoTruncateHistory),
    BooleanToggle("auto_trim_prompts", "Auto Trim Prompts",
      ServerPrefs::isAutoTrimPrompts, ServerPrefs::setAutoTrimPrompts),
    BooleanToggle("warmup_enabled", "Warmup",
      ServerPrefs::isWarmupEnabled, ServerPrefs::setWarmupEnabled),
    BooleanToggle("keep_alive_enabled", "Keep Alive",
      ServerPrefs::isKeepAliveEnabled, ServerPrefs::setKeepAliveEnabled,
      onChanged = { ServerService.resetKeepAliveTimer(serviceContext) }),
    BooleanToggle("custom_prompts_enabled", "Custom Prompts",
      ServerPrefs::isCustomPromptsEnabled, ServerPrefs::setCustomPromptsEnabled),
  )

  /**
   * Handles POST /v1/server/stop — triggers graceful shutdown via the service Stop action.
   */
  fun handleServerStop(): HttpResponse {
    Log.note(TAG, "Stop requested through the API")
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
    // After a failed load no model is active, but a reload is exactly what the client needs.
    val failedModelName = ServerMetrics.activeModelName.value.takeIf { ServerMetrics.status.value == ServerStatus.ERROR }
    val modelName = defaultModel?.name ?: keepAliveUnloadedModelName ?: failedModelName
      ?: return httpBadRequest("No model loaded")
    val reloadPort = ServerMetrics.port.value
    if (!ServerService.reload(serviceContext, reloadPort, modelName)) {
      return httpInternalError("Android did not allow the reload. Open the app and try again.")
    }
    val result = buildJsonObject {
      put("success", true)
      put("message", "Model reloading")
      put("model", modelName)
    }
    return httpOkJson(result.toString())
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
    if (modelLifecycle.keepAliveUnloadedModel?.isChat == false) return httpBadRequest("Model does not support thinking")
    val currentState: Boolean
    val requestedState: Boolean
    val updatedConfig: Map<String, Any>
    synchronized(configLock) {
      val config = model?.configValues ?: ServerPrefs.getInferenceConfig(serviceContext, modelPrefsKey) ?: emptyMap()
      currentState = config.configThinkingEnabled() ?: false
      requestedState = parseThinkingRequestedState(body, currentState)
        ?: return httpBadRequest("Invalid request body: 'enabled' must be true or false")
      updatedConfig = config + (ConfigKeys.ENABLE_THINKING.id to requestedState)
      model?.configValues = updatedConfig
      ServerPrefs.setInferenceConfig(serviceContext, modelPrefsKey, updatedConfig)
    }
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
        model.configValues
      } else {
        // Without changes by the user, nothing is saved, and the model still uses its own values.
        modelLifecycle.keepAliveUnloadedModel?.configValues.orEmpty() +
          ServerPrefs.getInferenceConfig(serviceContext, modelPrefsKey).orEmpty()
      }
      return httpOkJson(
        PayloadBuilders.serverConfig(currentConfig, modelName, !isIdle, modelPrefsKey, serviceContext),
      )
    }
    val obj = try {
      Json.parseToJsonElement(body).jsonObject
    } catch (e: Exception) {
      return httpBadRequest("Invalid JSON body: ${e.message?.take(200) ?: "parse error"}", e)
    }
    return try {
      val reqTemperature = parseConfigDouble(obj, "temperature")
      val reqMaxTokens = parseConfigInt(obj, "max_tokens")
      val reqTopK = parseConfigInt(obj, "top_k")
      val reqTopP = parseConfigDouble(obj, "top_p")
      val reqThinking = parseConfigBool(obj, "thinking_enabled")
      val reqThinkingBudget = parseConfigInt(obj, "thinking_budget")
      synchronized(configLock) {
        val base = model?.configValues ?: ServerPrefs.getInferenceConfig(serviceContext, modelPrefsKey) ?: emptyMap()
        // While the model is unloaded, the saved settings can be empty, so its own values fill the gaps.
        val knownModel = model ?: modelLifecycle.keepAliveUnloadedModel
        rejectSettingsOfNpuModel(
          knownModel?.configValues.orEmpty() + base, knownModel?.fixedContextTokens,
          reqTemperature, reqMaxTokens, reqTopK, reqTopP,
        )
        if (knownModel?.isChat == false) rejectSettingsOfNonChatModel(obj, knownModel.type, knownModel.embeddingSizes.maxTokens, reqMaxTokens)
        val configUpdate = mergeInferenceConfig(
          base, model, reqTemperature, reqMaxTokens, reqTopK, reqTopP, reqThinking, reqThinkingBudget,
          isMaxTokensChecked = knownModel?.isEmbedding == true,
        )
        val changes = configUpdate.changes.toMutableList()
        val behaviorUpdates = parseBehaviorToggleUpdates(obj, changes)
        val specialUpdates = parseSpecialFieldUpdates(obj, modelPrefsKey, changes)
        if (changes.isEmpty()) {
          httpBadRequest("No recognized config fields")
        } else {
          // Apply only after all fields validate so an HTTP 400 is side-effect free.
          if (configUpdate.changes.isNotEmpty()) model?.configValues = configUpdate.values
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
            PayloadBuilders.serverConfig(
              configUpdate.values, modelName, !isIdle, modelPrefsKey, serviceContext, success = true,
              warning = MAX_TOKENS_NEEDS_RELOAD.takeIf {
                reqMaxTokens != null && model != null && configUpdate.values.maxTokensInt() != model.maxContextTokens
              },
            ),
          )
        }
      }
    } catch (e: ConfigFieldException) {
      httpBadRequest(e.message ?: "Invalid config field '${e.fieldName}'", e)
    } catch (e: Exception) {
      httpBadRequest("Invalid request body: ${e.message?.take(200) ?: "unknown error"}", e)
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
    isMaxTokensChecked: Boolean = false,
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
      val v = model?.fixedContextTokens ?: if (isMaxTokensChecked) raw else clampMaxTokens(raw)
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
        updated.remove(ConfigKeys.THINKING_BUDGET.id)
        changes.add("Thinking Budget: ${old ?: "unset"} → unset")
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
      return try {
        val enabled = Json.parseToJsonElement(body).jsonObject["enabled"] ?: return !currentState
        enabled.jsonPrimitive.booleanOrNull
      } catch (_: Exception) {
        null
      }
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
    val systemPrompt = parseConfigString(obj, "system_prompt")?.also { v ->
      val old = ServerPrefs.getSystemPrompt(serviceContext, modelPrefsKey)
      val oldDisplay = if (old.isBlank()) "(empty)" else "\"${old.take(40)}${if (old.length > 40) "…" else ""}\""
      val newDisplay = if (v.isBlank()) "(empty)" else "\"${v.take(40)}${if (v.length > 40) "…" else ""}\""
      changes.add("System Prompt: $oldDisplay → $newDisplay")
    }
    return SpecialFieldUpdates(defaultSeed, keepAliveMinutes, systemPrompt, modelPrefsKey)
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
      ServerService.resetKeepAliveTimer(serviceContext)
    }
    updates.systemPrompt?.let { ServerPrefs.setSystemPrompt(serviceContext, updates.modelPrefsKey, it) }
  }
}

private const val MAX_TOKENS_NEEDS_RELOAD =
  "max_tokens is the context size of the model. The new value applies after a reload (POST /v1/server/reload)."

private data class InferenceConfigUpdate(
  val values: Map<String, Any>,
  val changes: MutableList<String>,
  val thinkingEnabled: Boolean?,
)

private data class BehaviorToggleUpdate(val toggle: BooleanToggle, val value: Boolean)

private data class SpecialFieldUpdates(
  val defaultSeed: DefaultSeedUpdate,
  val keepAliveMinutes: Int?,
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

/** Throws for a value that the NPU would silently ignore, so that a client does not think it was applied. */
internal fun rejectSettingsOfNpuModel(
  currentConfig: Map<String, Any>,
  fixedContextTokens: Int?,
  temperature: Double?,
  maxTokens: Int?,
  topK: Int?,
  topP: Double?,
) {
  if (fixedContextTokens != null && maxTokens != null && maxTokens != fixedContextTokens) {
    throw ConfigFieldException("max_tokens", "$fixedContextTokens, the context size that is set by this NPU model")
  }
  if (Accelerator.entries.none { it.isNpu && it.label == currentConfig[ConfigKeys.ACCELERATOR.id] }) return
  listOf("temperature" to temperature, "top_k" to topK, "top_p" to topP).firstOrNull { it.second != null }?.let {
    throw ConfigFieldException(it.first, "no value, because the NPU does not use this setting")
  }
}

/** Throws for a value that a model of this [type] does not use, or that would stop its next load. */
internal fun rejectSettingsOfNonChatModel(obj: JsonObject, type: ModelType, supportedMaxTokens: List<Int>, maxTokens: Int?) {
  val unusedFields = if (type == ModelType.EMBEDDING) CHAT_ONLY_FIELDS else CHAT_ONLY_FIELDS + "max_tokens"
  unusedFields.firstOrNull(obj::containsKey)?.let {
    throw ConfigFieldException(it, "no value, because this setting is not for a model of the type ${type.label}")
  }
  if (maxTokens != null && maxTokens !in supportedMaxTokens) {
    val expected = if (supportedMaxTokens.isEmpty()) "no value, because the model file does not show its sizes"
      else "one of the sizes of this model: ${supportedMaxTokens.joinToString()}"
    throw ConfigFieldException("max_tokens", expected)
  }
}

private val CHAT_ONLY_FIELDS =
  listOf("temperature", "top_k", "top_p", "thinking_enabled", "thinking_budget", "system_prompt")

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
    // null clears the field, as in "default_seed". It must not become the text "null".
    obj.getValue(field).jsonPrimitive.contentOrNull.orEmpty()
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
