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
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.BuildConfig
import androidx.core.content.edit

private const val PREFS_NAME = "llm_http_prefs"

// ═══════════════════════════════════════════════════════════════════════════
// § Model Config — default model, inference config, system prompts, recommendations
// ═══════════════════════════════════════════════════════════════════════════

private const val KEY_DEFAULT_MODEL_NAME = "default_model_name"
private const val KEY_SECONDARY_MODEL_NAME = "second_model_name"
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

// ═══════════════════════════════════════════════════════════════════════════
// § Keep Alive — auto-unload model after idle timeout to free RAM
// ═══════════════════════════════════════════════════════════════════════════

private const val KEY_KEEP_ALIVE_ENABLED = "keep_alive_enabled"
private const val KEY_KEEP_ALIVE_MINUTES = "keep_alive_minutes"
private const val DEFAULT_KEEP_ALIVE_ENABLED = false
private const val DEFAULT_KEEP_ALIVE_MINUTES = 5
internal const val MIN_KEEP_ALIVE_MINUTES = 1
internal const val MAX_KEEP_ALIVE_MINUTES = 7200

// ═══════════════════════════════════════════════════════════════════════════
// § Model Update Detection — allowlist version, ignored updates
// ═══════════════════════════════════════════════════════════════════════════

private const val KEY_ALLOWLIST_CONTENT_VERSION = "allowlist_content_version"
private const val KEY_IGNORED_MODEL_UPDATES = "ignored_model_updates"
private const val KEY_FAVORITE_MODELS = "favorite_models"
private const val KEY_LOW_RAM_MODELS = "low_ram_allowed_models"
private const val KEY_COMPLETED_IMPORTED_RENAME = "completed_imported_rename"
private const val KEY_IMPORTED_RENAME_SYNC = "imported_rename_sync"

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
  private val SHOW_MODEL_RECOMMENDATIONS = BoolPref(KEY_SHOW_MODEL_RECOMMENDATIONS, true)
  private val FLOATING_MONITOR_ENABLED = BoolPref(KEY_FLOATING_MONITOR_ENABLED, false)
  private val FLOATING_MONITOR_X_FRACTION = FloatPref(KEY_FLOATING_MONITOR_X_FRACTION, FloatingMonitorPlacement.DEFAULT.xFraction)
  private val FLOATING_MONITOR_Y_FRACTION = FloatPref(KEY_FLOATING_MONITOR_Y_FRACTION, FloatingMonitorPlacement.DEFAULT.yFraction)

  // UI Preferences
  private val MODELSCOPE_SITE = StringPref("modelscope_site", "INTERNATIONAL")
  private val MODELSCOPE_AI_TOKEN = StringPref("modelscope_ai_token", "")
  private val MODELSCOPE_CN_TOKEN = StringPref("modelscope_cn_token", "")
  private val ACKNOWLEDGED_MODELSCOPE_FAILURES = StringPref("acknowledged_modelscope_failures", "")

  internal fun getModelScopeSite(context: Context): String = get(context, MODELSCOPE_SITE)
  internal fun setModelScopeSite(context: Context, site: String) = set(context, MODELSCOPE_SITE, site)
  fun getModelScopeToken(context: Context, international: Boolean): String =
    get(context, if (international) MODELSCOPE_AI_TOKEN else MODELSCOPE_CN_TOKEN)
  fun setModelScopeToken(context: Context, international: Boolean, token: String) =
    set(context, if (international) MODELSCOPE_AI_TOKEN else MODELSCOPE_CN_TOKEN, token.trim())

  internal fun getAcknowledgedModelScopeFailures(context: Context): List<String> =
    get(context, ACKNOWLEDGED_MODELSCOPE_FAILURES).split(',').filter(String::isNotEmpty)

  @Synchronized internal fun acknowledgeModelScopeFailure(context: Context, id: String): List<String> {
    val acknowledged = getAcknowledgedModelScopeFailures(context)
    if (id in acknowledged) return acknowledged
    val updated = acknowledged + id
    set(context, ACKNOWLEDGED_MODELSCOPE_FAILURES, updated.joinToString(","))
    return updated
  }

  @Synchronized internal fun forgetModelScopeFailureAcknowledgements(context: Context, obsoleteFailures: Set<String>) {
    if (obsoleteFailures.isEmpty()) return
    val acknowledged = getAcknowledgedModelScopeFailures(context)
    val remaining = acknowledged.filterNot(obsoleteFailures::contains)
    if (remaining != acknowledged) set(context, ACKNOWLEDGED_MODELSCOPE_FAILURES, remaining.joinToString(","))
  }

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

  fun setDefaultModelName(context: Context, modelName: String?): Boolean =
    DefaultModelGuard.assign(modelName) {
      synchronized(this) {
        prefs(context).edit {
          if (modelName != null) putString(KEY_DEFAULT_MODEL_NAME, modelName)
          else remove(KEY_DEFAULT_MODEL_NAME)
        }
      }
    }

  /** The embedding model that starts next to the default model. */
  fun getSecondaryModelName(context: Context): String? = prefs(context).getString(KEY_SECONDARY_MODEL_NAME, null)

  fun setSecondaryModelName(context: Context, modelName: String?): Boolean =
    DefaultModelGuard.assign(modelName) {
      synchronized(this) {
        prefs(context).edit {
          if (modelName != null) putString(KEY_SECONDARY_MODEL_NAME, modelName)
          else remove(KEY_SECONDARY_MODEL_NAME)
        }
      }
    }

  /** The user accepted that this model can load next to another one, although the phone probably has too little RAM for both. */
  fun isLowRamAllowed(context: Context, modelName: String): Boolean =
    modelName in prefs(context).getStringSet(KEY_LOW_RAM_MODELS, emptySet()).orEmpty()

  @Synchronized fun allowLowRam(context: Context, modelName: String) {
    val names = prefs(context).getStringSet(KEY_LOW_RAM_MODELS, emptySet()).orEmpty()
    prefs(context).edit { putStringSet(KEY_LOW_RAM_MODELS, names + modelName) }
  }

  @Synchronized fun askAgainAboutLowRam(context: Context, modelName: String) {
    val names = prefs(context).getStringSet(KEY_LOW_RAM_MODELS, emptySet()).orEmpty()
    if (modelName in names) prefs(context).edit { putStringSet(KEY_LOW_RAM_MODELS, names - modelName) }
  }

  /** Persist model references together before the catalog entry is removed. */
  @Synchronized fun clearDiscoveredModelReferences(context: Context, modelName: String) {
    val preferences = prefs(context)
    val previousDefault = preferences.getString(KEY_DEFAULT_MODEL_NAME, null)
    val previousSecond = preferences.getString(KEY_SECONDARY_MODEL_NAME, null)
    val previousFavorites = preferences.getStringSet(KEY_FAVORITE_MODELS, emptySet()).orEmpty().toSet()
    val clearDefault = previousDefault.equals(modelName, ignoreCase = true)
    val clearSecond = previousSecond.equals(modelName, ignoreCase = true)
    val clearFavorite = modelName in previousFavorites
    val edit = preferences.edit()
    if (clearDefault) edit.remove(KEY_DEFAULT_MODEL_NAME)
    if (clearSecond) edit.remove(KEY_SECONDARY_MODEL_NAME)
    if (clearFavorite) edit.putStringSet(KEY_FAVORITE_MODELS, previousFavorites - modelName)
    if (!edit.commit()) {
      // A failed SharedPreferences commit updates memory. Restore it so a retry
      // still sees which references must be cleared before removing the entry.
      val restore = preferences.edit()
      if (clearDefault) restore.putString(KEY_DEFAULT_MODEL_NAME, previousDefault)
      if (clearSecond) restore.putString(KEY_SECONDARY_MODEL_NAME, previousSecond)
      if (clearFavorite) restore.putStringSet(KEY_FAVORITE_MODELS, previousFavorites)
      restore.commit()
      throw java.io.IOException("Could not clear discovered model preferences")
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

  @Synchronized fun setSystemPrompt(context: Context, modelName: String, prompt: String) {
    prefs(context).edit { putString(KEY_PREFIX_SYSTEM_PROMPT + modelName, prompt) }
  }

  /**
   * Persist inference config values (temperature, max tokens, etc.) for a specific model.
   * Stored as a JSON string so it survives app restarts. Values are keyed by ConfigKey label.
   */
  @Synchronized fun setInferenceConfig(context: Context, modelName: String, configValues: Map<String, Any>) {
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

  /** Earlier versions could store 0, and then the model never unloads. */
  fun getKeepAliveMinutes(context: Context): Int =
    get(context, KEEP_ALIVE_MINUTES).takeIf { it in MIN_KEEP_ALIVE_MINUTES..MAX_KEEP_ALIVE_MINUTES } ?: DEFAULT_KEEP_ALIVE_MINUTES
  fun setKeepAliveMinutes(context: Context, minutes: Int) = set(context, KEEP_ALIVE_MINUTES, minutes.coerceAtLeast(0))

  // ══════════════════════════════════════════════════════════════════════════
  // § Model Update Detection
  // ══════════════════════════════════════════════════════════════════════════

  fun getAllowlistContentVersion(context: Context): Int = get(context, ALLOWLIST_CONTENT_VERSION)
  fun setAllowlistContentVersion(context: Context, version: Int) = set(context, ALLOWLIST_CONTENT_VERSION, version)

  fun getFavoriteModels(context: Context): Set<String> =
    prefs(context).getStringSet(KEY_FAVORITE_MODELS, emptySet())?.toSet() ?: emptySet()

  @Synchronized fun setFavoriteModels(context: Context, names: Set<String>) {
    prefs(context).edit { putStringSet(KEY_FAVORITE_MODELS, names.toSet()) }
  }

  @Synchronized fun syncModelPreferences(context: Context): Boolean = syncModelPreferences(prefs(context))

  @Synchronized internal fun syncModelPreferences(prefs: android.content.SharedPreferences): Boolean =
    prefs.edit().remove(KEY_COMPLETED_IMPORTED_RENAME).commit()

  @Synchronized fun setModelFavorite(context: Context, name: String, favorite: Boolean): Set<String> {
    val updated = getFavoriteModels(context).toMutableSet()
    if (favorite) updated.add(name) else updated.remove(name)
    prefs(context).edit { putStringSet(KEY_FAVORITE_MODELS, updated.toSet()) }
    return updated.toSet()
  }

  /** Commit all preference changes together; replay is safe after an interrupted rename. */
  @Synchronized fun completeImportedRename(context: Context, oldFile: String, newFile: String, oldId: String, newId: String): Boolean =
    completeImportedRename(prefs(context), oldFile, newFile, oldId, newId)

  @Synchronized internal fun completeImportedRename(prefs: android.content.SharedPreferences, oldFile: String, newFile: String, oldId: String, newId: String): Boolean {
    val operationKey = "${oldFile.length}:$oldFile$newFile"
    if (prefs.getString(KEY_COMPLETED_IMPORTED_RENAME, null) == operationKey) {
      // A failed commit may have updated memory without reaching disk. Force a new
      // generation so a successful retry durably writes the entire preference state.
      return prefs.edit().putBoolean(KEY_IMPORTED_RENAME_SYNC, !prefs.getBoolean(KEY_IMPORTED_RENAME_SYNC, false)).commit()
    }
    val editor = prefs.edit()
    for (key in listOf(KEY_FAVORITE_MODELS, KEY_LOW_RAM_MODELS)) {
      val names = (prefs.getStringSet(key, emptySet()) ?: emptySet()).toMutableSet()
      if (names.remove(oldId)) {
        names.add(newId)
        editor.putStringSet(key, names.toSet())
      }
    }
    for (prefix in listOf(KEY_PREFIX_SYSTEM_PROMPT, KEY_PREFIX_INFERENCE_CONFIG)) {
      val oldKey = prefix + oldFile
      val newKey = prefix + newFile
      val value = prefs.getString(oldKey, null)
      if (value != null) editor.putString(newKey, value) else editor.remove(newKey)
      editor.remove(oldKey)
    }
    editor.putString(KEY_COMPLETED_IMPORTED_RENAME, operationKey)
    for (key in listOf(KEY_DEFAULT_MODEL_NAME, KEY_SECONDARY_MODEL_NAME)) {
      val model = prefs.getString(key, null)
      if (model.equals(oldFile, ignoreCase = true) || model.equals(oldId, ignoreCase = true)) editor.putString(key, newId)
    }
    return editor.commit()
  }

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

  // TODO: Remove after 1.0.0 — one-time migration for the longer default of the cleanup wait.
  fun removeOldCleanupAwaitDefault(context: Context) {
    ServerPrefsMigrations.removeOldCleanupAwaitDefault(prefs(context))
  }

  // ══════════════════════════════════════════════════════════════════════════
  // § Reset & Diagnostics
  // ══════════════════════════════════════════════════════════════════════════

  /**
   * Clear all settings and restore defaults. Wipes the entire SharedPreferences store,
   * including per-model inference configs and system prompts.
   * The cached prefs instance is invalidated so the next access picks up the cleared state.
   */
  @Synchronized fun resetToDefaults(context: Context) {
    prefs(context).edit {
      clear()
      // A value that the user saves later is not the old default, so the next start must keep it.
      putBoolean(KEY_CLEANUP_AWAIT_MIGRATION_DONE, true)
    }
    cachedPrefs = null
  }

  fun describeSettings(context: Context): Map<String, String> = describeSettings(prefs(context).all)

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

/** Texts without anything that the user wrote. A new text setting stays hidden until it is added here. */
private val SETTINGS_WITH_SAFE_TEXT = setOf(
  KEY_DEFAULT_MODEL_NAME, KEY_SECONDARY_MODEL_NAME, KEY_SERVER_BIND_MODE, KEY_CLIENT_IP_POLICY_MODE, KEY_DEFAULT_SEED,
  KEY_CACHED_LATEST_VERSION, KEY_CACHED_CROSS_CHANNEL_VERSION, KEY_ACCEPTED_NPU_LICENSE, "modelscope_site",
)

/** The settings for a problem report, without tokens, prompts, and addresses. */
internal fun describeSettings(settings: Map<String, *>): Map<String, String> = settings.toSortedMap().mapValues { (key, value) ->
  when {
    value is Boolean || value is Number -> value.toString()
    value is Set<*> -> "${value.size} entries"
    key in SETTINGS_WITH_SAFE_TEXT -> value.toString()
    key.startsWith(KEY_PREFIX_INFERENCE_CONFIG) -> describeInferenceConfig(decodeInferenceConfig(value.toString()))
    else -> describeHiddenText(value.toString())
  }
}

private fun describeInferenceConfig(config: Map<String, Any>?): String = config.orEmpty().entries.joinToString { (name, value) ->
  "$name=" + if (value is String && "accelerator" !in name) describeHiddenText(value) else value.toString()
}

private fun describeHiddenText(text: String) = if (text.isBlank()) "not set" else "set (${text.length} characters)"
