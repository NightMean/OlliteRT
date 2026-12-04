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

package com.ollitert.llm.server.data.prefs
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.common.FloatingMonitorPlacement

import android.content.Context
import android.util.Log
import com.ollitert.llm.server.BuildConfig
import androidx.core.content.edit

private const val PREFS_NAME = "llm_http_prefs"

// ═══════════════════════════════════════════════════════════════════════════
// § Model Config — default model, inference config, system prompts, recommendations
// ═══════════════════════════════════════════════════════════════════════════

private const val KEY_DEFAULT_MODEL_NAME = "default_model_name"
private const val KEY_DEFAULT_ASR_NAME = "default_asr_name"
private const val KEY_DEFAULT_TTS_NAME = "default_tts_name"
private const val KEY_SECONDARY_MODEL_NAME = "secondary_model_name"
private const val KEY_PREFIX_SYSTEM_PROMPT = "system_prompt_"
private const val KEY_PREFIX_INFERENCE_CONFIG = "inference_config_"
private const val KEY_SHOW_MODEL_RECOMMENDATIONS = "show_model_recommendations"
private const val KEY_WARMUP_ENABLED = "warmup_enabled"
private const val KEY_EAGER_VISION_INIT = "eager_vision_init"
private const val KEY_AUDIO_GPU_ACCELERATION = "audio_gpu_acceleration"
private const val KEY_CUSTOM_PROMPTS_ENABLED = "custom_prompts_enabled"
private const val KEY_AUTO_TRUNCATE_HISTORY = "auto_truncate_history"
private const val KEY_AUTO_TRIM_PROMPTS = "auto_trim_prompts"
private const val KEY_KEEP_PARTIAL_RESPONSE = "keep_partial_response"
private const val KEY_FLOATING_MONITOR_ENABLED = "floating_monitor_enabled"
private const val KEY_FLOATING_MONITOR_X_FRACTION = "floating_monitor_x_fraction"
private const val KEY_FLOATING_MONITOR_Y_FRACTION = "floating_monitor_y_fraction"
private const val KEY_SCHEMA_INJECTION_TOOL_CALLING = "schema_injection_tool_calling"
private const val KEY_MODEL_INSTANCE_COUNT = "model_instance_count"
private const val DEFAULT_MODEL_INSTANCE_COUNT = 1
private const val MAX_MODEL_INSTANCE_COUNT = 3

// ═══════════════════════════════════════════════════════════════════════════
// § Keep Alive — auto-unload model after idle timeout to free RAM
// ═══════════════════════════════════════════════════════════════════════════

private const val KEY_KEEP_ALIVE_ENABLED = "keep_alive_enabled"
private const val KEY_KEEP_ALIVE_MINUTES = "keep_alive_minutes"
private const val DEFAULT_KEEP_ALIVE_ENABLED = false
private const val DEFAULT_KEEP_ALIVE_MINUTES = 5

// ═══════════════════════════════════════════════════════════════════════════
// § Model Update Detection — allowlist version, ignored updates
// ═══════════════════════════════════════════════════════════════════════════

private const val KEY_ALLOWLIST_CONTENT_VERSION = "allowlist_content_version"
private const val KEY_IGNORED_MODEL_UPDATES = "ignored_model_updates"

// ═══════════════════════════════════════════════════════════════════════════
// § DataStore Corruption Recovery
// ═══════════════════════════════════════════════════════════════════════════

private const val KEY_CORRUPTED_DATASTORES = "corrupted_datastores"

private const val TAG = "OlliteRT.Prefs"

  // ── Typed pref accessors ──────────────────────────────────────────────
internal sealed class Pref<T>(val key: String, val default: T) {
  abstract fun read(prefs: android.content.SharedPreferences): T
  abstract fun write(editor: android.content.SharedPreferences.Editor, value: T): android.content.SharedPreferences.Editor
  }

internal class BoolPref(key: String, default: Boolean) : Pref<Boolean>(key, default) {
  override fun read(prefs: android.content.SharedPreferences) = prefs.getBoolean(key, default)
  override fun write(editor: android.content.SharedPreferences.Editor, value: Boolean) = editor.putBoolean(key, value)
  }

