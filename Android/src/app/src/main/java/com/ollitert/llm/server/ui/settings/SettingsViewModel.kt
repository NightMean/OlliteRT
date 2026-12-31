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

package com.ollitert.llm.server.ui.settings

import android.content.Context
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.prefs.DefaultModelGuard
import com.ollitert.llm.server.diagnostics.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.prefs.ClientIpAccessPolicy
import com.ollitert.llm.server.data.prefs.ClientIpPolicyMode
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository
import com.ollitert.llm.server.data.repository.PreferencesRepository
import com.ollitert.llm.server.data.repository.DefaultPreferencesRepository
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.allowlist.MODEL_ALLOWLIST_CACHE_PREFIX
import com.ollitert.llm.server.data.allowlist.MODEL_ALLOWLIST_OFFICIAL_FILENAME
import com.ollitert.llm.server.data.prefs.ServerBindMode
import com.ollitert.llm.server.data.repository.RequestLogRepository
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.repository.DefaultServerStateRepository
import com.ollitert.llm.server.data.repository.ServerStateRepository
import com.ollitert.llm.server.service.ServerService
import com.ollitert.llm.server.service.inference.BridgeUtils
import com.ollitert.llm.server.service.thermal.AndroidThermalSensors
import com.ollitert.llm.server.service.thermal.ThermalReadings
import com.ollitert.llm.server.ui.common.matchesSearchQuery
import com.ollitert.llm.server.ui.settings.CardId
import com.ollitert.llm.server.ui.settings.SettingDef
import com.ollitert.llm.server.ui.settings.SettingEntry
import com.ollitert.llm.server.ui.settings.allCardDefs
import com.ollitert.llm.server.ui.settings.allSettingDefs
import com.ollitert.llm.server.di.IoDispatcher
import com.ollitert.llm.server.ui.settings.settingDefsByKey
import com.ollitert.llm.server.worker.UpdateCheckWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.ollitert.llm.server.service.resetKeepAliveTimer
import com.ollitert.llm.server.service.updateClientIpAccessPolicy
import com.ollitert.llm.server.floatingmonitor.resolveFloatingMonitorEnabled

private const val TAG = "OlliteRT.SettingsVM"

/** Switches to the setting that the screen shows only together with them. */
private val dependentSettingKeys = mapOf(
  KEEP_ALIVE.key to KEEP_ALIVE_TIMEOUT.key,
  THERMAL_PROTECTION.key to BATTERY_LIMIT.key,
  AUTO_UPDATE_CHECK.key to CHECK_FREQUENCY.key,
  STT_TRANSCRIPTION_PROMPT.key to STT_TRANSCRIPTION_PROMPT_TEXT.key,
)

/**
 * ViewModel for the Settings screen. Owns all settings state, validation,
 * change detection, search filtering, and save/reset logic.
 *
 * Uses [SettingEntry] instances for each persisted setting, enabling automatic
 * change detection, save, revert, and reset via iteration over [entryByKey].
 * The UI reads/writes entries directly (e.g. `entry.current`, `entry.update()`).
 */
