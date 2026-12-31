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

package com.ollitert.llm.server.service

import com.ollitert.llm.server.service.thermal.AndroidThermalSensors
import com.ollitert.llm.server.service.thermal.ServerThermalProtection
import com.ollitert.llm.server.service.thermal.ThermalGuard

import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.allowlist.ModelFactory
import com.ollitert.llm.server.data.prefs.formatHostForUrl
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*
import com.ollitert.llm.server.data.prefs.isClearLogsOnStop

import com.ollitert.llm.server.data.prefs.isNotifShowRequestCount

import com.ollitert.llm.server.data.prefs.isVerboseDebugEnabled
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import com.ollitert.llm.server.diagnostics.Log
import android.widget.Toast
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.OlliteRTApplication
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.ErrorCategory
import com.ollitert.llm.server.data.prefs.ClientIpAccessPolicy
import com.ollitert.llm.server.data.prefs.DATASTORE_READ_TIMEOUT_MS
import com.ollitert.llm.server.data.model.CancelSource
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.allowlist.canRunAs
import com.ollitert.llm.server.data.allowlist.readModelFileContent
import com.ollitert.llm.server.data.allowlist.type
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.ui.common.labelResId
import com.ollitert.llm.server.data.model.nonChatSettings
import com.ollitert.llm.server.runtime.activeSettings
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.allowlist.MODEL_ALLOWLIST_FILENAME
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.allowlist.ModelCatalogMerger
import com.ollitert.llm.server.data.allowlist.isSupportedOnDevice
import com.ollitert.llm.server.data.repository.ImportedModelRecoveryException
import com.ollitert.llm.server.data.repository.DiscoveredModelsRepository
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.model.isSpeculativeDecodingEnabled
import com.ollitert.llm.server.data.model.isThinkingEnabled
import com.ollitert.llm.server.data.model.llmSupportAudio
import com.ollitert.llm.server.data.model.llmSupportImage
import com.ollitert.llm.server.data.model.llmSupportThinking
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository
import com.ollitert.llm.server.data.repository.PreferencesRepository
import com.ollitert.llm.server.data.repository.ServerStateRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground service exposing an OpenAI-compatible HTTP API for local LLM inference.
 * See [RouteResolver] for the full endpoint table.
 */
@AndroidEntryPoint
class ServerService : Service() {
  @Volatile private var preserveStartupError = false

  @Inject lateinit var protoDataStoreRepository: ProtoDataStoreRepository
  @Inject internal lateinit var discoveredModelsRepository: DiscoveredModelsRepository
  @Inject lateinit var preferencesRepository: PreferencesRepository
  @Inject lateinit var serverStateRepository: ServerStateRepository
  @Inject lateinit var thermalGuard: ThermalGuard
  @Inject lateinit var thermalSensors: AndroidThermalSensors
  private val thermalProtection by lazy { ServerThermalProtection(applicationContext, thermalGuard, thermalSensors) }

  @Volatile internal var server: KtorServer? = null
  private var inferenceRunner: InferenceRunner? = null
  private var inferenceExecutor: java.util.concurrent.ExecutorService? = null
  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
  private val requestCounter = AtomicLong(0)
  /** Incremented each time a new model load is initiated; stale warmup threads check this to bail out. */
  private val loadGeneration = AtomicLong(0)
  /** Shared lock for serializing inference and config writes — passed to InferenceRunner and Server.
   *  Must always be acquired AFTER keepAliveLock (in ModelLifecycle), never before it. */
  internal val inferenceLock = Any()
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var loadJob: Job? = null

  // Notification manager — encapsulates notification creation, updates, and intent building.
  private val notificationManager by lazy { ServerNotificationManager(this, thermalGuard) }

  // Model lifecycle: keep-alive, model selection, image decoding — see ModelLifecycle.kt
  internal lateinit var modelLifecycle: ModelLifecycle
    private set

  // Convenience accessors for model state (delegates to modelLifecycle)
  private inline var defaultModel: Model?
    get() = modelLifecycle.defaultModel
    set(value) { modelLifecycle.defaultModel = value }
  private inline val modelCache get() = modelLifecycle.modelCache
  private inline var keepAliveUnloadedModelName: String?
    get() = modelLifecycle.keepAliveUnloadedModelName
    set(value) { modelLifecycle.setKeepAliveUnloadedModel(value, null) }

  // Wake lock and WiFi lock helper for continuous 24/7 background serving.
  private lateinit var wakeLockHelper: ServerWakeLockHelper


  // Model loader helper — encapsulates background model loading, warmup, and failure recovery.
  private lateinit var modelLoader: ServerModelLoader

  internal val secondaryModels by lazy {
    SecondaryModelSlots(this, LiteRtSecondaryModelRuntime(this, modelLifecycle, preferencesRepository::isLowRamAllowed))
  }