internal class IntPref(key: String, default: Int) : Pref<Int>(key, default) {
  override fun read(prefs: android.content.SharedPreferences) = prefs.getInt(key, default)
  override fun write(editor: android.content.SharedPreferences.Editor, value: Int) = editor.putInt(key, value)
  }

internal class LongPref(key: String, default: Long) : Pref<Long>(key, default) {
  override fun read(prefs: android.content.SharedPreferences) = prefs.getLong(key, default)
  override fun write(editor: android.content.SharedPreferences.Editor, value: Long) = editor.putLong(key, value)
  }

internal class FloatPref(key: String, default: Float) : Pref<Float>(key, default) {
  override fun read(prefs: android.content.SharedPreferences) = prefs.getFloat(key, default)
  override fun write(editor: android.content.SharedPreferences.Editor, value: Float) = editor.putFloat(key, value)
  }

internal class StringPref(key: String, default: String) : Pref<String>(key, default) {
  override fun read(prefs: android.content.SharedPreferences) = prefs.getString(key, default) ?: default
  override fun write(editor: android.content.SharedPreferences.Editor, value: String) = editor.putString(key, value)
  }

object ServerPrefs {

  /**
   * Cached SharedPreferences instance. Android's Context.getSharedPreferences() does its own
   * internal caching, but it still requires a synchronized map lookup + string hash on every call.
   * Caching here avoids ~59 redundant lookups per settings-read cycle, and more importantly avoids
   * the disk I/O on the very first call from any thread (Android loads the XML file synchronously
   * on first access to a given prefs name).
   */
  @Volatile private var cachedPrefs: android.content.SharedPreferences? = null

  internal fun prefs(context: Context): android.content.SharedPreferences =
    cachedPrefs ?: context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also { cachedPrefs = it }

  internal fun <T> get(context: Context, pref: Pref<T>): T = pref.read(prefs(context))

  internal fun <T> set(context: Context, pref: Pref<T>, value: T) {
    prefs(context).edit { pref.write(this, value) }
  }

  // ── Pref declarations (grouped by concern) ─────────────────────────────

  // Model Config
  private val WARMUP_ENABLED = BoolPref(KEY_WARMUP_ENABLED, true)
  private val EAGER_VISION_INIT = BoolPref(KEY_EAGER_VISION_INIT, false)
  private val AUDIO_GPU_ACCELERATION = BoolPref(KEY_AUDIO_GPU_ACCELERATION, false)
  private val CUSTOM_PROMPTS_ENABLED = BoolPref(KEY_CUSTOM_PROMPTS_ENABLED, false)
  private val AUTO_TRUNCATE_HISTORY = BoolPref(KEY_AUTO_TRUNCATE_HISTORY, false)
  private val AUTO_TRIM_PROMPTS = BoolPref(KEY_AUTO_TRIM_PROMPTS, false)
  private val KEEP_PARTIAL_RESPONSE = BoolPref(KEY_KEEP_PARTIAL_RESPONSE, false)
  private val SCHEMA_INJECTION_TOOL_CALLING = BoolPref(KEY_SCHEMA_INJECTION_TOOL_CALLING, true)
  private val MODEL_INSTANCE_COUNT = IntPref(KEY_MODEL_INSTANCE_COUNT, DEFAULT_MODEL_INSTANCE_COUNT)
  private val SHOW_MODEL_RECOMMENDATIONS = BoolPref(KEY_SHOW_MODEL_RECOMMENDATIONS, true)
  private val FLOATING_MONITOR_ENABLED = BoolPref(KEY_FLOATING_MONITOR_ENABLED, false)
  private val FLOATING_MONITOR_X_FRACTION = FloatPref(KEY_FLOATING_MONITOR_X_FRACTION, FloatingMonitorPlacement.DEFAULT.xFraction)
  private val FLOATING_MONITOR_Y_FRACTION = FloatPref(KEY_FLOATING_MONITOR_Y_FRACTION, FloatingMonitorPlacement.DEFAULT.yFraction)