@HiltViewModel
class SettingsViewModel @Inject constructor(
  @param:ApplicationContext private val context: Context,
  private val persistence: RequestLogRepository,
  private val protoDataStoreRepository: ProtoDataStoreRepository,
  private val preferencesRepository: PreferencesRepository = DefaultPreferencesRepository(context),
  private val serverStateRepository: ServerStateRepository = DefaultServerStateRepository(),
  private val logRetention: LogRetentionCoordinator =
    LogRetentionCoordinator(persistence, preferencesRepository),
  private val networkPolicy: NetworkPolicyCoordinator = NetworkPolicyCoordinator(context),
  @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val thermalSensors: AndroidThermalSensors,
) : ViewModel() {

  internal var thermalReadings by mutableStateOf(ThermalReadings())
    private set

  internal fun observeThermalReadings() = thermalSensors.subscribe { thermalReadings = it }

  val availableUpdateVersion = serverStateRepository.availableUpdateVersion
  val availableUpdateUrl = serverStateRepository.availableUpdateUrl
  val activeModelName = serverStateRepository.activeModelName

  var repoCount: Int by mutableIntStateOf(0)
    private set
  var enabledRepoCount: Int by mutableIntStateOf(0)
    private set

  init {
    refreshRepositoryCounts()
  }

  fun refreshRepositoryCounts() {
    viewModelScope.launch {
      try {
        val repos = withContext(ioDispatcher) { protoDataStoreRepository.readRepositories() }
        // Write on the main thread. The first composition creates this view model, and Compose
        // misses a write from another thread during it, so the card keeps the old text.
        repoCount = repos.size
        enabledRepoCount = repos.count { it.enabled }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to read the model sources", e)
      }
    }
  }

  // ─── Setting Entries (auto-generated from SettingDef metadata) ────────────
  // Each SettingEntry tracks saved + current value for one persisted setting.
  // Entries are created from the read lambda on each non-Custom SettingDef.

  // Bearer has derived state (enabled = token non-blank) — not a SettingDef
  val bearerEnabledEntry = SettingEntry(preferencesRepository.getBearerToken().isNotBlank())

  private val entryByKey: Map<String, SettingEntry<*>> = buildMap {
    for (def in allSettingDefs) {
      when (def) {
        is SettingDef.Toggle -> put(def.key, SettingEntry(def.read(preferencesRepository)))
        is SettingDef.TextInput -> put(def.key, SettingEntry(def.read(preferencesRepository)))
        is SettingDef.NumericInput -> put(def.key, SettingEntry(def.read(preferencesRepository)))
        is SettingDef.NumericWithUnit -> put(def.key, SettingEntry(def.read(preferencesRepository)))
        is SettingDef.NumericPlain -> put(def.key, SettingEntry(def.read(preferencesRepository)))
        is SettingDef.Dropdown -> put(def.key, SettingEntry(def.read(preferencesRepository)))
        is SettingDef.Custom -> {} // no persistence
      }
    }
    // Bearer token is a Custom def but has a manually-managed entry for UI state
    put("bearer_token", SettingEntry(preferencesRepository.getBearerToken()))
  }

  @Suppress("UNCHECKED_CAST")
  private fun <T> entry(key: String): SettingEntry<T> = entryByKey.getValue(key) as SettingEntry<T>

  // ─── Typed Accessors (preserve call-site readability) ──────────────────
  // Keys must match SettingDef.key values in the *SettingsDefs.kt files.
  val serverBindModeEntry get() = entry<String?>("server_bind_mode")
  val customBindAddressEntry get() = entry<String>("custom_bind_address")
  val portEntry get() = entry<Int>("host_port")
  val clientIpPolicyModeEntry get() = entry<String?>("client_ip_policy_mode")
  val clientIpRulesEntry get() = entry<String>("client_ip_rules")
  val bearerTokenEntry get() = entry<String>("bearer_token")
  val defaultModelEntry get() = entry<String?>("default_model")
  fun secondaryModelEntry(type: ModelType) = entry<String?>(SECONDARY_MODELS.getValue(type).key)
  val corsAllowedOriginsEntry get() = entry<String>("cors_origins")
  val keepScreenOnEntry get() = entry<Boolean>("keep_screen_awake")
  val floatingMonitorEntry get() = entry<Boolean>("floating_monitor")
  val autoExpandLogsEntry get() = entry<Boolean>("auto_expand_logs")
  val streamLogsPreviewEntry get() = entry<Boolean>("stream_response_preview")
  val compactImageDataEntry get() = entry<Boolean>("compact_image_data")
  val hideHealthLogsEntry get() = entry<Boolean>("hide_health_logs")
  val clearLogsOnStopEntry get() = entry<Boolean>("clear_logs_on_stop")
  val confirmClearLogsEntry get() = entry<Boolean>("confirm_clear_logs")
  val keepPartialResponseEntry get() = entry<Boolean>("keep_partial_response")
  val autoStartOnBootEntry get() = entry<Boolean>("start_on_boot")
  val batteryLimitEntry get() = entry<Int>(BATTERY_LIMIT.key)
  private val thermalProtectionEntry get() = entry<Boolean>(THERMAL_PROTECTION.key)
  val keepAliveEnabledEntry get() = entry<Boolean>("keep_alive")
  val keepAliveMinutesEntry get() = entry<Long>("keep_alive_timeout")
  val updateCheckEnabledEntry get() = entry<Boolean>("auto_update_check")
  val updateCheckIntervalHoursEntry get() = entry<Long>("check_frequency")
  val crossChannelNotifyEntry get() = entry<Boolean>("cross_channel_notify")
  val warmupEnabledEntry get() = entry<Boolean>("warmup_message")
  val eagerVisionInitEntry get() = entry<Boolean>("pre_init_vision")
  val customPromptsEnabledEntry get() = entry<Boolean>("custom_prompts")
  val autoTruncateHistoryEntry get() = entry<Boolean>("truncate_history")
  val autoTrimPromptsEntry get() = entry<Boolean>("trim_prompt")
  val ignoreClientSamplerParamsEntry get() = entry<Boolean>("ignore_client_params")
  val verboseDebugEnabledEntry get() = entry<Boolean>("verbose_debug")
  val notifShowRequestCountEntry get() = entry<Boolean>("notif_request_count")
  val sttTranscriptionPromptEntry get() = entry<Boolean>("stt_transcription_prompt")
  val sttTranscriptionPromptTextEntry get() = entry<String>("stt_transcription_prompt_text")
  val schemaInjectionEntry get() = entry<Boolean>("schema_injection_tool_calling")
  val logPersistenceEnabledEntry get() = entry<Boolean>("log_persistence_enabled")
  val logMaxEntriesEntry get() = entry<Int>("log_max_entries")
  val logAutoDeleteMinutesEntry get() = entry<Long>("log_auto_delete")
  val showRequestTypesEntry get() = entry<Boolean>("show_request_types")
  val showAdvancedMetricsEntry get() = entry<Boolean>("show_advanced_metrics")

  /** Reconciles the monitor preference against Android's authoritative overlay permission. */
  fun reconcileFloatingMonitorPermission(
    hasOverlayPermission: Boolean,
    requestedEnabled: Boolean = floatingMonitorEntry.current,
  ) {
    floatingMonitorEntry.update(
      resolveFloatingMonitorEnabled(
        requestedEnabled = requestedEnabled,
        hasOverlayPermission = hasOverlayPermission,
      ),
    )
  }

  // Advanced Timeouts
  val timeoutChatCompletionsEntry get() = entry<Long>("timeout_chat_completions")
  val timeoutResponsesEntry get() = entry<Long>("timeout_responses")
  val timeoutBlockingEntry get() = entry<Long>("timeout_blocking")
  val timeoutWarmupEntry get() = entry<Long>("timeout_warmup")
  val timeoutKeepAliveRecheckEntry get() = entry<Long>("timeout_keep_alive_recheck")
  val timeoutCleanupAwaitEntry get() = entry<Long>("timeout_cleanup_await")
  val defaultSeedEntry get() = entry<String>("default_seed")

  // ─── UI State (non-persisted) ────────────────────────────────────────────

  var portText by mutableStateOf(portEntry.saved.toString())

  /** Validation errors keyed by setting key. Compose-observable — reads trigger recomposition. */
  val validationErrors = mutableStateMapOf<String, String>()
  fun hasError(key: String): Boolean = key in validationErrors
  fun clearError(key: String) { validationErrors.remove(key) }

  // ─── Advanced Settings Collapse ──────────────────────────────────────────
  var advancedSettingsExpanded by mutableStateOf(false)
  val shouldAutoExpandAdvanced: Boolean get() =
    searchQuery.isNotBlank() && cardVisible(CardId.ADVANCED_SETTINGS)

  // ─── Dialog State ────────────────────────────────────────────────────────
  var showRestartDialog by mutableStateOf(false)
  var showClearPersistedDialog by mutableStateOf(false)
  var showTrimLogsDialog by mutableStateOf(false)
  var showResetDialog by mutableStateOf(false)
  var showDiscardDialog by mutableStateOf(false)

  /** True while a save from the unsaved changes dialog runs: the screen closes only when that save is complete. */
  var leaveAfterSave = false
  var showSupportSheet by mutableStateOf(false)
  var showTrimPromptWarning by mutableStateOf(false)

  // ─── Search ──────────────────────────────────────────────────────────────
  var searchQuery by mutableStateOf("")

  private var searchableTextByKey by mutableStateOf(buildSearchIndex(context))

  internal fun updateSearchResources(resourcesContext: Context) {
    searchableTextByKey = buildSearchIndex(resourcesContext)
  }

  private fun buildSearchIndex(resourcesContext: Context): Map<String, String> = buildMap {
    for (card in allCardDefs) {
      val cardTitle = resourcesContext.getString(card.titleRes)
      for (def in card.settings) {
        val label = resourcesContext.getString(def.labelRes)
        val desc = resourcesContext.getString(def.descriptionRes)
        val readings = if (def == THERMAL_PROTECTION) {
          " " + resourcesContext.getString(R.string.settings_battery_temperature) +
            " " + resourcesContext.getString(R.string.settings_thermal_status)
        } else ""
        put(def.key, "$label $desc $cardTitle$readings")
      }
    }
  }

  /** Returns true if an individual setting, or a setting that is part of its row, matches the current search query. */
  fun settingVisible(settingKey: String): Boolean {
    if (searchQuery.isBlank()) return true
    if (matchesSearch(settingKey)) return true
    val dependentKey = dependentSettingKeys[settingKey] ?: return false
    return matchesSearch(dependentKey)
  }

  private fun matchesSearch(settingKey: String): Boolean {
    val searchable = searchableTextByKey[settingKey] ?: return true
    return matchesSearchQuery(searchable, searchQuery)
  }

  /** Returns true if the card should be visible (any of its settings match). */
  fun cardVisible(cardKey: String): Boolean {
    if (searchQuery.isBlank()) return true
    val cardId = try { CardId.valueOf(cardKey.uppercase()) } catch (_: Exception) { return true }
    return cardVisible(cardId)
  }

  /** Returns true if the card should be visible (any of its settings match). */
  fun cardVisible(cardId: CardId): Boolean {
    if (searchQuery.isBlank()) return true
    val cardDef = allCardDefs.firstOrNull { it.id == cardId } ?: return true
    return cardDef.settings.any { settingVisible(it.key) }
  }

  /** Returns the SettingEntry for a toggle setting by key. */
  @Suppress("UNCHECKED_CAST")
  fun getToggleEntry(key: String): SettingEntry<Boolean>? {
    val def = settingDefsByKey[key]
    if (def !is SettingDef.Toggle) return null
    return entryByKey[key] as? SettingEntry<Boolean>
  }

  /** Whether a setting is interactive (not disabled by a parent dependency).
   *  Keys must match SettingDef.key values. Single source of truth for both
   *  enablement and the dimmed-alpha rendering below. */
  fun isSettingEnabled(key: String): Boolean = when (key) {
    "custom_bind_address" -> ServerBindMode.fromPreference(serverBindModeEntry.current) == ServerBindMode.CUSTOM
    "client_ip_rules" -> ClientIpPolicyMode.fromPreference(clientIpPolicyModeEntry.current) != ClientIpPolicyMode.ALLOW_ALL
    "start_on_boot" -> defaultModelEntry.current != null
    "keep_alive_timeout" -> keepAliveEnabledEntry.current
    THERMAL_PROTECTION.key -> thermalProtectionEntry.current || thermalReadings.available
    BATTERY_LIMIT.key -> thermalProtectionEntry.current && thermalReadings.batteryTenthsC != null
    "check_frequency" -> updateCheckEnabledEntry.current && UpdateCheckWorker.canPostUpdateNotification(context)
    "auto_update_check" -> true
    "log_max_entries", "log_auto_delete", "clear_all_logs" -> logPersistenceEnabledEntry.current
    else -> true
  }

  /** Alpha for settings that dim when their parent dependency is disabled.
   *  Deliberately derived from [isSettingEnabled] so the dependency rules
   *  cannot drift between the enabled flag and the visual state. */
  fun settingAlpha(key: String): Float = if (isSettingEnabled(key)) 1f else 0.4f

  /** Generates a new random bearer token for the server config UI. */
  fun generateBearerToken(): String = BridgeUtils.generateBearerToken()

  // ─── Change Detection ────────────────────────────────────────────────────

  private val effectiveBearerToken: String
    get() = if (bearerEnabledEntry.current) bearerTokenEntry.current else ""

  val hasUnsavedChanges: Boolean get() {
    // Port is stored as Int but edited as String — compare via parsed int
    val portChanged = portText != portEntry.saved.toString()
    // Bearer token uses effective value (blank when disabled)
    val bearerChanged = effectiveBearerToken != bearerTokenEntry.saved
    // All other entries use SettingEntry change detection (skip port & bearer token)
    val entryChanged = entryByKey.entries.any { (key, entry) ->
      key != "host_port" && key != "bearer_token" && entry.isChanged
    }
    return portChanged || bearerChanged || entryChanged
  }

  // ─── Save Logic ──────────────────────────────────────────────────────────

  sealed class SaveResult {
    data object Success : SaveResult()
    data class NeedsRestart(val keepScreenOn: Boolean) : SaveResult()
    data class ValidationError(val message: String) : SaveResult()
    data class NeedsTrimConfirmation(val currentCount: Int, val newMax: Int) : SaveResult()
  }

  /** Number of entries that the log keeps after a save, for the question about removed logs. */
  val logLimitAfterSave: Int
    get() = logRetention.logLimit(logMaxEntriesEntry.current, logPersistenceEnabledEntry.current)

  /** Wrapper that warns if saving would trim existing logs. */
  fun trySave(serverStatus: ServerStatus): SaveResult {
    // Check first: a number that is not valid must not lead to a question about removed logs.
    validateAll()?.let { return it }
    val currentCount = RequestLogStore.entries.value.size
    if (
      logRetention.wouldTrimLogs(
        newMaxEntries = logMaxEntriesEntry.current,
        maxEntriesChanged = logMaxEntriesEntry.isChanged,
        logPersistenceEnabled = logPersistenceEnabledEntry.current,
        logPersistenceChanged = logPersistenceEnabledEntry.isChanged,
      )
    ) {
      return SaveResult.NeedsTrimConfirmation(currentCount, logLimitAfterSave)
    }
    return save(serverStatus)
  }

  /** Saved at once, because the answer is about the model. The user can select the same model again without a change to save. */
  fun allowLowRam(modelName: String) = preferencesRepository.allowLowRam(modelName)

  /** Validates and persists all settings. Returns a result for the UI to act on. */
  fun save(serverStatus: ServerStatus): SaveResult {
    // ── Validation ──
    validateAll()?.let { return it }

    val port = portText.toIntOrNull() ?: return SaveResult.ValidationError(context.getString(R.string.validation_invalid_port))
    val network = networkPolicy.buildConfig(
      bindModePref = serverBindModeEntry.current,
      customAddress = customBindAddressEntry.current.trim(),
      policyModePref = clientIpPolicyModeEntry.current,
      rulesText = clientIpRulesEntry.current,
    )
    val config = when (network) {
      is NetworkPolicyCoordinator.BuildResult.Success -> network.config
      is NetworkPolicyCoordinator.BuildResult.Invalid -> return SaveResult.ValidationError(network.message)
    }
    // Before the first write, so that an error saves nothing.
    if (SECONDARY_MODELS.keys.map(::secondaryModelEntry).any { it.isChanged && DefaultModelGuard.isRemoved(it.current) }) {
      return SaveResult.ValidationError(context.getString(R.string.settings_secondary_model_unavailable))
    }
    if (defaultModelEntry.isChanged && !preferencesRepository.setDefaultModelName(defaultModelEntry.current)) {
      return SaveResult.ValidationError(context.getString(R.string.settings_default_model_unavailable))
    }
    if (!defaultModelEntry.isChanged) defaultModelEntry.reset(preferencesRepository.getDefaultModelName())
    for (type in SECONDARY_MODELS.keys) {
      val entry = secondaryModelEntry(type)
      if (!entry.isChanged) entry.reset(preferencesRepository.getSecondaryModelName(type))
      else if (!preferencesRepository.setSecondaryModelName(type, entry.current)) {
        return SaveResult.ValidationError(context.getString(R.string.settings_secondary_model_unavailable))
      }
    }
    customBindAddressEntry.update(config.bindConfig.customAddress)
    clientIpRulesEntry.update(config.compiledPolicy.normalizedRulesText)

    val isPortChanged = port != portEntry.saved
    val savedBindMode = ServerBindMode.fromPreference(serverBindModeEntry.saved)
    val bindMode = ServerBindMode.fromPreference(serverBindModeEntry.current)
    val isBindChanged = serverBindModeEntry.isChanged ||
      (customBindAddressEntry.isChanged &&
        (bindMode == ServerBindMode.CUSTOM || savedBindMode == ServerBindMode.CUSTOM))
    // Ktor installs CORS once at server startup, so origin changes need a restart.
    // All timeout settings are read live from ServerPrefs on each request/load/teardown.
    val isCorsChanged = corsAllowedOriginsEntry.isChanged
    val isRestartToggleChanged = allSettingDefs.any {
      it is SettingDef.Toggle && it.requiresRestart && entryByKey[it.key]?.isChanged == true
    }
    val needsRestart = isPortChanged || isBindChanged || isCorsChanged || isRestartToggleChanged
    val isServerActive = serverStatus == ServerStatus.RUNNING || serverStatus == ServerStatus.LOADING

    // Sync portEntry.current from portText before persisting (port is edited as String)
    portEntry.update(port)

    // ── Persist to SharedPreferences ──
    val retentionSnapshot = logRetention.snapshotPruningPrefs()
    // Bearer token uses effective value (blank when toggle is off)
    preferencesRepository.setBearerToken(effectiveBearerToken)
    // Persist related network fields atomically so readers never observe a mixed configuration.
    preferencesRepository.setServerBindConfig(config.bindConfig)
    preferencesRepository.setClientIpPolicyConfig(config.policyConfig)
    // All non-Custom settings: persist via the definition's write lambda
    for (def in allSettingDefs) {
      if (def.key in networkPolicy.settingKeys || def.key == "bearer_token" || def == DEFAULT_MODEL || def in SECONDARY_MODELS.values || def.card == CardId.HF_TOKEN) continue // managed separately
      val entry = entryByKey[def.key] ?: continue
      // The REST API can change a setting while this screen is open. Keep that value
      // when the user did not edit the setting here, and show it.
      if (entry.isChanged) persistViaDefinition(def, entry) else reloadViaDefinition(def, entry)
    }

    // ── Side effects ──
    ServerService.updateClientIpAccessPolicy(config.compiledPolicy.policy)
    if (thermalProtectionEntry.isChanged || batteryLimitEntry.isChanged) {
      ServerService.refreshThermalProtection()
    }
    if ((keepAliveEnabledEntry.isChanged || keepAliveMinutesEntry.isChanged) && isServerActive) {
      ServerService.resetKeepAliveTimer(context)
    }
    if (updateCheckEnabledEntry.isChanged || updateCheckIntervalHoursEntry.isChanged) {
      if (updateCheckEnabledEntry.current) UpdateCheckWorker.scheduleUpdateCheck(context)
      else UpdateCheckWorker.cancelUpdateCheck(context)
    }
    if (!crossChannelNotifyEntry.current) {
      val cached = serverStateRepository.availableUpdateVersion.value
      if (cached != null && !UpdateCheckWorker.isOwnChannelTag(cached)) {
        serverStateRepository.setAvailableUpdate(null, null)
        preferencesRepository.setCachedUpdateInfo(null, null, null)
      }
    }

    // ── Log changes ──
    logSettingsChanges(port)

    // ── Sync persistence layer ──
    logRetention.syncAfterSave(logPersistenceEnabledEntry.current, retentionSnapshot)

    // ── Advance saved baselines ──
    portEntry.apply()
    portText = port.toString()
    bearerEnabledEntry.apply()
    bearerTokenEntry.update(if (bearerEnabledEntry.current) bearerTokenEntry.current else "")
    bearerTokenEntry.apply()
    for ((key, entry) in entryByKey) {
      if (key != "host_port" && key != "bearer_token") entry.apply()
    }

    // Re-check live server status before triggering restart — the server may have crashed
    // or stopped between when the user opened Settings and when they pressed Save.
    val liveStatus = serverStateRepository.status.value
    val isStillActive = liveStatus == ServerStatus.RUNNING || liveStatus == ServerStatus.LOADING
    return if (needsRestart && isServerActive && isStillActive) {
      SaveResult.NeedsRestart(keepScreenOn = keepScreenOnEntry.current)
    } else {
      SaveResult.Success
    }
  }

  /** Replaces a setting that has no edits with the stored value. */
  @Suppress("UNCHECKED_CAST")
  private fun reloadViaDefinition(def: SettingDef, entry: SettingEntry<*>) {
    when (def) {
      is SettingDef.Toggle -> (entry as SettingEntry<Boolean>).reset(def.read(preferencesRepository))
      is SettingDef.TextInput -> (entry as SettingEntry<String>).reset(def.read(preferencesRepository))
      is SettingDef.NumericInput -> (entry as SettingEntry<Int>).reset(def.read(preferencesRepository))
      is SettingDef.NumericWithUnit -> (entry as SettingEntry<Long>).reset(def.read(preferencesRepository))
      is SettingDef.NumericPlain -> (entry as SettingEntry<Int>).reset(def.read(preferencesRepository))
      is SettingDef.Dropdown -> (entry as SettingEntry<String?>).reset(def.read(preferencesRepository))
      is SettingDef.Custom -> {}
    }
  }

  /** Persists a single setting via the definition's write lambda. */
  @Suppress("UNCHECKED_CAST")
  private fun persistViaDefinition(def: SettingDef, entry: SettingEntry<*>) {
    when (def) {
      is SettingDef.Toggle -> def.write(preferencesRepository, (entry as SettingEntry<Boolean>).current)
      is SettingDef.TextInput -> def.write(preferencesRepository, (entry as SettingEntry<String>).current)
      is SettingDef.NumericInput -> def.write(preferencesRepository, (entry as SettingEntry<Int>).current)
      is SettingDef.NumericWithUnit -> def.write(preferencesRepository, (entry as SettingEntry<Long>).current)
      is SettingDef.NumericPlain -> def.write(preferencesRepository, (entry as SettingEntry<Int>).current)
      is SettingDef.Dropdown -> def.write(preferencesRepository, (entry as SettingEntry<String?>).current)
      is SettingDef.Custom -> {}
    }
  }

  /**
   * Collects all settings changes into one grouped log entry.
   *
   * Log event text is intentionally English-only — these are diagnostic messages for the Logs tab,
   * not user-facing UI strings. They must be stable and grep-able across locales.
   */
  private fun logSettingsChanges(newPort: Int) {
    val changes = mutableListOf<String>()

    if (serverBindModeEntry.isChanged) {
      changes.add("Listen Mode: ${serverBindModeEntry.saved} → ${serverBindModeEntry.current}")
    }
    if (customBindAddressEntry.isChanged) changes.add("Custom Bind Address: changed")

    // Port: compared via parsed int (portText → int)
    if (newPort != portEntry.saved) changes.add("Port: ${portEntry.saved} → $newPort")

    if (clientIpPolicyModeEntry.isChanged) {
      changes.add("Client IP Policy: ${clientIpPolicyModeEntry.saved} → ${clientIpPolicyModeEntry.current}")
    }
    if (clientIpRulesEntry.isChanged) {
      changes.add(
        "Client IP Rules: ${SettingsChangeLogFormatter.countIpRules(clientIpRulesEntry.saved)} → " +
          "${SettingsChangeLogFormatter.countIpRules(clientIpRulesEntry.current)} rules",
      )
    }

    // Bearer token: derived state (enabled = token non-blank)
    val bearerWasEnabled = bearerTokenEntry.saved.isNotBlank()
    val bearerIsEnabled = effectiveBearerToken.isNotBlank()
    if (bearerWasEnabled != bearerIsEnabled) {
      changes.add("Bearer Auth: ${SettingsChangeLogFormatter.fmtToggle(bearerWasEnabled)} → ${SettingsChangeLogFormatter.fmtToggle(bearerIsEnabled)}")
    }

    // All other settings: iterate definitions and format changed entries
    for (def in allSettingDefs) {
      if (def.key in networkPolicy.settingKeys || def.key == "host_port" || def.key == "bearer_token") continue
      val entry = entryByKey[def.key] ?: continue
      if (!entry.isChanged) continue
      SettingsChangeLogFormatter.formatChange(context.getString(def.labelRes), def, entry)?.let { changes.add(it) }
    }

    if (changes.isNotEmpty()) {
      RequestLogStore.addEvent(
        "Settings updated (${changes.size} ${if (changes.size == 1) "change" else "changes"})",
        category = EventCategory.SETTINGS,
        body = changes.joinToString("\n"),
      )
    }
  }

  // ─── Reset ───────────────────────────────────────────────────────────────

  /**
   * Reset all settings to factory defaults using SettingDef metadata.
   * @param onSourcesReset called on a background thread when the custom model sources are gone.
   */
  @Suppress("UNCHECKED_CAST")
  fun resetToDefaults(onSourcesReset: () -> Unit = {}) {
    preferencesRepository.resetToDefaults()

    // Reset each entry to its definition's resetDefault (not fresh-install default)
    for (def in allSettingDefs) {
      val entry = entryByKey[def.key] ?: continue
      when (def) {
        // The cleared preference reads as the fresh-install default. Store the reset default where it differs.
        is SettingDef.Toggle -> {
          (entry as SettingEntry<Boolean>).reset(def.resetDefault)
          if (def.resetDefault != def.default) persistViaDefinition(def, entry)
        }
        is SettingDef.TextInput -> {
          (entry as SettingEntry<String>).reset(def.resetDefault)
          if (def.resetDefault != def.default) persistViaDefinition(def, entry)
        }
        is SettingDef.NumericInput -> (entry as SettingEntry<Int>).reset(def.default)
        is SettingDef.NumericWithUnit -> (entry as SettingEntry<Long>).reset(def.defaultValue)
        is SettingDef.NumericPlain -> (entry as SettingEntry<Int>).reset(def.default)
        is SettingDef.Dropdown -> (entry as SettingEntry<String?>).reset(def.resetDefault)
        is SettingDef.Custom -> {}
      }
    }

    // Reset bearer state (derived, not a SettingDef)
    bearerEnabledEntry.reset(false)
    bearerTokenEntry.reset("")

    // Reset UI state
    portText = portEntry.saved.toString()
    validationErrors.clear()

    // Side effects
    logRetention.syncAfterReset()
    UpdateCheckWorker.scheduleUpdateCheck(context)
    ServerService.updateClientIpAccessPolicy(ClientIpAccessPolicy.ALLOW_ALL)
    ServerService.refreshThermalProtection()

    viewModelScope.launch(ioDispatcher) {
      // The screen closes right after a reset, and that must not stop the work halfway.
      withContext(NonCancellable) {
        try {
          protoDataStoreRepository.resetRepositories()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          // The sources stay in place, so their cached lists must stay too.
          Log.e(TAG, "Failed to reset the model sources", e)
          return@withContext
        }
        val dir = context.getExternalFilesDir(null)
        if (dir != null) {
          // Delete only custom repo caches; keep the built-in official allowlist which ships with the APK.
          dir.listFiles { _, name ->
            name.startsWith(MODEL_ALLOWLIST_CACHE_PREFIX) && name.endsWith(".json")
              && name != MODEL_ALLOWLIST_OFFICIAL_FILENAME
          }?.forEach { it.delete() }
        }
        refreshRepositoryCounts()
        onSourcesReset()
      }
    }
  }

  fun isHaIntegrationEnabled(): Boolean = preferencesRepository.isHaIntegrationEnabled()

  fun setHaIntegrationEnabled(enabled: Boolean) {
    preferencesRepository.setHaIntegrationEnabled(enabled)
  }

  fun syncCrossChannelNotify() {
    preferencesRepository.setCrossChannelNotifyEnabled(crossChannelNotifyEntry.current)
    crossChannelNotifyEntry.apply() // This value is stored now, so a later change back is an edit.
  }

  // ─── Validation ──────────────────────────────────────────────────────────

  /** Validates all settings and marks the ones with an error. Returns the first error, or null. */
  private fun validateAll(): SaveResult.ValidationError? {
    restoreDisabledNumbers()
    validationErrors.clear()
    // Both signals can disappear between switching protection on and saving.
    if (thermalProtectionEntry.current && !thermalProtectionEntry.saved && !thermalReadings.available) {
      validationErrors[THERMAL_PROTECTION.key] = context.getString(R.string.settings_thermal_no_readings)
    }
    for (def in allSettingDefs) {
      val entry = entryByKey[def.key] ?: continue
      validateSetting(def, entry)?.let { validationErrors[def.key] = it }
    }
    return validationErrors.values.firstOrNull()?.let { SaveResult.ValidationError(it) }
  }

  /** A disabled setting is not validated, so a number that is not valid gets its stored value back. */
  @Suppress("UNCHECKED_CAST")
  private fun restoreDisabledNumbers() {
    for (def in allSettingDefs) {
      if (isSettingEnabled(def.key)) continue
      val entry = entryByKey[def.key] ?: continue
      when (def) {
        is SettingDef.NumericInput -> (entry as SettingEntry<Int>).run { if (current !in def.min..def.max) update(saved) }
        is SettingDef.NumericWithUnit -> (entry as SettingEntry<Long>).run { if (current !in def.min..def.max) update(saved) }
        is SettingDef.NumericPlain -> (entry as SettingEntry<Int>).run { if (current !in def.min..def.max) update(saved) }
        else -> {}
      }
    }
  }

  /** Validates a single setting against its definition's constraints. Returns an error message or null. */
  @Suppress("UNCHECKED_CAST")
  private fun validateSetting(def: SettingDef, entry: SettingEntry<*>): String? {
    if (!isSettingEnabled(def.key)) return null

    return when (def) {
      is SettingDef.NumericInput -> {
        // Port is edited as String (portText), not directly from entry
        if (def.key == "host_port") {
          if (portText.isBlank()) return context.getString(R.string.validation_port_required)
          val port = portText.toIntOrNull()
          if (port == null || port !in def.min..def.max)
            return context.getString(R.string.validation_port_range, def.min, def.max)
          null
        } else {
          val value = (entry as SettingEntry<Int>).current
          if (value !in def.min..def.max) {
            val label = context.getString(def.labelRes)
            context.getString(R.string.validation_numeric_range, label, def.min, def.max)
          } else null
        }
      }
      is SettingDef.NumericWithUnit -> {
        @Suppress("UNCHECKED_CAST")
        val value = (entry as SettingEntry<Long>).current
        if (value !in def.min..def.max) {
          formatNumericWithUnitRangeError(def, value, context)
        } else null
      }
      is SettingDef.NumericPlain -> {
        val value = (entry as SettingEntry<Int>).current
        if (value !in def.min..def.max) {
          val label = context.getString(def.labelRes)
          context.getString(R.string.validation_numeric_range, label, def.min, def.max)
        } else null
      }
      is SettingDef.TextInput -> {
        if (def.key == "client_ip_rules") {
          networkPolicy.validateRulesText(
            clientIpPolicyModeEntry.current,
            (entry as SettingEntry<String>).current,
          )
        } else {
          def.validate?.invoke((entry as SettingEntry<String>).current, context)
        }
      }
      else -> null
    }
  }

  // ─── Utility ─────────────────────────────────────────────────────────────

  companion object {
    internal fun formatNumericWithUnitRangeError(
      def: SettingDef.NumericWithUnit,
      baseValue: Long,
      context: Context,
    ): String {
      val label = context.getString(def.labelRes)
      val (_, displayUnit) = def.fromBaseUnit(baseValue)
      val multiplier = def.toBaseUnit(1L, displayUnit)
      val displayMin = (def.min + multiplier - 1) / multiplier
      val displayMax = def.max / multiplier
      return context.getString(R.string.validation_numeric_range_with_unit, label, displayMin, displayMax, displayUnit)
    }
  }
}
