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

import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.common.ServerMetrics
import android.content.Context
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.prefs.DEFAULT_PORT
import com.ollitert.llm.server.data.prefs.ClientIpAccessPolicy
import com.ollitert.llm.server.data.prefs.ClientIpPolicyConfig
import com.ollitert.llm.server.data.prefs.ClientIpPolicyMode
import com.ollitert.llm.server.data.prefs.ServerBindConfig
import com.ollitert.llm.server.data.prefs.ServerBindMode
import com.ollitert.llm.server.data.repository.FakePreferencesRepository
import com.ollitert.llm.server.data.repository.RequestLogRepository
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.repository.DefaultServerStateRepository
import com.ollitert.llm.server.service.ServerService
import com.ollitert.llm.server.service.thermal.AndroidThermalSensors
import com.ollitert.llm.server.service.thermal.ThermalReadings
import com.ollitert.llm.server.data.repository.FakeProtoDataStoreRepository
import com.ollitert.llm.server.worker.UpdateCheckWorker
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.ollitert.llm.server.service.resetKeepAliveTimer
import com.ollitert.llm.server.service.updateClientIpAccessPolicy

// Manual construction (no Hilt test rules) with in-memory FakePreferencesRepository.
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

  @Test fun savingOtherSettingsDoesNotOverwriteProviderTokens() {
    fakePreferences.setHfToken("new-hf")
    fakePreferences.setModelScopeToken(true, "new-ai")
    fakePreferences.setModelScopeToken(false, "new-cn")
    assertTrue(vm.save(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)
    assertEquals("new-hf", fakePreferences.getHfToken())
    assertEquals("new-ai", fakePreferences.getModelScopeToken(true))
    assertEquals("new-cn", fakePreferences.getModelScopeToken(false))
  }

  @Test fun staleChoiceCannotRestoreRemovedModel() {
    val name = "removed-${java.util.UUID.randomUUID()}"
    com.ollitert.llm.server.data.prefs.DefaultModelGuard.beginRemoval(name)
    try {
      vm.defaultModelEntry.update("other")
      vm.secondaryModelEntry(ModelType.TEXT_TO_SPEECH).update(name)
      assertTrue(vm.save(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.ValidationError)
      assertNull("An error must save nothing", fakePreferences.getDefaultModelName())
      for (entry in listOf(vm.defaultModelEntry) + SECONDARY_MODELS.keys.map(vm::secondaryModelEntry)) {
        entry.update(name)
        assertTrue(vm.save(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.ValidationError)
        entry.reset(null)
      }
      assertNull(fakePreferences.getDefaultModelName())
      for (type in SECONDARY_MODELS.keys) assertNull(fakePreferences.getSecondaryModelName(type))
    } finally {
      com.ollitert.llm.server.data.prefs.DefaultModelGuard.finishRemoval(name, true)
    }
  }

  @Test fun saveKeepsNewerDefaultThatTheUserDidNotEdit() {
    fakePreferences.setDefaultModelName("newer")
    vm.secondaryModelEntry(ModelType.TEXT_TO_SPEECH).update("second")
    assertTrue(vm.save(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)
    assertEquals("newer", fakePreferences.getDefaultModelName())
    assertEquals("newer", vm.defaultModelEntry.current)
    assertEquals("second", fakePreferences.getSecondaryModelName(ModelType.TEXT_TO_SPEECH))
    assertNull(fakePreferences.getSecondaryModelName(ModelType.EMBEDDING))
  }

  @Test fun savingOneSettingKeepsAndShowsOtherSettingsChangedByTheApi() {
    fakePreferences.setKeepAliveEnabled(!vm.keepAliveEnabledEntry.saved)
    val fromApi = fakePreferences.isKeepAliveEnabled()
    vm.verboseDebugEnabledEntry.update(!vm.verboseDebugEnabledEntry.saved)
    assertTrue(vm.save(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)
    assertEquals(fromApi, fakePreferences.isKeepAliveEnabled())
    assertEquals(fromApi, vm.keepAliveEnabledEntry.current)
    assertEquals(vm.verboseDebugEnabledEntry.current, fakePreferences.isVerboseDebugEnabled())
  }

  private val testDispatcher = StandardTestDispatcher()
  private val mockContext: Context = mockk(relaxed = true)
  private val mockPersistence: RequestLogRepository = mockk(relaxed = true)
  private lateinit var fakePreferences: FakePreferencesRepository
  private lateinit var vm: SettingsViewModel
  private val sensors = mockk<AndroidThermalSensors>()
  private val report = slot<(ThermalReadings) -> Unit>()

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
    mockkObject(RequestLogStore)
    mockkObject(ServerService)
    mockkStatic("com.ollitert.llm.server.service.ServerServiceIntentsKt")
    mockkObject(ServerMetrics)
    mockkObject(UpdateCheckWorker)

    fakePreferences = FakePreferencesRepository()

    every { ServerService.resetKeepAliveTimer(any()) } returns Unit
    every { ServerService.updateClientIpAccessPolicy(any()) } returns Unit

    every { RequestLogStore.entries } returns mockk { every { value } returns emptyList() }
    every { RequestLogStore.addEvent(any(), any(), any(), any(), any()) } returns Unit
    every { RequestLogStore.clear() } returns Unit

    every { ServerMetrics.status } returns mockk { every { value } returns ServerStatus.STOPPED }

    every { UpdateCheckWorker.scheduleUpdateCheck(any()) } returns Unit
    every { UpdateCheckWorker.cancelUpdateCheck(any()) } returns Unit
    every { UpdateCheckWorker.canPostUpdateNotification(any()) } returns true

    vm = SettingsViewModel(
      mockContext,
      mockPersistence,
      FakeProtoDataStoreRepository(),
      fakePreferences,
      DefaultServerStateRepository(),
      LogRetentionCoordinator(mockPersistence, fakePreferences),
      NetworkPolicyCoordinator(mockContext),
      testDispatcher,
      sensors,
    )
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  companion object {
    // Once for the class, because removing the mocks after each test takes longer than the tests.
    // setUp resets them: mockkObject and mockkStatic clear the answers and calls of an existing mock.
    @AfterClass
    @JvmStatic
    fun removeMocks() = unmockkAll()
  }

  // --- Change Detection ---

  @Test
  fun noUnsavedChangesInitially() {
    assertFalse(vm.hasUnsavedChanges)
  }

  @Test
  fun portChangeDetected() {
    vm.portText = "9090"
    assertTrue(vm.hasUnsavedChanges)
  }

  @Test
  fun portRevertClearsChange() {
    vm.portText = "9090"
    vm.portText = DEFAULT_PORT.toString()
    assertFalse(vm.hasUnsavedChanges)
  }

  @Test
  fun toggleChangeDetected() {
    vm.keepScreenOnEntry.update(false)
    assertTrue(vm.hasUnsavedChanges)
  }

  @Test
  fun floatingMonitorPermissionReconciliationClearsAnUnpermittedEnablement() {
    vm.floatingMonitorEntry.update(true)

    vm.reconcileFloatingMonitorPermission(hasOverlayPermission = false)

    assertFalse(vm.floatingMonitorEntry.current)
  }

  @Test
  fun floatingMonitorPermissionReconciliationEnablesAfterAGrantedUserRequest() {
    vm.reconcileFloatingMonitorPermission(
      hasOverlayPermission = true,
      requestedEnabled = true,
    )

    assertTrue(vm.floatingMonitorEntry.current)
  }

  @Test
  fun toggleRevertClearsChange() {
    vm.keepScreenOnEntry.update(false)
    vm.keepScreenOnEntry.update(true)
    assertFalse(vm.hasUnsavedChanges)
  }

  @Test
  fun bearerTokenChangeDetected() {
    vm.bearerEnabledEntry.update(true)
    vm.bearerTokenEntry.update("secret")
    assertTrue(vm.hasUnsavedChanges)
  }

  @Test
  fun bearerTokenDisabledMeansEffectiveEmpty() {
    vm.bearerEnabledEntry.update(false)
    vm.bearerTokenEntry.update("secret")
    assertFalse(vm.hasUnsavedChanges)
  }

  @Test
  fun bearerEnabledWithBlankTokenPersistsBlankToken() {
    vm.bearerEnabledEntry.update(true)
    vm.bearerTokenEntry.update("   ")
    vm.save(ServerStatus.STOPPED)
    // When enabled with blank token, effectiveBearerToken is the blank string itself,
    // which the server treats as "auth disabled" (isBlank() check in requireAuth).
    assertEquals("   ", fakePreferences.getBearerToken())
  }

  @Test
  fun bearerEnabledWithEmptyTokenShowsNoUnsavedChanges() {
    // Starting state: bearer disabled (token was empty), so bearerEnabledEntry.saved = false
    // Enabling the toggle with an empty token shouldn't count as a meaningful change
    // because effectiveBearerToken = "" (same as saved)
    vm.bearerEnabledEntry.update(true)
    vm.bearerTokenEntry.update("")
    assertFalse(vm.hasUnsavedChanges)
  }

  // --- Dependency-Based Enabling ---

  @Test
  fun startOnBootDisabledWhenNoDefaultModel() {
    assertFalse(vm.isSettingEnabled("start_on_boot"))
  }

  @Test
  fun startOnBootEnabledWhenDefaultModelSet() {
    vm.defaultModelEntry.update("gemma-3-4b")
    assertTrue(vm.isSettingEnabled("start_on_boot"))
  }

  @Test
  fun keepAliveTimeoutDisabledWhenKeepAliveOff() {
    assertFalse(vm.isSettingEnabled("keep_alive_timeout"))
  }

  @Test
  fun keepAliveTimeoutEnabledWhenKeepAliveOn() {
    vm.keepAliveEnabledEntry.update(true)
    assertTrue(vm.isSettingEnabled("keep_alive_timeout"))
  }

  @Test
  fun logSubSettingsDisabledWhenPersistenceOff() {
    assertFalse(vm.isSettingEnabled("log_max_entries"))
    assertFalse(vm.isSettingEnabled("log_auto_delete"))
    assertFalse(vm.isSettingEnabled("clear_all_logs"))
  }

  @Test
  fun logSubSettingsEnabledWhenPersistenceOn() {
    vm.logPersistenceEnabledEntry.update(true)
    assertTrue(vm.isSettingEnabled("log_max_entries"))
    assertTrue(vm.isSettingEnabled("log_auto_delete"))
    assertTrue(vm.isSettingEnabled("clear_all_logs"))
  }

  @Test
  fun customBindAddressEnabledOnlyForCustomMode() {
    assertFalse(vm.isSettingEnabled("custom_bind_address"))
    vm.serverBindModeEntry.update(ServerBindMode.CUSTOM.preferenceValue)
    assertTrue(vm.isSettingEnabled("custom_bind_address"))
  }

  @Test
  fun clientIpRulesEnabledOnlyForActivePolicy() {
    assertFalse(vm.isSettingEnabled("client_ip_rules"))
    vm.clientIpPolicyModeEntry.update(ClientIpPolicyMode.ALLOW_ONLY.preferenceValue)
    assertTrue(vm.isSettingEnabled("client_ip_rules"))
  }

  // --- Alpha ---

  @Test
  fun settingAlphaFullWhenEnabled() {
    vm.keepAliveEnabledEntry.update(true)
    assertEquals(1f, vm.settingAlpha("keep_alive_timeout"))
  }

  @Test
  fun settingAlphaDimmedWhenDisabled() {
    assertEquals(0.4f, vm.settingAlpha("keep_alive_timeout"))
  }

  // --- Search Filtering ---

  @Test
  fun blankQueryShowsAllSettings() {
    vm.searchQuery = ""
    assertTrue(vm.settingVisible("host_port"))
    assertTrue(vm.settingVisible("keep_screen_awake"))
  }

  @Test
  fun blankQueryShowsAllCards() {
    vm.searchQuery = ""
    assertTrue(vm.cardVisible("GENERAL"))
    assertTrue(vm.cardVisible("SERVER_CONFIG"))
  }

  // --- Save ---

  @Test
  fun saveSuccessWhenNoChanges() {
    val result = vm.save(ServerStatus.STOPPED)
    assertTrue(result is SettingsViewModel.SaveResult.Success)
  }

  @Test
  fun saveSuccessWithChangesServerStopped() {
    vm.keepScreenOnEntry.update(false)
    val result = vm.save(ServerStatus.STOPPED)
    assertTrue(result is SettingsViewModel.SaveResult.Success)
  }

  @Test
  fun saveNeedsRestartWhenPortChangedServerRunning() {
    vm.portText = "9090"
    every { ServerMetrics.status } returns mockk { every { value } returns ServerStatus.RUNNING }
    val result = vm.save(ServerStatus.RUNNING)
    assertTrue(result is SettingsViewModel.SaveResult.NeedsRestart)
    assertEquals(9090, fakePreferences.getPort())
  }

  @Test
  fun saveNeedsRestartForEverySwitchThatRequiresIt() {
    every { ServerMetrics.status } returns mockk { every { value } returns ServerStatus.RUNNING }
    val switches = allSettingDefs.filterIsInstance<SettingDef.Toggle>().filter { it.requiresRestart }
    assertTrue(switches.isNotEmpty())

    for (def in switches) {
      val entry = vm.getToggleEntry(def.key)!!
      entry.update(!entry.current)
      assertTrue(def.key, vm.save(ServerStatus.RUNNING) is SettingsViewModel.SaveResult.NeedsRestart)
    }
  }

  @Test
  fun saveNeedsRestartWhenBindModeChangesServerRunning() {
    vm.serverBindModeEntry.update(ServerBindMode.LOOPBACK.preferenceValue)
    every { ServerMetrics.status } returns mockk { every { value } returns ServerStatus.RUNNING }

    val result = vm.save(ServerStatus.RUNNING)

    assertTrue(result is SettingsViewModel.SaveResult.NeedsRestart)
    assertEquals(ServerBindMode.LOOPBACK, fakePreferences.getServerBindConfig().mode)
  }

  @Test
  fun saveNeedsRestartWhenCorsOriginsChangedServerRunning() {
    vm.corsAllowedOriginsEntry.update("https://example.com")
    every { ServerMetrics.status } returns mockk { every { value } returns ServerStatus.RUNNING }

    val result = vm.save(ServerStatus.RUNNING)

    assertTrue(result is SettingsViewModel.SaveResult.NeedsRestart)
    assertEquals("https://example.com", fakePreferences.getCorsAllowedOrigins())
  }

  @Test
  fun saveSucceedsWithoutRestartWhenLiveTimeoutsChangedServerRunning() {
    every { ServerMetrics.status } returns mockk { every { value } returns ServerStatus.RUNNING }

    vm.timeoutChatCompletionsEntry.update(180L)
    assertTrue(vm.save(ServerStatus.RUNNING) is SettingsViewModel.SaveResult.Success)
    assertEquals(180L, fakePreferences.getTimeoutChatCompletions())

    vm.timeoutResponsesEntry.update(150L)
    assertTrue(vm.save(ServerStatus.RUNNING) is SettingsViewModel.SaveResult.Success)
    assertEquals(150L, fakePreferences.getTimeoutResponses())

    vm.timeoutBlockingEntry.update(60L)
    assertTrue(vm.save(ServerStatus.RUNNING) is SettingsViewModel.SaveResult.Success)
    assertEquals(60L, fakePreferences.getTimeoutBlocking())

    vm.timeoutWarmupEntry.update(20L)
    assertTrue(vm.save(ServerStatus.RUNNING) is SettingsViewModel.SaveResult.Success)
    assertEquals(20L, fakePreferences.getTimeoutWarmup())

    vm.timeoutKeepAliveRecheckEntry.update(45L)
    assertTrue(vm.save(ServerStatus.RUNNING) is SettingsViewModel.SaveResult.Success)
    assertEquals(45L, fakePreferences.getTimeoutKeepAliveRecheckSeconds())

    vm.timeoutCleanupAwaitEntry.update(30L)
    assertTrue(vm.save(ServerStatus.RUNNING) is SettingsViewModel.SaveResult.Success)
    assertEquals(30L, fakePreferences.getTimeoutCleanupAwait())
  }

  @Test
  fun customBindAddressRejectsHostnames() {
    vm.serverBindModeEntry.update(ServerBindMode.CUSTOM.preferenceValue)
    vm.customBindAddressEntry.update("phone.local")

    val result = vm.save(ServerStatus.STOPPED)

    assertTrue(result is SettingsViewModel.SaveResult.ValidationError)
    assertTrue(vm.hasError("custom_bind_address"))
  }

  @Test
  fun customBindAddressAcceptsNumericIp() {
    vm.serverBindModeEntry.update(ServerBindMode.CUSTOM.preferenceValue)
    vm.customBindAddressEntry.update("192.168.1.50")

    val result = vm.save(ServerStatus.STOPPED)

    assertTrue(result is SettingsViewModel.SaveResult.Success)
    assertEquals("192.168.1.50", fakePreferences.getServerBindConfig().customAddress)
  }

  @Test
  fun clientIpPolicyAppliesLiveWithoutRestart() {
    val policySlot = slot<ClientIpAccessPolicy>()
    vm.clientIpPolicyModeEntry.update(ClientIpPolicyMode.ALLOW_ONLY.preferenceValue)
    vm.clientIpRulesEntry.update("192.168.1.0/24")
    every { ServerMetrics.status } returns mockk { every { value } returns ServerStatus.RUNNING }

    val result = vm.save(ServerStatus.RUNNING)

    assertTrue(result is SettingsViewModel.SaveResult.Success)
    assertEquals(ClientIpPolicyMode.ALLOW_ONLY, fakePreferences.getClientIpPolicyConfig().mode)
    assertEquals("192.168.1.0/24", fakePreferences.getClientIpPolicyConfig().rulesText)
    verify(exactly = 1) { ServerService.updateClientIpAccessPolicy(capture(policySlot)) }
    assertTrue(policySlot.captured.allows("192.168.1.42"))
    assertFalse(policySlot.captured.allows("10.0.0.1"))
  }

  @Test
  fun activeClientIpPolicyRequiresRules() {
    vm.clientIpPolicyModeEntry.update(ClientIpPolicyMode.BLOCK_LISTED.preferenceValue)
    vm.clientIpRulesEntry.update("")

    val result = vm.save(ServerStatus.STOPPED)

    assertTrue(result is SettingsViewModel.SaveResult.ValidationError)
    assertTrue(vm.hasError("client_ip_rules"))
  }

  @Test
  fun settingsLogDoesNotExposeClientIpRules() {
    vm.clientIpPolicyModeEntry.update(ClientIpPolicyMode.BLOCK_LISTED.preferenceValue)
    vm.clientIpRulesEntry.update("203.0.113.25")

    vm.save(ServerStatus.STOPPED)

    verify(exactly = 1) {
      RequestLogStore.addEvent(
        any(),
        any(),
        any(),
        any(),
        match { body ->
          !body.orEmpty().contains("203.0.113.25") &&
            body.orEmpty().contains("Client IP Rules")
        },
      )
    }
  }

  @Test
  fun saveAdvancesBaselines() {
    vm.keepScreenOnEntry.update(false)
    assertTrue(vm.hasUnsavedChanges)
    vm.save(ServerStatus.STOPPED)
    assertFalse(vm.hasUnsavedChanges)
  }

  @Test
  fun saveCallsPersistenceUpdateMaxEntries() {
    vm.save(ServerStatus.STOPPED)
    verify(exactly = 1) { mockPersistence.updateMaxEntries() }
  }

  @Test
  fun thermalProtectionAppliesBothSettingsLiveAndResetsTogether() {
    every { sensors.subscribe(capture(report)) } returns {}
    vm.observeThermalReadings()
    report.captured(ThermalReadings(310))
    val enabled = checkNotNull(vm.getToggleEntry(THERMAL_PROTECTION.key))
    enabled.update(true)
    vm.batteryLimitEntry.update(BATTERY_LIMIT.min)
    assertEquals(SettingsViewModel.SaveResult.Success, vm.save(ServerStatus.RUNNING))
    assertTrue(fakePreferences.isThermalProtectionEnabled())
    assertEquals(BATTERY_LIMIT.min, fakePreferences.getThermalLimit())
    vm.resetToDefaults()
    assertFalse(fakePreferences.isThermalProtectionEnabled())
    assertEquals(BATTERY_LIMIT.default, vm.batteryLimitEntry.current)
  }

  @Test
  fun signalLossPreventsNewActivationButAllowsDisablingAndUnrelatedSaves() {
    every { sensors.subscribe(capture(report)) } returns {}
    vm.observeThermalReadings()
    val enabled = checkNotNull(vm.getToggleEntry(THERMAL_PROTECTION.key))
    assertFalse(vm.isSettingEnabled(THERMAL_PROTECTION.key))
    report.captured(ThermalReadings(310))
    assertTrue(vm.isSettingEnabled(THERMAL_PROTECTION.key))
    enabled.update(true)
    assertTrue(vm.isSettingEnabled(BATTERY_LIMIT.key))
    report.captured(ThermalReadings())
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.ValidationError)
    assertFalse(fakePreferences.isThermalProtectionEnabled())
    report.captured(ThermalReadings(null, android.os.PowerManager.THERMAL_STATUS_NONE))
    assertFalse(vm.isSettingEnabled(BATTERY_LIMIT.key))
    assertEquals(SettingsViewModel.SaveResult.Success, vm.save(ServerStatus.STOPPED))
    report.captured(ThermalReadings())
    vm.verboseDebugEnabledEntry.update(!vm.verboseDebugEnabledEntry.saved)
    assertEquals(SettingsViewModel.SaveResult.Success, vm.save(ServerStatus.STOPPED))
    assertTrue(fakePreferences.isThermalProtectionEnabled())
    assertTrue(vm.isSettingEnabled(THERMAL_PROTECTION.key))
    enabled.update(false)
    assertEquals(SettingsViewModel.SaveResult.Success, vm.save(ServerStatus.STOPPED))
    assertFalse(fakePreferences.isThermalProtectionEnabled())
  }

  @Test
  fun savePersistsToggleValueToSharedPreferences() {
    vm.keepScreenOnEntry.update(false)
    vm.save(ServerStatus.STOPPED)
    assertFalse(fakePreferences.isKeepScreenOn())
  }

  @Test
  fun savePersistsBearerTokenToSharedPreferences() {
    vm.bearerEnabledEntry.update(true)
    vm.bearerTokenEntry.update("my-secret")
    vm.save(ServerStatus.STOPPED)
    assertEquals("my-secret", fakePreferences.getBearerToken())
  }

  // --- trySave Trim Warning ---

  @Test
  fun trySaveWarnsWhenMaxEntriesReducedBelowCurrent() {
    every { RequestLogStore.entries } returns mockk { every { value } returns List(100) { mockk() } }
    vm.logPersistenceEnabledEntry.update(true)
    vm.logMaxEntriesEntry.update(50)
    val result = vm.trySave(ServerStatus.STOPPED)
    assertTrue(result is SettingsViewModel.SaveResult.NeedsTrimConfirmation)
    val trim = result as SettingsViewModel.SaveResult.NeedsTrimConfirmation
    assertEquals(100, trim.currentCount)
    assertEquals(50, trim.newMax)
  }

  @Test
  fun trySaveWarnsWhenSwitchingLogSavingRemovesEntries() {
    fun entryCount(count: Int) {
      every { RequestLogStore.entries } returns mockk { every { value } returns List(count) { mockk() } }
    }
    entryCount(100)
    vm.logMaxEntriesEntry.update(50)
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)
    vm.logPersistenceEnabledEntry.update(true)
    assertEquals(SettingsViewModel.SaveResult.NeedsTrimConfirmation(100, 50), vm.trySave(ServerStatus.STOPPED))

    // While saving is off, the log keeps 100 entries, whatever the saved maximum is.
    vm.logMaxEntriesEntry.update(500)
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)
    entryCount(400)
    vm.logPersistenceEnabledEntry.update(false)
    assertEquals(SettingsViewModel.SaveResult.NeedsTrimConfirmation(400, 100), vm.trySave(ServerStatus.STOPPED))
    vm.logMaxEntriesEntry.update(50)
    assertEquals(SettingsViewModel.SaveResult.NeedsTrimConfirmation(400, 100), vm.trySave(ServerStatus.STOPPED))
  }

  @Test
  fun trySaveSkipsWarningWhenLogPersistenceDisabled() {
    every { RequestLogStore.entries } returns mockk { every { value } returns List(100) { mockk() } }
    vm.logPersistenceEnabledEntry.update(false)
    vm.logMaxEntriesEntry.update(50)
    val result = vm.trySave(ServerStatus.STOPPED)
    assertTrue(result is SettingsViewModel.SaveResult.Success)
  }

  @Test
  fun trySaveSkipsWarningWhenMaxEntriesSetToUnlimited() {
    every { RequestLogStore.entries } returns mockk { every { value } returns List(100) { mockk() } }
    vm.logPersistenceEnabledEntry.update(true)
    vm.logMaxEntriesEntry.update(0)
    val result = vm.trySave(ServerStatus.STOPPED)
    assertTrue(result is SettingsViewModel.SaveResult.Success)
  }

  @Test
  fun trySaveSkipsWarningWhenMaxNotChanged() {
    vm.logPersistenceEnabledEntry.update(true)
    vm.logMaxEntriesEntry.update(50)
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)

    every { RequestLogStore.entries } returns mockk { every { value } returns List(100) { mockk() } }
    val result = vm.trySave(ServerStatus.STOPPED)
    assertTrue(result is SettingsViewModel.SaveResult.Success)
  }

  @Test
  fun emptyMaxEntriesFieldNeverChangesTheStoredLimit() {
    every { RequestLogStore.entries } returns mockk { every { value } returns List(100) { mockk() } }
    val stored = fakePreferences.getLogMaxEntries()
    vm.logPersistenceEnabledEntry.update(true)
    vm.logMaxEntriesEntry.update(EMPTY_NUMBER)
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.ValidationError)
    assertTrue(vm.hasError("log_max_entries"))

    vm.logPersistenceEnabledEntry.update(false)
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)
    assertEquals(stored, fakePreferences.getLogMaxEntries())
  }

  @Test
  fun emptyUpdateIntervalDoesNotBlockSaveWhenNotificationsAreBlocked() {
    val stored = fakePreferences.getUpdateCheckIntervalHours()
    vm.updateCheckEnabledEntry.update(true)
    vm.updateCheckIntervalHoursEntry.update(EMPTY_NUMBER.toLong())
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.ValidationError)

    // The screen now disables the field, so the user cannot correct it.
    every { UpdateCheckWorker.canPostUpdateNotification(any()) } returns false
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)
    assertEquals(stored, fakePreferences.getUpdateCheckIntervalHours())
  }

  @Test
  fun numbersOfSettingsThatAreOffKeepTheirStoredValueWhenTheyAreNotValid() {
    vm.keepAliveEnabledEntry.update(true)
    vm.keepAliveMinutesEntry.update(7L)
    vm.updateCheckIntervalHoursEntry.update(48L)
    vm.logPersistenceEnabledEntry.update(true)
    vm.logAutoDeleteMinutesEntry.update(60L)
    vm.logMaxEntriesEntry.update(200)
    assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)

    for (invalid in listOf(EMPTY_NUMBER.toLong(), 10_000_000L)) {
      vm.keepAliveMinutesEntry.update(invalid)
      vm.updateCheckIntervalHoursEntry.update(invalid)
      vm.logAutoDeleteMinutesEntry.update(invalid)
      vm.logMaxEntriesEntry.update(invalid.toInt())
      vm.keepAliveEnabledEntry.update(false)
      vm.updateCheckEnabledEntry.update(false)
      vm.logPersistenceEnabledEntry.update(false)

      assertTrue(vm.trySave(ServerStatus.STOPPED) is SettingsViewModel.SaveResult.Success)

      assertEquals(7, fakePreferences.getKeepAliveMinutes())
      assertEquals(48, fakePreferences.getUpdateCheckIntervalHours())
      assertEquals(60L, fakePreferences.getLogAutoDeleteMinutes())
      assertEquals(200, fakePreferences.getLogMaxEntries())
      assertEquals(7L, vm.keepAliveMinutesEntry.current)
    }
  }

  // --- Reset ---

  @Test
  fun resetToDefaultsCallsPrefsReset() {
    vm.portText = "9999"
    vm.save(ServerStatus.STOPPED)
    assertEquals(9999, fakePreferences.getPort())
    vm.resetToDefaults()
    assertEquals(DEFAULT_PORT, fakePreferences.getPort())
  }

  @Test
  fun resetToDefaultsClearsValidationErrors() {
    vm.validationErrors["host_port"] = "bad"
    vm.resetToDefaults()
    assertTrue(vm.validationErrors.isEmpty())
  }

  @Test
  fun resetToDefaultsSyncsPersistence() {
    vm.resetToDefaults()
    verify(exactly = 1) { mockPersistence.updateMaxEntries() }
    verify(exactly = 1) { mockPersistence.schedulePruning() }
    verify(exactly = 1) { mockPersistence.clearPersistedLogs() }
  }

  @Test
  fun resetToDefaultsResetsPortText() {
    vm.portText = "9090"
    vm.resetToDefaults()
    assertEquals(vm.portEntry.saved.toString(), vm.portText)
  }

  @Test
  fun resetToDefaultsResetsDefaultModelToNullAndCrossChannelToChannelDefault() {
    val expectedCrossChannel = BuildConfig.UPDATE_CHANNEL != "stable"
    vm.defaultModelEntry.update("gemma-3-4b")
    vm.crossChannelNotifyEntry.update(!expectedCrossChannel)
    vm.save(ServerStatus.STOPPED)

    vm.resetToDefaults()

    assertNull(vm.defaultModelEntry.saved)
    assertNull(vm.defaultModelEntry.current)
    assertFalse(vm.isSettingEnabled("start_on_boot"))
    assertEquals(expectedCrossChannel, vm.crossChannelNotifyEntry.saved)
    assertEquals(expectedCrossChannel, vm.crossChannelNotifyEntry.current)
    assertEquals(expectedCrossChannel, fakePreferences.isCrossChannelNotifyEnabled())
  }

  // --- Default Consistency ---

  @Test
  fun haSTTTranscriptionPromptDefaultIsTrue() {
    assertTrue(STT_TRANSCRIPTION_PROMPT.default)
  }
}