  // UI Preferences

  // Log Persistence

  // Keep Alive
  private val KEEP_ALIVE_ENABLED = BoolPref(KEY_KEEP_ALIVE_ENABLED, DEFAULT_KEEP_ALIVE_ENABLED)
  private val KEEP_ALIVE_MINUTES = IntPref(KEY_KEEP_ALIVE_MINUTES, DEFAULT_KEEP_ALIVE_MINUTES)

  // Boot & Lifecycle

  // Developer / Debug

  // Request Queueing

  // Home Assistant / STT

  // GPU Availability

  // Update Check

  // Engagement Prompt

  // Model Update Detection
  private val ALLOWLIST_CONTENT_VERSION = IntPref(KEY_ALLOWLIST_CONTENT_VERSION, 0)

  // ══════════════════════════════════════════════════════════════════════════
  // § Server Network Config
  // ══════════════════════════════════════════════════════════════════════════

  fun getPort(context: Context): Int = ServerPrefsNetwork.getPort(prefs(context))

  fun save(context: Context, port: Int) {
    ServerPrefsNetwork.savePort(prefs(context), port)
  }

  fun getServerBindConfig(context: Context): ServerBindConfig =
    ServerPrefsNetwork.getServerBindConfig(prefs(context))

  /** Writes both listener fields in one editor transaction so startup never sees a mixed config. */
  fun setServerBindConfig(context: Context, config: ServerBindConfig) {
    ServerPrefsNetwork.setServerBindConfig(prefs(context), config)
  }

  fun getClientIpPolicyConfig(context: Context): ClientIpPolicyConfig =
    ServerPrefsNetwork.getClientIpPolicyConfig(prefs(context))

  /** Writes the policy and its rules atomically before the running server receives the compiled policy. */
  fun setClientIpPolicyConfig(context: Context, config: ClientIpPolicyConfig) {
    ServerPrefsNetwork.setClientIpPolicyConfig(prefs(context), config)
  }

  fun getBearerToken(context: Context): String =
    ServerPrefsNetwork.getBearerToken(prefs(context))

  fun setBearerToken(context: Context, token: String) {
    ServerPrefsNetwork.setBearerToken(prefs(context), token)
  }

  fun getHfToken(context: Context): String =
    ServerPrefsNetwork.getHfToken(prefs(context))

  fun setHfToken(context: Context, token: String) {
    ServerPrefsNetwork.setHfToken(prefs(context), token)
  }

  fun getCorsAllowedOrigins(context: Context): String =
    ServerPrefsNetwork.getCorsAllowedOrigins(prefs(context))

  fun setCorsAllowedOrigins(context: Context, origins: String) {
    ServerPrefsNetwork.setCorsAllowedOrigins(prefs(context), origins)
  }

  // ══════════════════════════════════════════════════════════════════════════
  // § Model Config
  // ══════════════════════════════════════════════════════════════════════════

  fun getDefaultModelName(context: Context): String? =
    prefs(context)
      .getString(KEY_DEFAULT_MODEL_NAME, null)

  fun setDefaultModelName(context: Context, modelName: String?) {
    prefs(context).edit {
      if (modelName != null) putString(KEY_DEFAULT_MODEL_NAME, modelName)
      else remove(KEY_DEFAULT_MODEL_NAME)
    }
  }

  fun getDefaultAsrName(context: Context): String? =
    prefs(context)
      .getString(KEY_DEFAULT_ASR_NAME, null)

  fun setDefaultAsrName(context: Context, modelName: String?) {
    prefs(context).edit {
      if (modelName != null) putString(KEY_DEFAULT_ASR_NAME, modelName)
      else remove(KEY_DEFAULT_ASR_NAME)
    }
  }

  fun getDefaultTtsName(context: Context): String? =
    prefs(context)
      .getString(KEY_DEFAULT_TTS_NAME, null)