  private var addressMonitor: ServerAddressMonitor? = null
  /** More than 0 while a start after boot waits for its bind address. Main thread only. */
  private var bootAddressChecks = 0
  private val addressLock = Any()

  private var listenerCheckJob: Job? = null

  /** Not [addressLock], because the main thread waits for that one and a new start takes time. */
  private val listenerLock = Any()
  private var runningNetworkConfig: ServerNetworkConfig? = null
  @Volatile private var isBindAddressMissing = false

  override fun onCreate() {
    super.onCreate()
    activeInstance = this
    try {
      val dataStoreRepo = if (::protoDataStoreRepository.isInitialized) protoDataStoreRepository else null
      val modelCatalogMerger = ModelCatalogMerger(
        externalFilesDir = getExternalFilesDir(null),
        appVersionName = BuildConfig.VERSION_NAME,
        discoveredModelsRepository = discoveredModelsRepository,
        isSupported = { it.isSupportedOnDevice() },
        assetReader = {
          try { assets.open(MODEL_ALLOWLIST_FILENAME).use { it.reader().readText() } } catch (e: Exception) { Log.w(TAG, "Failed to read bundled $MODEL_ALLOWLIST_FILENAME", e); null }
        },
        enabledCacheFilenames = {
          try {
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { withTimeout(DATASTORE_READ_TIMEOUT_MS) { dataStoreRepo?.readRepositories() } }
              ?.filter { it.enabled }
              ?.map { it.cacheFilename }
              ?.toSet()
          } catch (e: Exception) { Log.w(TAG, "Failed to read enabled repository filenames from DataStore", e); null }
        },
        onError = { source, ex -> Log.w(TAG, "Allowlist parse error ($source)", ex) },
      )
      modelLifecycle = ModelLifecycle(
        context = this,
        modelCatalogMerger = modelCatalogMerger,
        readImportedModels = {
          runBlocking(Dispatchers.IO) { readRecoveredImports() }
        },
      )
      modelLoader = ServerModelLoader(
        context = this,
        modelLifecycle = modelLifecycle,
        notificationManager = notificationManager,
        getInferenceRunner = { inferenceRunner },
        loadGeneration = loadGeneration,
        pendingReloadAfterLoad = pendingReloadAfterLoad,
        onModelPublished = { model ->
          // The user can change settings during the load, which reads them at its start.
          ModelFactory.restoreInferenceConfig(this, model)
          defaultModel = model
          modelCache[model.name] = model
        },
        onRunningShown = { model ->
          // The network can change during the load.
          onNetworkChanged()
          secondaryModels.onMainModelLoaded(model.type)
        },
        onOomRecover = {
          // Both lifecycle references must be cleared under keepAliveLock —
          // an unlocked cache clear raced idle/emergency unload paths.
          synchronized(modelLifecycle.keepAliveLock) {
            defaultModel = null
            modelCache.clear()
          }
        },
        emitDebugStackTrace = { t, src, name -> emitDebugStackTrace(t, src, name) },
      )
      wakeLockHelper = ServerWakeLockHelper(this)
      val appContext = applicationContext
      ServerCleanupCoordinator.configureAwaitTimeoutMs {
        ServerPrefs.getTimeoutCleanupAwait(appContext) * 1_000L
      }
      NotificationHelper.createChannel(this)
      notificationManager.checkCorruptedDataStores()
      thermalProtection.configure()
      // Capture the initial reading before the model load can publish its notification.
      serviceScope.launch(start = CoroutineStart.UNDISPATCHED) { notificationManager.observeThermalChanges() }
      serviceScope.launch { notificationManager.observeSecondaryModels() }
    } catch (e: Exception) {
      Log.e(TAG, "Service initialization failed — stopping immediately", e)
      stopSelf()
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    // Guard: if onCreate() failed partway through, the service is in a zombie state.
    // Stop immediately to prevent UninitializedPropertyAccessException crashes.
    if (!::modelLifecycle.isInitialized) {
      Log.e(TAG, "Service not initialized — stopping")
      stopSelf()
      return START_NOT_STICKY
    }

    // Handle stop action from notification
    if (intent?.action == ACTION_STOP) {
      Log.note(TAG, "Stop requested from the notification or the API")
      stopSelf()
      return START_NOT_STICKY
    }

    // Handle keep-alive timer reset — lightweight action, no foreground notification needed.
    // Sent by SettingsScreen when the user changes keep_alive settings while the server is running.
    if (intent?.action == ACTION_RESET_KEEP_ALIVE) {
      resetKeepAliveTimer()
      return START_STICKY
    }

    if (intent?.action == ACTION_RESET_FLOATING_MONITOR_POSITION) {
      (application as? OlliteRTApplication)?.resetFloatingMonitorPosition()
      Toast.makeText(this, R.string.toast_floating_monitor_position_reset, Toast.LENGTH_SHORT).show()
      notificationManager.refreshRunning()
      return START_STICKY
    }

    if (intent?.action == ACTION_REFRESH_RUNNING_NOTIFICATION) {
      notificationManager.refreshRunning()
      return START_STICKY
    }

    // System auto-restart after crash: intent is null or has no model name and no action.
    // Don't call startForeground() — on Android 12+ it throws
    // ForegroundServiceStartNotAllowedException when the app is in the background.
    // Just stop immediately to avoid a crash loop.
    if (intent == null || (intent.action == null && intent.getStringExtra(EXTRA_MODEL_NAME) == null)) {
      Log.note(TAG, "Android restarted the service without a model. The server stays off, to avoid a crash loop")
      stopSelf()
      return START_NOT_STICKY
    }

    notificationManager.startForegroundPlaceholder(this)
    acquireWakeLocks()

    // Boot and app launch both auto-start the server. The second one must not restart
    // a server that already loads or runs.
    val status = ServerMetrics.status.value
    if (
      (server != null || bootAddressChecks > 0) && isAutoStartSource(intent.getStringExtra(EXTRA_START_SOURCE)) &&
      (status == ServerStatus.LOADING || status == ServerStatus.RUNNING)
    ) {
      Log.i(TAG, "Auto-start ignored: the server is already active")
      // The placeholder has replaced the notification of the active server.
      val loadingModelName = ServerMetrics.activeModelName.value
      if (status == ServerStatus.LOADING && bootAddressChecks == 0 && loadingModelName != null) {
        notificationManager.showLoading(loadingModelName)
      }
      notificationManager.refreshRunning()
      return START_STICKY
    }

    // Claim request-scoped config before launching asynchronous model resolution.
    // A later reload cannot overwrite or consume this intent's values.
    val reloadConfigOverrides =
      reloadConfigOverrideRegistry.take(intent.getStringExtra(EXTRA_CONFIG_OVERRIDE_REQUEST_ID))

    // Handle reload action: clean up current model first, then proceed with normal start.
    // Unlike a full stop, reload emits "Model restart requested" + "Unloading model" instead
    // of "Server stopped", because the server will immediately start again.
    // A start needs the same cleanup when a failed model load left the HTTP server
    // running, because that server still holds the port.
    if (intent.action == ACTION_RELOAD || server != null) {
      handleReloadCleanup()
    }

    val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
    val requestedModelName = intent.getStringExtra(EXTRA_MODEL_NAME)

    // If no explicit model was requested, this is likely a system restart after a crash.
    // Don't auto-load the last model to avoid crash loops (e.g. from OOM).
    // Auto-start on boot is handled separately by BootReceiver which passes EXTRA_MODEL_NAME.
    if (requestedModelName == null) {
      Log.i(TAG, "No model specified in intent — not auto-loading to avoid potential crash loop")
      stopSelf()
      return START_NOT_STICKY
    }

    val secondaryModelName = intent.getStringExtra(EXTRA_SECONDARY_MODEL_NAME)
    val secondaryModelType = intent.getStringExtra(EXTRA_SECONDARY_MODEL_TYPE)
    if (secondaryModelName != null) {
      val type = ModelType.entries.firstOrNull { it.name == secondaryModelType && it != ModelType.CHAT }
      if (type == null) Log.w(TAG, "Ignoring a secondary model with a missing or invalid type")
      else secondaryModels[type].loadAfterMainModel(secondaryModelName)
    }
    secondaryModels.retryAfterMainModel(requestedModelName)

    bootAddressChecks = 0
    return beginStart(port, requestedModelName, intent.getStringExtra(EXTRA_START_SOURCE), reloadConfigOverrides)
  }

  /** Runs on the main thread, with the foreground notification already shown. */
  private fun beginStart(
    port: Int,
    requestedModelName: String,
    startSource: String?,
    reloadConfigOverrides: ReloadConfigOverrides?,
  ): Int {
    // Publish each attempt before binding, including failures before model resolution.
    preserveStartupError = false
    if (bootAddressChecks == 0) ServerMetrics.onServerStarting(port, requestedModelName)

    // ── Ktor server setup & network resolution ─────────────────────────────
    val (networkConfig, configError) = ServerNetworkMonitor.resolveConfig(this)
    if (networkConfig == null || configError != null) {
      reportNetworkConfigFailure(configError ?: getString(R.string.error_invalid_client_ip_policy), requestedModelName)
      return START_NOT_STICKY
    }

    if (
      startSource == SOURCE_BOOT && bootAddressChecks < MAX_BOOT_ADDRESS_CHECKS &&
      !ServerNetworkMonitor.isAddressAvailable(networkConfig.bindHost)
    ) {
      checkAddressAgainLater(networkConfig.bindHost, port, requestedModelName, reloadConfigOverrides)
      return START_STICKY
    }
    bootAddressChecks = 0

    val notifState = notificationManager.beginLoad(networkConfig.advertisedHost, networkConfig.isLoopbackOnly, port)

    notificationManager.showLoading(requestedModelName)

    synchronized(addressLock) { runningNetworkConfig = networkConfig }
    isBindAddressMissing = false
    checkCustomListener(networkConfig.bindHost)
    if (addressMonitor == null) addressMonitor = ServerAddressMonitor(this, ::onNetworkChanged).also { it.start() }

    if (!startHttpServer(port, networkConfig.bindHost, networkConfig.accessPolicy, requestedModelName)) return START_NOT_STICKY

    // ── Model resolution + initialization (off main thread) ─────────────────
    val thisGeneration = loadGeneration.incrementAndGet()
    loadJob?.cancel()
    loadJob = serviceScope.launch {
      try {
        val selection = selectStartupModel(
          requestedName = requestedModelName,
          autoStart = isAutoStartSource(startSource),
          defaultName = preferencesRepository::getDefaultModelName,
          readRecoveredImports = ::readRecoveredImports,
          pickByName = modelLifecycle::pickModelByName,
          pickFallback = modelLifecycle::pickFallbackModel,
          modelExists = { File(it.getPath(this@ServerService)).exists() },
        )
        currentCoroutineContext().ensureActive()
        if (loadGeneration.get() != thisGeneration) return@launch
        val resolvedModelName = selection.requestedName
        val model = selection.model
        selection.recoveryFailure?.let { failure ->
          val message = getString(R.string.imported_model_recovery_error)
          Log.w(TAG, message, failure)
          RequestLogStore.addEvent(message, level = LogLevel.WARNING, category = EventCategory.MODEL)
        }
        if (selection.fallback && model != null) {
          val message = "Default model '$resolvedModelName' is unavailable — falling back to '${model.name}'"
          Log.w(TAG, message)
          RequestLogStore.addEvent(message, level = LogLevel.WARNING, modelName = model.name, category = EventCategory.MODEL)
        }

        if (model == null) {
          val sourcePrefix = when (startSource) {
            SOURCE_BOOT -> getString(R.string.error_autostart_boot_prefix)
            SOURCE_LAUNCH -> getString(R.string.error_autostart_launch_prefix)
            else -> ""
          }
          val msg = sourcePrefix + getString(R.string.error_model_not_found, resolvedModelName)
          Log.e(TAG, "Model '$resolvedModelName' not found — cannot start server (source=$startSource)")
          ServerMetrics.onServerError(msg)
          ServerMetrics.incrementErrorCount(ErrorCategory.MODEL_LOAD)
          RequestLogStore.addEvent(msg, level = LogLevel.ERROR, modelName = resolvedModelName, category = EventCategory.MODEL)
          stopAfterFailure()
          return@launch
        }
        // An older app version imported all files as chat models, and without a check of the file, the
        // user can choose a wrong type.
        val fileContent = readModelFileContent(File(model.getPath(this@ServerService)))
        if (fileContent != null && !fileContent.canRunAs(model.type)) {
          val msg = getString(R.string.error_model_saved_with_wrong_type, getString(fileContent.type.labelResId), getString(model.type.labelResId))
          Log.e(TAG, "$msg (source=$startSource)")
          ServerMetrics.onServerError(msg)
          ServerMetrics.incrementErrorCount(ErrorCategory.MODEL_LOAD)
          RequestLogStore.addEvent(msg, level = LogLevel.ERROR, modelName = model.name, category = EventCategory.MODEL)
          stopAfterFailure()
          return@launch
        }
        val modelPath = model.getPath(context = this@ServerService)
        val selectedModelName = model.name
        val modelReady = reserveModelForServer(selectedModelName, File(modelPath), port)
        if (!modelReady) {
          val sourcePrefix = when (startSource) {
            SOURCE_BOOT -> getString(R.string.error_autostart_boot_prefix)
            SOURCE_LAUNCH -> getString(R.string.error_autostart_launch_prefix)
            else -> ""
          }
          val msg = sourcePrefix + getString(R.string.error_model_file_missing)
          Log.e(TAG, "Model files not found at $modelPath for ${model.name} — cannot start server (source=$startSource)")
          ServerMetrics.onServerError(msg)
          ServerMetrics.incrementErrorCount(ErrorCategory.MODEL_LOAD)
          RequestLogStore.addEvent(msg, level = LogLevel.ERROR, modelName = model.name, category = EventCategory.MODEL)
          stopAfterFailure()
          return@launch
        }

        // Apply only after every fallback decision so settings cannot leak from the
        // requested model into a different model selected during recovery.
        reloadConfigOverrides?.let { overrides ->
          if (applyReloadConfigOverrides(model, overrides)) {
            Log.i(TAG, "Applied ${overrides.values.size} config override(s) from reload caller")
          } else {
            Log.w(
              TAG,
              "Discarded ${overrides.values.size} config override(s) for " +
                "'${overrides.modelName}' — this load resolved to '${model.name}'",
            )
          }
        }

        // A recovered rename above can change the saved names.
        val autoStart = if (isAutoStartSource(startSource)) {
          (ModelType.entries - ModelType.CHAT - model.type).mapNotNull { type ->
            preferencesRepository.getSecondaryModelName(type)?.let { type to it }
          }
        } else emptyList()

        // Serialize with Stop and Reload. Their cleanup waits for this job, so it must never
        // become the cleanup this job waits for.
        val previousCleanup = withContext(Dispatchers.Main.immediate) {
          if (loadGeneration.get() != thisGeneration) throw CancellationException("Start superseded")
          ServerMetrics.setActiveModelSize(model.totalBytes)
          ServerMetrics.setMainModel(model.type, model.nonChatSettings)
          for ((type, name) in autoStart) secondaryModels[type].loadAfterMainModel(name, isAutoStart = true)
          secondaryModels.prepareForMainModel(model.type)
        }
        RequestLogStore.addEvent("Loading model: ${model.name}", modelName = model.name, category = EventCategory.MODEL)
        loadModelOnThread(model, thisGeneration, notifState, previousCleanup)
      } catch (e: ImportedModelRecoveryException) {
        currentCoroutineContext().ensureActive()
        if (loadGeneration.get() != thisGeneration) return@launch
        val message = getString(R.string.imported_model_recovery_error)
        Log.e(TAG, "Failed to recover imported models during model selection", e)
        ServerMetrics.onServerError(message)
        RequestLogStore.addEvent(message, level = LogLevel.ERROR, category = EventCategory.MODEL)
        stopAfterFailure()
      }
    }

    return START_STICKY
  }

  /**
   * After a restart of the phone, Wi-Fi often connects later than this service starts. A
   * custom bind address does not exist until then, and nobody is there to start the server again.
   */
  private fun checkAddressAgainLater(
    bindHost: String,
    port: Int,
    requestedModelName: String,
    reloadConfigOverrides: ReloadConfigOverrides?,
  ) {
    if (bootAddressChecks == 0) {
      RequestLogStore.addEvent(
        "Waiting for the network: the bind address $bindHost is not available yet",
        level = LogLevel.WARNING,
        modelName = requestedModelName,
        category = EventCategory.SERVER,
      )
    }
    bootAddressChecks++
    loadJob?.cancel()
    loadJob = serviceScope.launch {
      delay(BOOT_ADDRESS_CHECK_INTERVAL_MS)
      withContext(Dispatchers.Main) {
        beginStart(port, requestedModelName, SOURCE_BOOT, reloadConfigOverrides)
      }
    }
  }

  /** Acquires CPU + WiFi wake locks for 24/7 server operation. */
  private fun acquireWakeLocks() {
    if (::wakeLockHelper.isInitialized) {
      wakeLockHelper.acquire()
    }
  }

  /** Runs on a network callback thread, and after each model load. */
  private fun onNetworkChanged() {
    restoreListener()
    updateShownAddress()
  }

  /**
   * Android closes a listener on one address when this address goes away, for example when
   * Wi-Fi drops. The listener does not come back with the address.
   */
  private fun restoreListener() {
    val port = ServerMetrics.port.value
    val current = server ?: return
    try {
      synchronized(listenerLock) {
        if (ServerMetrics.status.value != ServerStatus.RUNNING) return
        val bindHost = synchronized(addressLock) { runningNetworkConfig }?.bindHost ?: return
        val wasMissing = isBindAddressMissing
        isBindAddressMissing = !ServerNetworkMonitor.isAddressAvailable(bindHost)
        if (isBindAddressMissing) {
          if (!wasMissing) {
            addListenerEvent("The bind address $bindHost is gone. Clients cannot connect until it is back", LogLevel.WARNING)
          }
          return
        }
        if (current.reopenIfClosed()) addListenerEvent("Server listens on ${formatHostForUrl(bindHost)}:$port again", LogLevel.INFO)
      }
    } catch (e: Exception) {
      Log.w(TAG, "Could not open the port again", e)
      addListenerEvent("Could not open port $port again: ${e.message}", LogLevel.ERROR)
    }
  }

  /** Android does not report changes of a VPN or of the phone's own hotspot to [addressMonitor]. */
  private fun checkCustomListener(bindHost: String) {
    listenerCheckJob?.cancel()
    listenerCheckJob = null
    if (!ServerNetworkMonitor.canAddressDisappear(bindHost)) return
    listenerCheckJob = serviceScope.launch {
      while (true) {
        delay(LISTENER_CHECK_INTERVAL_MS)
        restoreListener()
      }
    }
  }

  private fun addListenerEvent(message: String, level: LogLevel) =
    RequestLogStore.addEvent(message, level = level, modelName = defaultModel?.name, category = EventCategory.SERVER)

  private fun updateShownAddress() {
    try {
      synchronized(addressLock) {
        if (ServerMetrics.status.value != ServerStatus.RUNNING) return
        // Not the saved setting: a new bind address applies only after a restart of the server.
        val config = runningNetworkConfig?.withCurrentAddress(this) ?: return
        val port = ServerMetrics.port.value
        if (!notificationManager.updateAddress(config.advertisedHost, config.isLoopbackOnly, port)) return
        ServerMetrics.onAddressChanged(config.advertisedHost, config.isLoopbackOnly)
        RequestLogStore.addEvent(
          "Server address changed: ${formatHostForUrl(config.advertisedHost)}:$port",
          modelName = defaultModel?.name,
          category = EventCategory.SERVER,
        )
      }
    } catch (e: RuntimeException) {
      Log.w(TAG, "Could not update the shown address", e)
    }
  }

  private fun stopAfterFailure() {
    Log.note(TAG, "Stopping the server after a failure")
    preserveStartupError = true
    stopSelf()
  }

  private fun reportNetworkConfigFailure(message: String, requestedModelName: String) {
    Log.e(TAG, message)
    ServerMetrics.onServerError(message)
    ServerMetrics.incrementErrorCount(ErrorCategory.NETWORK)
    RequestLogStore.addEvent(
      message,
      level = LogLevel.ERROR,
      modelName = requestedModelName,
      category = EventCategory.SERVER,
    )
    stopAfterFailure()
  }

  /**
   * Creates the Ktor HTTP server and inference pipeline. Returns false if the server
   * failed to bind (caller should return START_NOT_STICKY).
   */
  private fun startHttpServer(
    port: Int,
    bindHost: String,
    clientIpAccessPolicy: ClientIpAccessPolicy,
    requestedModelName: String,
  ): Boolean {
    val probeError = ServerNetworkMonitor.probePortBind(this, bindHost, port)
    if (probeError != null) {
      ServerMetrics.onServerError(probeError)
      ServerMetrics.incrementErrorCount(ErrorCategory.NETWORK)
      RequestLogStore.addEvent(probeError, level = LogLevel.ERROR, modelName = requestedModelName, category = EventCategory.SERVER)
      stopAfterFailure()
      return false
    }

    ServerReloadCoordinator.stopKtorServerBounded(server)
    inferenceExecutor?.shutdownNow()

    val pipeline = ServerServicePipelineFactory.createPipeline(
      thermalGuard = thermalGuard,
      context = this,
      port = port,
      bindHost = bindHost,
      clientIpAccessPolicy = clientIpAccessPolicy,
      modelLifecycle = modelLifecycle,
      json = json,
      inferenceLock = inferenceLock,
      nextRequestId = { nextRequestId() },
      logEvent = { msg -> logEvent(msg) },
      emitDebugStackTrace = { t, src, name -> emitDebugStackTrace(t, src, name) },
      buildSystemInstruction = { name -> buildSystemInstruction(name) },
      acquireModel = { type, name -> acquireModel(modelLifecycle, secondaryModels, type, name) },
      currentSpeaker = {
        modelLifecycle.currentModel?.takeIf { it.type == ModelType.TEXT_TO_SPEECH }
          ?: secondaryModels[ModelType.TEXT_TO_SPEECH].currentModel
      },
    )
    inferenceExecutor = pipeline.executor
    inferenceRunner = pipeline.runner
    modelLifecycle.hasNativeWork = pipeline.runner::hasActiveWork
    modelLifecycle.isRuntimeBlocked = pipeline.runner::isQuarantined
    server = pipeline.server

    return try {
      Log.i(
        TAG,
        "Starting HTTP server on $bindHost:$port with client IP policy " +
          "${clientIpAccessPolicy.mode.preferenceValue} (${clientIpAccessPolicy.ruleCount} rules)",
      )
      server?.start()
      true
    } catch (e: Exception) {
      val reason = ServerNetworkMonitor.bindFailureReason(this, e, bindHost, port)
      val msg = getString(R.string.error_server_failed_to_start, reason)
      Log.e(TAG, msg, e)
      ServerMetrics.onServerError(msg)
      ServerMetrics.incrementErrorCount(ErrorCategory.NETWORK)
      RequestLogStore.addEvent(msg, level = LogLevel.ERROR, modelName = requestedModelName, category = EventCategory.SERVER)
      stopAfterFailure()
      false
    }
  }

  /**
   * Cleans up the current model and server state before a reload.
   * Called from [onStartCommand] when [ACTION_RELOAD] is received.
   */
  private fun handleReloadCleanup() {
    // A request that still runs must not replace "loading" with the old running notification.
    notificationManager.clear()
    ServerReloadCoordinator.executeReloadCleanup(
      modelLifecycle = modelLifecycle,
      loadGeneration = loadGeneration,
      server = server,
      loadJob = loadJob,
      inferenceExecutor = inferenceExecutor,
    )
    server = null
    loadJob = null
    inferenceExecutor = null
  }

  /**
   * Loads a model on a background thread: storage check, cleanup latch wait,
   * warmup/initialize, metrics, notification update.
   *
   * Delegated to [ServerModelLoader].
   */
  private fun loadModelOnThread(
    model: Model,
    thisGeneration: Long,
    notifState: LoadNotificationState,
    previousCleanup: CountDownLatch?,
  ) {
    modelLoader.loadModelOnThread(model, thisGeneration, notifState, previousCleanup)
  }

  @Suppress("DEPRECATION") // onTrimMemory deprecated in API 34, but onTrimMemory is still called by the framework
  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    // Android 14 and newer do not send this level any more.
    // TRIM_MEMORY_RUNNING_CRITICAL = 15: the system is critically low on memory and the process
    // is running. This fires just before the OOM killer would kill the process. Log it so users
    // can see "System memory pressure" in the Logs tab before a crash, rather than the app dying
    // silently. The GC hint doesn't free the model's native memory (which is the bulk of our
    // footprint) but helps release JVM wrapper objects sooner.
    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
      RequestLogStore.addEvent(
        "System memory pressure (critical)",
        modelName = defaultModel?.name,
        category = EventCategory.SERVER,
        level = LogLevel.WARNING,
      )
      System.gc()
      // Shed 50% of in-memory log entries to free JVM heap before OOM killer strikes.
      RequestLogStore.trimToPercentage(50)
    }
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    Log.note(TAG, "The user removed the app from the recent apps, stopping the server")
    stopSelf()
  }

  override fun onDestroy() {
    Log.noteWithState(TAG, "Service ends with status ${ServerMetrics.status.value}")
    activeInstance = null
    // First, so that the load thread and running requests cannot start the server again or
    // show its notification after the stop.
    pendingReloadAfterLoad.set(null)
    notificationManager.clear()
    thermalProtection.stop()
    addressMonitor?.stop()
    // The lock waits for an update that already runs, so no notification appears after the stop.
    synchronized(addressLock) { runningNetworkConfig = null }
    cancelKeepAliveTimer()
    keepAliveUnloadedModelName = null
    // Invalidate any in-flight warmup thread so it won't transition to RUNNING after we stop
    loadGeneration.incrementAndGet()
    val previousLoadJob = loadJob
    previousLoadJob?.cancel()
    loadJob = null
    // Signal request-scoped controls first so native done callbacks cannot win success.
    RequestLogStore.cancelAllPending(CancelSource.SERVER)
    ServerReloadCoordinator.stopKtorServerBounded(server)
    // Cancel any in-flight inference so the native JNI call returns quickly.
    // Without this, shutdownNow() only calls Thread.interrupt() which has no
    // effect on blocking native code — the wait for native work can expire with the thread
    // still inside LiteRT SDK.
    defaultModel?.let { ServerLlmModelHelper.stopResponse(it) }
    val executor = inferenceExecutor
    executor?.shutdownNow()
    inferenceExecutor = null
    val modelName = defaultModel?.name

    // Collect models needing native cleanup and enqueue the chained teardown
    // off the main thread — shared with the reload path so both stay in sync.
    ServerCleanupCoordinator.collectAndEnqueueModelCleanup(
      modelLifecycle = modelLifecycle,
      loadJob = previousLoadJob,
      inferenceExecutor = executor,
      source = "ModelCleanup",
    )

    secondaryModels.close()
    ServerMetrics.onServerStopped(preserveError = preserveStartupError)
    if (modelName != null) {
      RequestLogStore.addEvent("Server stopped", modelName = modelName, category = EventCategory.SERVER)
    }
    if (ServerPrefs.isClearLogsOnStop(this)) {
      RequestLogStore.clear()
    }
    // Release wake lock if still held (e.g. service killed mid-inference)
    if (::wakeLockHelper.isInitialized) {
      wakeLockHelper.release()
    }
    modelLifecycle.destroy()
    serviceScope.cancel()
    NotificationHelper.cancel(this)
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private suspend fun readRecoveredImports(): List<ImportedModel> = try {
    withTimeout(DATASTORE_READ_TIMEOUT_MS) { protoDataStoreRepository.readImportedModels() }
  } catch (e: TimeoutCancellationException) {
    currentCoroutineContext().ensureActive()
    throw ImportedModelRecoveryException(e)
  } catch (e: CancellationException) {
    throw e
  } catch (e: ImportedModelRecoveryException) {
    throw e
  } catch (e: Exception) {
    throw ImportedModelRecoveryException(e)
  }

  /** Boot and launch auto-start resolve the model from prefs, which can go stale. */
  private fun isAutoStartSource(source: String?) = source == SOURCE_BOOT || source == SOURCE_LAUNCH

  private fun cancelKeepAliveTimer() = modelLifecycle.cancelKeepAliveTimer()
  private fun resetKeepAliveTimer() {
    modelLifecycle.resetKeepAliveTimer()
    secondaryModels.resetKeepAliveTimers()
  }
  private fun buildSystemInstruction(modelPrefsKey: String) = modelLifecycle.buildSystemInstruction(modelPrefsKey)

  private fun nextRequestId(): String {
    ServerMetrics.incrementRequestCount()
    if (ServerPrefs.isNotifShowRequestCount(this)) {
      notificationManager.refreshRunning()
    }
    return "r${requestCounter.incrementAndGet()}"
  }

  private fun logEvent(message: String) {
    Log.i(TAG, "LLM_HTTP $message")
  }

  /**
   * Records the full stack trace of a caught [Throwable] in the diagnostic log.
   * Verbose debug mode also adds it to the Logs tab. Called from model load, inference
   * gateway catch blocks, and the serve() catch-all to preserve stack traces that
   * would otherwise be reduced to just [Throwable.message].
   *
   * @param t The caught throwable
   * @param source Identifier for which catch block produced this (e.g. "model_load", "execute", "ktor_serve_catch_all")
   * @param modelName Optional model name for log entry context
   */
  private fun emitDebugStackTrace(t: Throwable, source: String, modelName: String? = null) {
    // Always, because the client only gets a general error and the user cannot repeat every problem.
    Log.e(TAG, "Exception in $source${modelName?.let { " ($it)" }.orEmpty()}", t)
    if (!ServerPrefs.isVerboseDebugEnabled(this)) return
    val traceText = "Source: $source\n${t.stackTraceToString()}"
    RequestLogStore.addEvent(
      "Exception in $source — stack trace",
      level = LogLevel.DEBUG,
      modelName = modelName,
      category = EventCategory.SERVER,
      body = traceText,
    )
  }

  companion object {
    internal const val TAG = "OlliteRT.Service"
    const val EXTRA_PORT = "extra_port"
    const val EXTRA_MODEL_NAME = "extra_model_name"
    /** Optional: an embedding model that loads after the main model. */
    internal const val EXTRA_SECONDARY_MODEL_NAME = "extra_secondary_model_name"
    internal const val EXTRA_SECONDARY_MODEL_TYPE = "extra_secondary_model_type"
    internal const val EXTRA_CONFIG_OVERRIDE_REQUEST_ID = "extra_config_override_request_id"
    /** Optional: identifies what triggered the start (e.g. "boot", "launch") for better error messages. */
    const val EXTRA_START_SOURCE = "extra_start_source"
    const val SOURCE_BOOT = "boot"
    const val SOURCE_LAUNCH = "launch"
    const val DEFAULT_PORT = com.ollitert.llm.server.data.prefs.DEFAULT_PORT
    private const val BOOT_ADDRESS_CHECK_INTERVAL_MS = 5_000L
    private const val LISTENER_CHECK_INTERVAL_MS = 60_000L
    /** About ten minutes. */
    private const val MAX_BOOT_ADDRESS_CHECKS = 120
    const val ACTION_STOP = "com.ollitert.llm.server.STOP_SERVER"
    const val ACTION_RELOAD = "com.ollitert.llm.server.RELOAD_SERVER"
    const val ACTION_RESET_KEEP_ALIVE = "com.ollitert.llm.server.RESET_KEEP_ALIVE"
    const val ACTION_RESET_FLOATING_MONITOR_POSITION = "com.ollitert.llm.server.RESET_FLOATING_MONITOR_POSITION"
    const val ACTION_REFRESH_RUNNING_NOTIFICATION = "com.ollitert.llm.server.REFRESH_RUNNING_NOTIFICATION"

    internal val reloadConfigOverrideRegistry = ReloadConfigOverrideRegistry()

    /**
     * Queued reload request to execute after the current model finishes loading.
     * Set by [queueReloadAfterLoad] when the user changes reinit-requiring settings
     * while a model is still loading. Consumed in the warmup thread after [onServerRunning].
     */
    internal data class PendingReload(val port: Int, val modelName: String, val configValues: Map<String, Any>?)
    /** Atomic to prevent lost updates when the UI thread writes a new reload while the warmup thread reads and clears. */
    internal val pendingReloadAfterLoad = java.util.concurrent.atomic.AtomicReference<PendingReload?>(null)

    /**
     * Update config values on the running service's model without reloading.
     * Used for non-reinitialization config changes (temperature, topK, topP, etc.).
     */
    @Volatile
    internal var activeInstance: ServerService? = null


    fun refreshThermalProtection() {
      activeInstance?.thermalProtection?.configure()
    }

    fun updateConfigValues(configValues: Map<String, Any>) {
      // Runs on the main thread, so it must not wait for the inference lock. A running
      // request has its own settings, and the next request reads the new ones.
      val model = activeInstance?.defaultModel ?: return
      model.configValues = configValues.toMap()
      // Update thinking/MTP state in metrics so the Status screen reflects the change
      ServerMetrics.setThinkingEnabled(model.isThinkingEnabled)
      ServerMetrics.setSpeculativeDecodingEnabled(model.isSpeculativeDecodingEnabled)
      ServerMetrics.setInferenceSettings(model.configValues)
      ServerMetrics.setMainModel(model.type, model.activeSettings)
    }
  }
}