  fun setDefaultTtsName(context: Context, modelName: String?) {
    prefs(context).edit {
      if (modelName != null) putString(KEY_DEFAULT_TTS_NAME, modelName)
      else remove(KEY_DEFAULT_TTS_NAME)
    }
  }

  /**
   * Persisted name of the pinned second model (second resident model,
   * any model type). Restored best-effort after each server start so the
   * second model stays across restarts without a manual reload.
   */
  fun getSecondaryModelName(context: Context): String? =
    prefs(context).getString(KEY_SECONDARY_MODEL_NAME, null)

  fun setSecondaryModelName(context: Context, modelName: String?) {
    prefs(context).edit {
      if (modelName != null) putString(KEY_SECONDARY_MODEL_NAME, modelName)
      else remove(KEY_SECONDARY_MODEL_NAME)
    }
  }

  fun isWarmupEnabled(context: Context): Boolean = get(context, WARMUP_ENABLED)
  fun setWarmupEnabled(context: Context, enabled: Boolean) = set(context, WARMUP_ENABLED, enabled)

  fun isEagerVisionInit(context: Context): Boolean = get(context, EAGER_VISION_INIT)
  fun setEagerVisionInit(context: Context, enabled: Boolean) = set(context, EAGER_VISION_INIT, enabled)
  fun isAudioGpuAccelerationEnabled(context: Context): Boolean = get(context, AUDIO_GPU_ACCELERATION)
  fun setAudioGpuAccelerationEnabled(context: Context, enabled: Boolean) = set(context, AUDIO_GPU_ACCELERATION, enabled)

  fun isCustomPromptsEnabled(context: Context): Boolean = get(context, CUSTOM_PROMPTS_ENABLED)
  fun setCustomPromptsEnabled(context: Context, enabled: Boolean) = set(context, CUSTOM_PROMPTS_ENABLED, enabled)

  fun isAutoTruncateHistory(context: Context): Boolean = get(context, AUTO_TRUNCATE_HISTORY)
  fun setAutoTruncateHistory(context: Context, enabled: Boolean) = set(context, AUTO_TRUNCATE_HISTORY, enabled)

  fun isAutoTrimPrompts(context: Context): Boolean = get(context, AUTO_TRIM_PROMPTS)
  fun setAutoTrimPrompts(context: Context, enabled: Boolean) = set(context, AUTO_TRIM_PROMPTS, enabled)

  fun isKeepPartialResponse(context: Context): Boolean = get(context, KEEP_PARTIAL_RESPONSE)
  fun setKeepPartialResponse(context: Context, enabled: Boolean) = set(context, KEEP_PARTIAL_RESPONSE, enabled)

  fun isSchemaInjectionToolCalling(context: Context): Boolean = get(context, SCHEMA_INJECTION_TOOL_CALLING)
  fun setSchemaInjectionToolCalling(context: Context, enabled: Boolean) = set(context, SCHEMA_INJECTION_TOOL_CALLING, enabled)

  /**
   * Number of independent engine+conversation instances to load per model.
   * 1 = single instance (legacy behavior); >1 = concurrent requests are spread
   * across instances so they generate in parallel. Each instance keeps its own
   * model weights in RAM, so 2× a model ≈ 2× its memory footprint.
   */
  /**
   * Server-global instance count (pre per-model). LEGACY: no longer read by
   * any load path — kept only so old pref values stay readable. Do NOT wire
   * this back in as a default: a stale global >1 once cold-started E4B at 2×
   * (7.4GB of GPU weights) and OOM-killed the phone.
   */
  fun getModelInstanceCount(context: Context): Int =
    get(context, MODEL_INSTANCE_COUNT).coerceIn(1, MAX_MODEL_INSTANCE_COUNT)

  fun setModelInstanceCount(context: Context, count: Int) =
    set(context, MODEL_INSTANCE_COUNT, count.coerceIn(1, MAX_MODEL_INSTANCE_COUNT))

  /**
   * Per-model instance count: the model's own saved `instance_count` config
   * value (set in the inference settings sheet). Defaults to 1 when the model
   * has no saved value — the legacy server-global pref is deliberately NOT a
   * fallback (see the note above).
   *
   * Reads the PERSISTED config, not model.configValues: the in-memory map has
   * materialized defaults (instance_count=1) for every model, which would mask
   * a missing saved value.
   */
  fun getModelInstanceCount(context: Context, model: Model?): Int {
    model?.let { m ->
      getInferenceConfig(context, m.prefsKey)?.instanceCount()
        ?.let { return it.coerceIn(1, MAX_MODEL_INSTANCE_COUNT) }
    }
    return DEFAULT_MODEL_INSTANCE_COUNT
  }

  fun isShowModelRecommendations(context: Context): Boolean = get(context, SHOW_MODEL_RECOMMENDATIONS)
  fun setShowModelRecommendations(context: Context, enabled: Boolean) = set(context, SHOW_MODEL_RECOMMENDATIONS, enabled)

  fun isFloatingMonitorEnabled(context: Context): Boolean = get(context, FLOATING_MONITOR_ENABLED)
  fun setFloatingMonitorEnabled(context: Context, enabled: Boolean) = set(context, FLOATING_MONITOR_ENABLED, enabled)

  fun getFloatingMonitorPlacement(context: Context): Pair<Float, Float> =
    get(context, FLOATING_MONITOR_X_FRACTION) to get(context, FLOATING_MONITOR_Y_FRACTION)

  /** Saves both normalized coordinates together so restoration cannot observe a mixed placement. */
  fun setFloatingMonitorPlacement(context: Context, xFraction: Float, yFraction: Float) {
    val placement = FloatingMonitorPlacement(xFraction, yFraction).clamped()
    prefs(context).edit {
      FLOATING_MONITOR_X_FRACTION.write(this, placement.xFraction)
      FLOATING_MONITOR_Y_FRACTION.write(this, placement.yFraction)
    }
  }

  fun getSystemPrompt(context: Context, modelName: String): String =
    prefs(context)
      .getString(KEY_PREFIX_SYSTEM_PROMPT + modelName, "") ?: ""

  fun setSystemPrompt(context: Context, modelName: String, prompt: String) {
    prefs(context).edit { putString(KEY_PREFIX_SYSTEM_PROMPT + modelName, prompt) }
  }

  /**
   * Persist inference config values (temperature, max tokens, etc.) for a specific model.
   * Stored as a JSON string so it survives app restarts. Values are keyed by ConfigKey label.
   */
  fun setInferenceConfig(context: Context, modelName: String, configValues: Map<String, Any>) {
    prefs(context).edit { putString(KEY_PREFIX_INFERENCE_CONFIG + modelName, encodeInferenceConfig(configValues)) }
  }

  /**
   * Load saved inference config values for a model. Returns null if no config was saved.
   * Values are returned as their JSON-native types (Int, Double, Boolean, String).
   */
  fun getInferenceConfig(context: Context, modelName: String): Map<String, Any>? {
    val jsonStr = prefs(context)
      .getString(KEY_PREFIX_INFERENCE_CONFIG + modelName, null) ?: return null
    return decodeInferenceConfig(jsonStr)
  }

  /** Removes any saved inference config overrides for a model, reverting it to defaults. */
  fun clearInferenceConfig(context: Context, modelName: String) {
    prefs(context).edit { remove(KEY_PREFIX_INFERENCE_CONFIG + modelName) }
  }

  // ══════════════════════════════════════════════════════════════════════════
  // § Keep Alive
  // ══════════════════════════════════════════════════════════════════════════

  fun isKeepAliveEnabled(context: Context): Boolean = get(context, KEEP_ALIVE_ENABLED)
  fun setKeepAliveEnabled(context: Context, enabled: Boolean) = set(context, KEEP_ALIVE_ENABLED, enabled)

  fun getKeepAliveMinutes(context: Context): Int = get(context, KEEP_ALIVE_MINUTES)
  fun setKeepAliveMinutes(context: Context, minutes: Int) = set(context, KEEP_ALIVE_MINUTES, minutes.coerceAtLeast(0))

  // ══════════════════════════════════════════════════════════════════════════
  // § Model Update Detection
  // ══════════════════════════════════════════════════════════════════════════

  fun getAllowlistContentVersion(context: Context): Int = get(context, ALLOWLIST_CONTENT_VERSION)
  fun setAllowlistContentVersion(context: Context, version: Int) = set(context, ALLOWLIST_CONTENT_VERSION, version)

  fun getIgnoredModelUpdates(context: Context): Set<String> =
    prefs(context).getStringSet(KEY_IGNORED_MODEL_UPDATES, emptySet()) ?: emptySet()

  fun addIgnoredModelUpdate(context: Context, nameVersion: String) {
    val current = getIgnoredModelUpdates(context).toMutableSet()
    current.add(nameVersion)
    prefs(context).edit { putStringSet(KEY_IGNORED_MODEL_UPDATES, current) }
  }

  fun removeIgnoredModelUpdate(context: Context, nameVersion: String) {
    val current = getIgnoredModelUpdates(context).toMutableSet()
    current.remove(nameVersion)
    prefs(context).edit { putStringSet(KEY_IGNORED_MODEL_UPDATES, current) }
  }

  // ══════════════════════════════════════════════════════════════════════════
  // § DataStore Corruption Recovery
  // ══════════════════════════════════════════════════════════════════════════

  fun getCorruptedDataStores(context: Context): Set<String> =
    prefs(context).getStringSet(KEY_CORRUPTED_DATASTORES, emptySet()) ?: emptySet()

  fun addCorruptedDataStore(context: Context, name: String) {
    val current = getCorruptedDataStores(context).toMutableSet()
    current.add(name)
    prefs(context).edit { putStringSet(KEY_CORRUPTED_DATASTORES, current) }
  }

  fun clearCorruptedDataStores(context: Context) {
    prefs(context).edit { remove(KEY_CORRUPTED_DATASTORES) }
  }

  // ══════════════════════════════════════════════════════════════════════════
  // § Advanced Timeouts
  // ══════════════════════════════════════════════════════════════════════════

  fun getTimeoutChatCompletions(context: Context): Long =
    ServerPrefsTimeouts.getTimeoutChatCompletions(prefs(context))

  fun setTimeoutChatCompletions(context: Context, seconds: Long) {
    ServerPrefsTimeouts.setTimeoutChatCompletions(prefs(context), seconds)
  }

  fun getTimeoutResponses(context: Context): Long =
    ServerPrefsTimeouts.getTimeoutResponses(prefs(context))

  fun setTimeoutResponses(context: Context, seconds: Long) {
    ServerPrefsTimeouts.setTimeoutResponses(prefs(context), seconds)
  }

  fun getTimeoutStreaming(context: Context): Long =
    ServerPrefsTimeouts.getTimeoutStreaming(prefs(context))

  fun setTimeoutStreaming(context: Context, seconds: Long) {
    ServerPrefsTimeouts.setTimeoutStreaming(prefs(context), seconds)
  }

  fun getTimeoutBlocking(context: Context): Long =
    ServerPrefsTimeouts.getTimeoutBlocking(prefs(context))

  fun setTimeoutBlocking(context: Context, seconds: Long) {
    ServerPrefsTimeouts.setTimeoutBlocking(prefs(context), seconds)
  }

  fun getTimeoutWarmup(context: Context): Long =
    ServerPrefsTimeouts.getTimeoutWarmup(prefs(context))

  fun setTimeoutWarmup(context: Context, seconds: Long) {
    ServerPrefsTimeouts.setTimeoutWarmup(prefs(context), seconds)
  }

  fun getTimeoutKeepAliveRecheckSeconds(context: Context): Long =
    ServerPrefsTimeouts.getTimeoutKeepAliveRecheckSeconds(prefs(context))

  fun setTimeoutKeepAliveRecheckSeconds(context: Context, seconds: Long) {
    ServerPrefsTimeouts.setTimeoutKeepAliveRecheckSeconds(prefs(context), seconds)
  }

  fun getTimeoutCleanupAwait(context: Context): Long =
    ServerPrefsTimeouts.getTimeoutCleanupAwait(prefs(context))

  fun setTimeoutCleanupAwait(context: Context, seconds: Long) {
    ServerPrefsTimeouts.setTimeoutCleanupAwait(prefs(context), seconds)
  }

  // ══════════════════════════════════════════════════════════════════════════
  // § Migrations
  // ══════════════════════════════════════════════════════════════════════════

  // TODO: Remove after 1.0.0 — one-time migration introduced in 0.9.0-beta.1 to move
  // per-model prefs from old keys (model.name) to stable keys (model.downloadFileName).
  fun migratePerModelKeys(context: Context, modelNameToDownloadFileName: Map<String, String>) {
    ServerPrefsMigrations.migratePerModelKeys(prefs(context), modelNameToDownloadFileName)
  }

  fun renameModelPrefsKey(context: Context, oldKey: String, newKey: String) {
    ServerPrefsMigrations.renameModelPrefsKey(prefs(context), oldKey, newKey)
  }

  // TODO: Remove after 1.0.0 — one-time migration introduced in 0.9.0 to rename
  // ha_stt_transcription_prompt → stt_transcription_prompt (setting is not HA-specific).
  fun migrateSttKeys(context: Context) {
    ServerPrefsMigrations.migrateSttKeys(prefs(context))
  }

  // ══════════════════════════════════════════════════════════════════════════
  // § Reset & Diagnostics
  // ══════════════════════════════════════════════════════════════════════════

  /**
   * Clear all settings and restore defaults. Wipes the entire SharedPreferences store,
   * including per-model inference configs and system prompts.
   * The cached prefs instance is invalidated so the next access picks up the cleared state.
   */
  fun resetToDefaults(context: Context) {
    prefs(context).edit { clear() }
    cachedPrefs = null
  }

  private val SENSITIVE_KEYS = setOf(KEY_BEARER_TOKEN, KEY_HF_TOKEN, KEY_CLIENT_IP_RULES)
  private val SENSITIVE_PREFIXES = listOf(KEY_PREFIX_SYSTEM_PROMPT, KEY_PREFIX_INFERENCE_CONFIG)

  private fun isSensitiveKey(key: String): Boolean =
    key in SENSITIVE_KEYS || SENSITIVE_PREFIXES.any { key.startsWith(it) }

  fun dumpToLogcat(context: Context) {
    Log.i(TAG, "=== Active Settings Snapshot ===")
    for ((key, value) in prefs(context).all.toSortedMap()) {
      val display = if (isSensitiveKey(key)) {
        if (value.toString().isBlank()) "not set" else "configured (redacted)"
      } else {
        value.toString()
      }
      Log.i(TAG, "$key = $display")
    }
    Log.i(TAG, "================================")
  }

  // ── Per-request snapshot ──────────────────────────────────────────────────

  fun captureRequestSnapshot(context: Context): RequestPrefsSnapshot =
    RequestPrefsSnapshot(
      autoTruncateHistory = isAutoTruncateHistory(context),
      autoTrimPrompts = isAutoTrimPrompts(context),
      ignoreClientSamplerParams = isIgnoreClientSamplerParams(context),
      defaultSeed = getDefaultSeed(context),
      eagerVisionInit = isEagerVisionInit(context),
      streamLogsPreview = isStreamLogsPreview(context),
      keepPartialResponse = isKeepPartialResponse(context),
      compactImageData = isCompactImageData(context),
      resolveClientHostnames = isResolveClientHostnames(context),
      hideHealthLogs = isHideHealthLogs(context),
      verboseDebug = isVerboseDebugEnabled(context),
      rejectWhenBusy = isRejectWhenBusy(context),
      sttTranscriptionPromptEnabled = isSttTranscriptionPromptEnabled(context),
      sttTranscriptionPromptText = getSttTranscriptionPromptText(context),
      schemaInjectionToolCalling = isSchemaInjectionToolCalling(context),
    )
}
