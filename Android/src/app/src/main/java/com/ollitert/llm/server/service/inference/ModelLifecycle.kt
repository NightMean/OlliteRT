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

package com.ollitert.llm.server.service.inference

import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.availableName
import com.ollitert.llm.server.data.model.isChat
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.model.isSpeculativeDecodingEnabled
import com.ollitert.llm.server.data.model.isThinkingEnabled
import com.ollitert.llm.server.diagnostics.knownPartsOf
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import android.content.Context
import android.os.SystemClock
import com.ollitert.llm.server.diagnostics.Log
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.IMPORTS_DIR
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_SHORT_CHARS
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.allowlist.ModelCatalogMerger
import com.ollitert.llm.server.data.allowlist.ModelDefaults
import com.ollitert.llm.server.data.allowlist.ModelFactory
import com.ollitert.llm.server.data.allowlist.defaults
import com.ollitert.llm.server.data.allowlist.isDownloadRefused
import com.ollitert.llm.server.data.repository.ImportedModelRecoveryException
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.configSpeculativeDecodingEnabled
import com.ollitert.llm.server.data.model.llmSupportAudio
import com.ollitert.llm.server.data.model.llmSupportImage
import com.ollitert.llm.server.data.storage.isModelUpdateStagingDirectory
import com.ollitert.llm.server.data.storage.ModelDownloadLocks
import com.ollitert.llm.server.data.storage.deleteModelDirectory
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.runtime.NonChatModelLoader
import com.ollitert.llm.server.runtime.LlmModelInstance
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.runtime.activeEmbeddingSettings
import com.ollitert.llm.server.runtime.npu.NpuRuntime
import com.ollitert.llm.server.runtime.npu.usesNpu
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val MODEL_RECOVERY_IN_PROGRESS_MESSAGE =
  "Model is recovering from an out-of-memory failure. Retry shortly."

/**
 * Manages the LLM model keep-alive lifecycle: idle timeout, auto-unload, auto-reload,
 * model selection, and helper utilities (image decoding, system instruction building).
 *
 * Separated from ServerService to isolate model lifecycle transitions from HTTP routing,
 * notification management, and inference execution concerns.
 *
 * Owns the keep-alive timer, model cache, and idle-unload state. The enclosing service
 * holds a reference and delegates model selection and keep-alive management here.
 */
class ModelLifecycle(
  private val context: Context,
  val modelCatalogMerger: ModelCatalogMerger,
  /** Reads imported models from DataStore. Provided by the service via Hilt EntryPoint. */
  private val readImportedModels: () -> List<ImportedModel> = { emptyList() },
) {

  private val payloadDecoder = MultimodalPayloadDecoder(context, activeModelName = { defaultModel?.name })

  companion object {
    private const val TAG = "OlliteRT.Lifecycle"
    private const val IDLE_RELOAD_RETRY_SECONDS = 30
    private const val NATIVE_WORK_CHECK_MS = 50L
  }

  // ── State ──────────────────────────────────────────────────────────────────

  /** Currently loaded model. Null when idle-unloaded or before first load. */
  @Volatile var defaultModel: Model? = null

  /** Cache of Model objects built from the allowlist, keyed by name. */
  val modelCache: MutableMap<String, Model> = java.util.concurrent.ConcurrentHashMap()

  /**
   * Atomically paired name + prefs key of the model that was unloaded due to idle timeout.
   * Using AtomicReference ensures resolveModelContext() never sees an inconsistent pair
   * (e.g. new name with old prefsKey) without requiring a lock on the read path.
   */
  private val keepAliveUnloadedRef = AtomicReference<Pair<String?, String?>>(null to null)

  /**
   * The unloaded model. A new version of the model list can drop a model, or the user can
   * disable its source, while the server uses it. Its file is still there, so the server
   * must load it again. Guarded by [keepAliveLock].
   */
  private var idleUnloadedModel: Model? = null

  /** Name of the model that was unloaded due to idle timeout, for auto-reload. */
  val keepAliveUnloadedModelName: String?
    get() = keepAliveUnloadedRef.get().first

  /** Stable prefs key for the idle-unloaded model (used by REST config endpoints). */
  val keepAliveUnloadedModelPrefsKey: String?
    get() = keepAliveUnloadedRef.get().second

  /** The idle-unloaded model, for what its file does not allow (used by REST config endpoints). */
  val keepAliveUnloadedModel: Model?
    get() = synchronized(keepAliveLock) { idleUnloadedModel }

  /** The main model, also while it is unloaded after its idle time. */
  internal val currentModel: Model?
    get() = synchronized(keepAliveLock) { defaultModel ?: idleUnloadedModel }

  fun setKeepAliveUnloadedModel(name: String?, prefsKey: String?) {
    keepAliveUnloadedRef.set(name to prefsKey)
    synchronized(keepAliveLock) { idleUnloadedModel = null }
  }

  // ── Keep-alive timer ───────────────────────────────────────────────────────
  // Uses a Handler on the main looper to schedule a delayed unload. The timer is reset
  // after each inference request completes. When it fires, native model memory (Engine +
  // Conversation) is released while the HTTP server stays running. The next request
  // triggers a synchronous model reload (blocking the HTTP thread until ready).

  private val keepAliveHandler = android.os.Handler(android.os.Looper.getMainLooper())
  /**
   * Lock protecting the idle-unload, reload-from-idle, and model selection transitions against
   * concurrent access. ALL reads and writes to [defaultModel] from service lifecycle paths
   * (onStartCommand, ACTION_RELOAD, onDestroy) and the inference hot path (selectModel) must
   * hold this lock. Without it, a keep-alive unload can race with an in-flight request, causing
   * the request thread to use a Model whose native Engine is being destroyed concurrently.
   *
   * Lock ordering (to prevent deadlock):
   * 1. idleReloadLock — outermost, for a complete reload from idle
   * 2. keepAliveLock — for model lifecycle transitions (load, unload, publish, select)
   * 3. inferenceLock (in ServerService) — innermost, for serializing inference
   * Never acquire keepAliveLock while holding inferenceLock.
   */
  val keepAliveLock = Any()

  /**
   * Held for a complete reload from idle, so that only one runs. The engine load takes
   * 10-60 s, and [keepAliveLock] is free during it: Stop and Reload take that lock on the
   * main thread. Take this lock before [keepAliveLock], never while holding it.
   */
  private val idleReloadLock = Any()

  /** Guarded by [keepAliveLock]. Changes when Stop or Reload takes all models. */
  private var modelOwnership = 0

  /** Guarded by [keepAliveLock]. */
  private var isIdleReloadRunning = false

  /** After a failed reload, requests fail fast until this time instead of loading again. */
  @Volatile private var nextIdleReloadAtMs = 0L

  private var activeRequestAdmissions = 0
  @Volatile private var isDestroyed = false

  /**
   * True while the runtime works on a request. That can be longer than the request itself:
   * the client can leave during a model load or before the native cancellation ends. The
   * engine must not be closed during that time.
   */
  @Volatile internal var hasNativeWork: () -> Boolean = { false }

  /** True while the runtime refuses all requests because an earlier one did not stop. */
  @Volatile internal var isRuntimeBlocked: () -> Boolean = { false }
  @Volatile private var idleCleanupFinished: CountDownLatch? = null
  private data class EmergencyUnloadState(
    val model: Model,
    val cleanupReady: CountDownLatch,
    val cleanupFinished: CountDownLatch,
  )
  private var emergencyUnloadState: EmergencyUnloadState? = null

  /** Keeps a selected model alive until the complete HTTP response has been written. */
  internal class RequestAdmission internal constructor(
    private val release: () -> Unit,
  ) : AutoCloseable {
    private val isReleased = AtomicBoolean(false)

    override fun close() {
      if (isReleased.compareAndSet(false, true)) release()
    }
  }

  /** Lifecycle-aware scope for background work (idle unload, cleanup). Cancelled on destroy. */
  private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private val keepAliveRunnable = Runnable { onKeepAliveTimeout() }

  /**
   * Called when the keep-alive idle timer fires on the main thread.
   * Posts the actual work (lock acquisition + native cleanup) to IO dispatcher to avoid
   * blocking the main thread.
   */
  private fun onKeepAliveTimeout() {
    lifecycleScope.launch {
      // Publish the lifecycle transition under the short state lock, then close native
      // resources outside it. Reload waits on the cleanup latch from a Ktor worker instead
      // of making Stop/Reload on the main thread wait for Engine.close().
      data class UnloadInfo(val model: Model, val minutes: Int, val cleanupFinished: CountDownLatch)
      val info: UnloadInfo = synchronized(keepAliveLock) {
        if (isDestroyed) return@launch
        if (activeRequestAdmissions > 0 || ServerMetrics.isInferring.value || hasNativeWork()) {
          val recheckMs = ServerPrefs.getTimeoutKeepAliveRecheckSeconds(context) * 1000
          keepAliveHandler.postDelayed(keepAliveRunnable, recheckMs)
          Log.i(TAG, "Keep-alive: model has active requests, will recheck in ${recheckMs / 1000}s")
          return@launch
        }
        val model = defaultModel ?: return@launch
        val mins = ServerPrefs.getKeepAliveMinutes(context)
        Log.i(TAG, "Keep-alive: unloading model ${model.name} after ${mins}m idle")
        keepAliveUnloadedRef.set(model.name to model.prefsKey)
        idleUnloadedModel = model
        // Null defaultModel inside the lock so selectModel() sees it as unavailable immediately.
        // Keep model.instance non-null so cleanUp() can close the native Engine/Conversation.
        defaultModel = null
        modelCache.remove(model.name, model)
        ServerMetrics.onModelIdleUnloaded()
        val cleanupFinished = CountDownLatch(1)
        idleCleanupFinished = cleanupFinished
        UnloadInfo(model, mins, cleanupFinished)
      }
      try {
        ServerLlmModelHelper.safeCleanup(info.model)
      } finally {
        info.cleanupFinished.countDown()
      }
      // A later admitted request sees the idle-unloaded state and performs one reload.
      RequestLogStore.addEvent(
        "Model unloaded: ${info.model.name} (after ${info.minutes}m idle, keep_alive)",
        modelName = keepAliveUnloadedModelName,
        category = EventCategory.MODEL,
      )
    }
  }

  /** Cancel any pending keep-alive unload timer. */
  fun cancelKeepAliveTimer() {
    keepAliveHandler.removeCallbacks(keepAliveRunnable)
  }

  /** Cancel the lifecycle scope to prevent coroutine leaks when the service is destroyed. */
  fun destroy() {
    synchronized(keepAliveLock) {
      isDestroyed = true
      cancelKeepAliveTimer()
      // Service shutdown has already stopped request admission and interrupted
      // inference, so a deferred OOM cleanup must not remain blocked on old leases.
      emergencyUnloadState?.cleanupReady?.countDown()
    }
    lifecycleScope.cancel()
  }

  /**
   * Admit one model-using HTTP request. The lease must cover response writing,
   * including the complete SSE writer lifetime, not only handler construction.
   */
  internal fun tryAcquireRequestAdmission(): RequestAdmission? {
    synchronized(keepAliveLock) {
      check(!isDestroyed) { "Model lifecycle is destroyed" }
      if (emergencyUnloadState != null) return null
      cancelKeepAliveTimer()
      activeRequestAdmissions++
    }
    return RequestAdmission(::releaseRequestAdmission)
  }

  private fun releaseRequestAdmission() {
    synchronized(keepAliveLock) {
      check(activeRequestAdmissions > 0) { "No active model request admission to release" }
      activeRequestAdmissions--
      if (activeRequestAdmissions == 0) {
        val emergency = emergencyUnloadState
        if (emergency != null) {
          emergency.cleanupReady.countDown()
        } else if (!isDestroyed) {
          resetKeepAliveTimer()
        }
      }
    }
  }

  /**
   * False while [tryAcquireRequestAdmission], [selectModel] or the runtime refuses every request.
   * A model that is busy or unloaded after its idle time can still answer.
   */
  internal fun canAnswerRequests(): Boolean = synchronized(keepAliveLock) {
    if (isDestroyed || emergencyUnloadState != null || isRuntimeBlocked()) return false
    defaultModel != null ||
      (keepAliveUnloadedModelName != null && SystemClock.elapsedRealtime() >= nextIdleReloadAtMs)
  }

  internal fun activeRequestAdmissionCount(): Int =
    synchronized(keepAliveLock) { activeRequestAdmissions }

  /** Waits off the main thread until an idle-unloaded Engine has finished closing. */
  internal fun awaitIdleCleanup() {
    val cleanup = idleCleanupFinished ?: return
    awaitLatchUninterruptibly(cleanup)
  }

  internal fun hasActiveIdleCleanup(): Boolean = (idleCleanupFinished?.count ?: 0) > 0

  /**
   * Emergency unload after an OutOfMemoryError on the serving path.
   *
   * Restores the invariant that all [defaultModel] writes hold [keepAliveLock] —
   * this must never be done by mutating the field directly from an HTTP coroutine.
   * The state transition mirrors the idle unload: null the reference, record the
   * unloaded marker so the next admitted request auto-reloads via
   * [reloadModelFromIdle], and publish the cleanup latch so a concurrent reloader
   * waits for `Engine.close()` instead of racing it.
   *
   * The model is unpublished immediately so no new work can select it. Existing
   * request admissions keep their lease and finish without concurrent teardown;
   * one process-wide cleanup starts after the last lease releases. New admissions
   * receive a retryable rejection until cleanup completes.
   *
   * Returns true when the next request loads the model again, so the server still works.
   */
  fun emergencyUnloadOnOom(): Boolean {
    // A reload replaces this function, but the old engine belongs to the old work.
    val hasWorkOnEngine = hasNativeWork
    val ownership: Int
    val emergency = synchronized(keepAliveLock) {
      if (isDestroyed) return false
      if (emergencyUnloadState != null) return true
      val model = defaultModel ?: return keepAliveUnloadedModelName != null
      Log.w(TAG, "OOM: emergency-unloading model ${model.name}")
      keepAliveUnloadedRef.set(model.name to model.prefsKey)
      idleUnloadedModel = model
      defaultModel = null
      ownership = modelOwnership
      modelCache.remove(model.name, model)
      ServerMetrics.onModelIdleUnloaded()
      val cleanupReady = CountDownLatch(1)
      val cleanupFinished = CountDownLatch(1)
      idleCleanupFinished = cleanupFinished
      EmergencyUnloadState(model, cleanupReady, cleanupFinished).also { state ->
        emergencyUnloadState = state
        if (activeRequestAdmissions == 0) state.cleanupReady.countDown()
      }
    }

    // Queue cleanup immediately on the process-wide native cleanup chain. It waits
    // for the final pre-OOM admission, and survives service-scope cancellation.
    ServerCleanupCoordinator.enqueueCleanup("OlliteRT-OomCleanup") {
      awaitLatchUninterruptibly(emergency.cleanupReady)
      awaitNativeWork(hasWorkOnEngine, ownership)
      try {
        ServerLlmModelHelper.safeCleanup(emergency.model)
      } finally {
        synchronized(keepAliveLock) {
          if (emergencyUnloadState === emergency) emergencyUnloadState = null
        }
        emergency.cleanupFinished.countDown()
      }
    }
    return true
  }

  /** After a stop or reload the wait has a limit, because the next load waits for this cleanup. */
  private fun awaitNativeWork(hasWorkOnEngine: () -> Boolean, ownership: Int) {
    var waitedAfterStopMs = 0L
    while (hasWorkOnEngine() && waitedAfterStopMs < ServerCleanupCoordinator.NATIVE_WORK_STOP_TIMEOUT_MS) {
      SystemClock.sleep(NATIVE_WORK_CHECK_MS)
      val isStopped = isDestroyed || synchronized(keepAliveLock) { ownership != modelOwnership }
      if (isStopped) waitedAfterStopMs += NATIVE_WORK_CHECK_MS
    }
  }

  private fun awaitLatchUninterruptibly(latch: CountDownLatch) {
    var wasInterrupted = false
    while (latch.count > 0) {
      try {
        latch.await()
      } catch (_: InterruptedException) {
        wasInterrupted = true
      }
    }
    if (wasInterrupted) Thread.currentThread().interrupt()
  }

  /**
   * Reset the keep-alive idle timer. Called after each inference completes.
   * If keep_alive is enabled, schedules a model unload after the configured idle duration.
   */
  fun resetKeepAliveTimer() {
    synchronized(keepAliveLock) {
      cancelKeepAliveTimer()
      if (isDestroyed || activeRequestAdmissions > 0) return
      if (!ServerPrefs.isKeepAliveEnabled(context)) return
      val minutes = ServerPrefs.getKeepAliveMinutes(context)
      if (minutes <= 0) return
      keepAliveHandler.postDelayed(keepAliveRunnable, minutes * 60_000L)
    }
  }

  // ── Model reload from idle ─────────────────────────────────────────────────

  /**
   * Initialize the LiteRT engine for [model] using persisted settings. For a chat model,
   * vision support follows the eager-vision pref, audio follows model capability, and
   * the system instruction is built from the model's stored prompt.
   *
   * Returns the engine error message ("" on success). On success also sets
   * [Model.initializedWithVision] to match the requested capability.
   *
   * Shared by the initial load path (ServerModelLoader) and keep-alive
   * reload-from-idle so capability resolution cannot drift between them.
   * Deliberately distinct from [InferenceModelPreparer.reinitIfNeeded], which
   * serves request-scoped vision/audio upgrades with config overrides.
   */
  fun initializeEngine(model: Model): String {
    if (!model.isChat) return NonChatModelLoader.load(context, model, ServerMetrics::onCpuFallbackStarted)
    val eagerVision = ServerPrefs.isEagerVisionInit(context)
    val supportImage = model.llmSupportImage && eagerVision
    val supportAudio = model.llmSupportAudio
    var initErr = ""
    ServerLlmModelHelper.initialize(
      context = context,
      model = model,
      supportImage = supportImage,
      supportAudio = supportAudio,
      onDone = { initErr = it },
      systemInstruction = buildSystemInstruction(model.prefsKey),
    )
    if (initErr.isEmpty()) {
      model.initializedWithVision = supportImage
    }
    return initErr
  }

  /**
   * Reload the model after it was unloaded due to keep_alive idle timeout.
   * Blocks the calling thread (request handler thread) until the model is ready.
   * Returns the loaded model, or null if reload fails.
   *
   * Concurrent requests wait on [idleReloadLock] and get the same model. If Stop or Reload
   * takes over in the meantime, the loaded model is closed again and not published.
   */
  private fun reloadModelFromIdle(): Model? = synchronized(idleReloadLock) {
    val modelName: String
    val unloadedModel: Model?
    val ownership: Int
    synchronized(keepAliveLock) {
      // Another request may have reloaded the model already.
      defaultModel?.let { return it }
      // The cleanup after an out-of-memory error waits for all admitted requests. This is
      // one of them, so it must not wait for that cleanup.
      if (isDestroyed || emergencyUnloadState != null || SystemClock.elapsedRealtime() < nextIdleReloadAtMs) return null
      modelName = keepAliveUnloadedModelName ?: return null
      unloadedModel = idleUnloadedModel
      ownership = modelOwnership
      isIdleReloadRunning = true
    }
    var published: Model? = null
    try {
      awaitIdleCleanup()
      Log.i(TAG, "Keep-alive: reloading model $modelName (waking from idle)")
      ServerMetrics.onKeepAliveReloadStarted()
      RequestLogStore.addEvent(
        "Auto-reloading model: $modelName (keep_alive wake-up)",
        modelName = modelName,
        category = EventCategory.MODEL,
      )
      ServerMetrics.onModelReloadedFromIdle()

      val loadStart = SystemClock.elapsedRealtime()
      // pickModelByName already restores persisted inference config via restoreInferenceConfig
      val listedModel = pickModelByName(modelName)
      val hasFile = { candidate: Model -> File(candidate.getPath(context)).exists() }
      val model = listedModel?.takeIf(hasFile) ?: unloadedModel?.takeIf(hasFile)?.also {
        Log.w(TAG, "Keep-alive: the model list has no file for $modelName any more, using its last entry")
        ModelFactory.restoreInferenceConfig(context, it)
      } ?: listedModel
      val initErr = if (model == null) "model not found" else initializeEngine(model)
      if (model == null || initErr.isNotEmpty()) {
        Log.e(TAG, "Keep-alive: model reload failed: ${knownPartsOf(initErr)}")
        RequestLogStore.addEvent(
          "Keep-alive reload failed",
          unsafeDetails = initErr,
          level = LogLevel.ERROR,
          modelName = modelName,
          category = EventCategory.MODEL,
        )
        return null
      }
      synchronized(keepAliveLock) {
        if (!isDestroyed && ownership == modelOwnership) {
          // The user can change settings during the load, which reads them at its start.
          ModelFactory.restoreInferenceConfig(context, model)
          // Preserve actual loaded speculative decoding state if CPU fallback disabled it.
          val loadedInstance = model.instance as? LlmModelInstance
          if (loadedInstance != null && !loadedInstance.speculativeDecodingEnabled &&
            model.configValues.configSpeculativeDecodingEnabled() == true
          ) {
            model.configValues = model.configValues + (ConfigKeys.ENABLE_SPECULATIVE_DECODING.id to false)
          }
          defaultModel = model
          modelCache[model.name] = model
          keepAliveUnloadedRef.set(null to null)
          idleUnloadedModel = null
          published = model
        }
      }
      if (published == null) {
        Log.i(TAG, "Keep-alive: server was stopped or reloaded — discarding model $modelName")
        ServerLlmModelHelper.safeCleanup(model)
        return null
      }
      retireOlderVersionsAfterLoad(model)
      val loadMs = SystemClock.elapsedRealtime() - loadStart
      ServerMetrics.recordModelLoadTime(loadMs)
      // The settings can change while the model is unloaded.
      publishModelSettings(model)
      RequestLogStore.addEvent(
        "Model reloaded: ${model.name} (${loadMs}ms, keep_alive wake-up)",
        modelName = model.name,
        category = EventCategory.MODEL,
      )
      // Reset keep-alive timer for the next idle period
      resetKeepAliveTimer()
      return model
    } finally {
      synchronized(keepAliveLock) {
        isIdleReloadRunning = false
        // Keep the idle state after a failure, for example when memory was short for a
        // moment. Without it, every later request would fail until a manual restart.
        if (published == null && !isDestroyed && ownership == modelOwnership) {
          nextIdleReloadAtMs = SystemClock.elapsedRealtime() + IDLE_RELOAD_RETRY_SECONDS * 1000L
          ServerMetrics.onModelIdleUnloaded()
        }
      }
      // The Logs timer must stop on success, failure, early return, or exception.
      ServerMetrics.onKeepAliveReloadFinished()
    }
  }

  /** Shows the settings of a loaded model on the Status screen and in the metrics. */
  internal fun publishModelSettings(model: Model) {
    ServerMetrics.setActiveAccelerator(model.loadedAccelerator)
    ServerMetrics.setThinkingEnabled(model.isThinkingEnabled)
    ServerMetrics.setSpeculativeDecodingEnabled(model.isSpeculativeDecodingEnabled)
    ServerMetrics.setInferenceSettings(model.configValues)
    ServerMetrics.setMainEmbeddingSettings(model.activeEmbeddingSettings)
  }

  /**
   * Hands all loaded models to the caller for cleanup and clears the lifecycle references.
   * A reload from idle that still runs drops its result, see [awaitIdleReload].
   */
  internal fun takeModelsForCleanup(): Set<Model> = synchronized(keepAliveLock) {
    modelOwnership++
    nextIdleReloadAtMs = 0L
    // Otherwise a request to the next server would load this model next to the new one.
    keepAliveUnloadedRef.set(null to null)
    val models = linkedSetOf<Model>()
    defaultModel?.let(models::add)
    defaultModel = null
    models.addAll(modelCache.values.filter { it.instance != null })
    modelCache.clear()
    models
  }

  internal fun hasActiveIdleReload(): Boolean = synchronized(keepAliveLock) { isIdleReloadRunning }

  /** Waits off the main thread until a reload from idle has published or closed its model. */
  internal fun awaitIdleReload() = synchronized(idleReloadLock) {}

  // ── Model lookup ───────────────────────────────────────────────────────────

  /**
   * Looks up a model by name from the allowlist or imported models registry, builds it,
   * and restores its persisted inference config. Does NOT initialize the LiteRT Engine —
   * the caller must call [ServerLlmModelHelper.initialize] separately.
   *
   * Resolution order:
   * 1. Allowlist models (from model_allowlist.json)
   * 2. Imported models (from DataStore, stored via the Import dialog)
   */
  fun pickModelByName(name: String): Model? = pickModelByName(name, readImportedModels)

  internal fun pickModelByName(name: String, importedModels: List<ImportedModel>): Model? =
    pickModelByName(name) { importedModels }

  private fun pickModelByName(name: String, readImports: () -> List<ImportedModel>): Model? {
    val externalDir = context.getExternalFilesDir(null) ?: return null
    val importsDir = File(externalDir, IMPORTS_DIR)

    // 1. Try allowlist models first
    val allowlist = modelCatalogMerger.load()
    val allowlistMatch = allowlist.firstOrNull { it.name.equals(name, ignoreCase = true) }
    val model = if (allowlistMatch != null) {
      val built = ModelFactory.buildAllowedModel(allowlistMatch, importsDir)
      built.preProcess()
      built
    } else {
      // 2. Fall back to imported models from DataStore
      val importedMatch = try {
        readImports().firstOrNull {
          it.fileName.equals(name, ignoreCase = true) ||
            ModelFactory.importedModelId(it.fileName).equals(name, ignoreCase = true)
        }
      } catch (e: ImportedModelRecoveryException) {
        throw e
      } catch (e: Exception) {
        Log.w(TAG, "Failed to read imported models from DataStore", e)
        null
      }
      if (importedMatch != null) {
        Log.i(TAG, "Model '$name' found in imported models registry")
        ModelFactory.buildImportedModel(importedMatch)
      } else {
        null
      }
    } ?: return null

    // Resolve the actual on-disk version: the allowlist may point to a newer commitHash
    // but the user still has an older file from updatableModelFiles.
    resolveOnDiskVersion(model, externalDir)

    // Restore persisted inference config so settings survive app/service restarts
    ModelFactory.restoreInferenceConfig(context, model)
    return model
  }

  /**
   * Finds any downloaded model other than [excludeName] whose files resolve on disk.
   *
   * Self-healing fallback for auto-start paths: when the configured default model
   * has been deleted or renamed, boot/launch auto-start would otherwise fail and
   * leave the server down until a human intervenes — the exact failure mode of a
   * phone left in a drawer for weeks. Returns null when nothing usable exists.
   */
  internal fun pickFallbackModel(excludeName: String, importedModels: List<ImportedModel>): Model? {
    val externalDir = context.getExternalFilesDir(null) ?: return null
    val importsDir = File(externalDir, IMPORTS_DIR)

    fun resolvesToDisk(model: Model): Boolean = try {
      File(model.getPath(context)).exists()
    } catch (e: Exception) {
      Log.w(TAG, "Failed to resolve path for fallback candidate '${model.name}'", e)
      false
    }
    // Nobody may be there to accept the licence, so another model is a better choice.
    fun needsUser(model: Model): Boolean = model.usesNpu && NpuRuntime.needsLicense(context)

    // Same precedence as pickModelByName: allowlist entries first, then imported models.
    for (entry in modelCatalogMerger.load()) {
      if (entry.name.equals(excludeName, ignoreCase = true)) continue
      // Only a chat model can replace a missing chat model.
      if (!entry.isChat) continue
      val candidate = try {
        ModelFactory.buildAllowedModel(entry, importsDir).also { it.preProcess() }
      } catch (e: Exception) {
        Log.w(TAG, "Skipping allowlist entry '${entry.name}' in fallback scan", e)
        continue
      }
      resolveOnDiskVersion(candidate, externalDir)
      if (resolvesToDisk(candidate)) {
        ModelFactory.restoreInferenceConfig(context, candidate)
        if (needsUser(candidate)) continue
        return candidate
      }
    }
    for (info in importedModels) {
      if (
        info.fileName.equals(excludeName, ignoreCase = true) ||
        ModelFactory.importedModelId(info.fileName).equals(excludeName, ignoreCase = true)
      ) continue
      if (info.defaults !is ModelDefaults.Chat) continue
      val candidate = try {
        ModelFactory.buildImportedModel(info)
      } catch (e: Exception) {
        Log.w(TAG, "Skipping imported model '${info.fileName}' in fallback scan", e)
        continue
      }
      if (resolvesToDisk(candidate)) {
        ModelFactory.restoreInferenceConfig(context, candidate)
        if (needsUser(candidate)) continue
        return candidate
      }
    }
    return null
  }

  private fun resolveOnDiskVersion(model: Model, externalDir: File) {
    if (model.localModelFilePathOverride.isNotEmpty()) return
    val extracted = model.isZip && model.unzipDir.isNotEmpty()
    fun artifactName(fileName: String): String = if (extracted) model.unzipDir else fileName
    fun installed(path: File): Boolean = if (extracted) path.isDirectory else path.isFile
    val currentPath = File(externalDir, "${model.normalizedName}/${model.version}/${artifactName(model.downloadFileName)}")
    if (installed(currentPath)) {
      Log.i(TAG, "Model '${model.name}' found at current version ${model.version}/" +
        "${model.downloadFileName}")
      return
    }

    for (updatable in model.updatableModelFiles) {
      if (updatable.commitHash.isEmpty()) continue
      val oldPath = File(externalDir, "${model.normalizedName}/${updatable.commitHash}/${artifactName(updatable.fileName)}")
      if (installed(oldPath)) {
        Log.i(TAG, "Resolved '${model.name}' to older version ${updatable.commitHash} via updatableModelFiles")
        model.version = updatable.commitHash
        model.downloadFileName = updatable.fileName
        if (oldPath.isFile) model.totalBytes = oldPath.length()
        model.updatable = true
        model.downloadRefused = model.isDownloadRefused()
        model.applyUpdateHints(context.getString(R.string.config_hint_requires_model_update))
        return
      }
    }

    // Last resort: scan version directories for the expected model file.
    val modelDir = File(externalDir, model.normalizedName)
    if (!modelDir.isDirectory) return
    val versionDirs = modelDir.listFiles { it.isDirectory && !isModelUpdateStagingDirectory(it.name) } ?: return
    for (dir in versionDirs) {
      val candidate = File(dir, artifactName(model.downloadFileName))
      if (installed(candidate) && (extracted || candidate.length() > 0)) {
        Log.w(TAG, "Resolved '${model.name}' via filesystem scan — found in ${dir.name}/" +
          " (not in updatableModelFiles; allowlist may be incomplete)")
        model.version = dir.name
        if (candidate.isFile) model.totalBytes = candidate.length()
        return
      }
    }
  }

  internal fun retireOlderVersionsAfterLoad(model: Model) {
    val latest = model.latestModelFile ?: return
    if (model.updatable || model.updatableModelFiles.isEmpty() || model.version != latest.commitHash ||
      model.downloadFileName != latest.fileName
    ) return
    lifecycleScope.launch {
      val root = context.getExternalFilesDir(null)?.resolve(model.normalizedName) ?: return@launch
      ModelDownloadLocks.tryWithModel(model.name) {
        if (!File(model.getPath(context)).exists()) return@tryWithModel
        for (previous in model.updatableModelFiles) {
          val version = previous.commitHash
          if (version.isBlank() || version == latest.commitHash || '/' in version || '\\' in version) continue
          try {
            if (!root.deleteModelDirectory(version)) Log.w(TAG, "Could not remove an old version of '${model.name}'")
          } catch (e: Exception) {
            Log.w(TAG, "Could not remove an old version of '${model.name}'", e)
          }
        }
      }
    }
  }

  // ── Model selection (per-request) ──────────────────────────────────────────

  /** Result of [selectModel]: either the active model or a descriptive error. */
  sealed class ModelSelection {
    data class Ok(val model: Model) : ModelSelection()
    data class Error(
      val statusCode: Int,
      val message: String,
      val retryAfterSeconds: Int? = null,
      /** Without text of the client, for the diagnostic log. */
      val loggableMessage: String = message,
    ) : ModelSelection()
  }

  /**
   * Resolves the model to use for an inference request. Handles idle-reload when the model
   * was unloaded by keep_alive, validates the client's requested model name against the
   * active model, and returns a descriptive error if there's a mismatch.
   */
  fun selectModel(requestedModel: String?): ModelSelection = select(requestedModel, isForEmbedding = false)

  /** Like [selectModel], for a request that needs vectors. */
  internal fun selectEmbeddingModel(requestedModel: String?): ModelSelection = select(requestedModel, isForEmbedding = true)

  private fun select(requestedModel: String?, isForEmbedding: Boolean): ModelSelection {
    // Before the reload, because a model of the wrong type cannot answer after it either.
    currentModel?.let { wrongTypeError(it, isForEmbedding) }?.let { return it }
    // If model was unloaded due to keep_alive idle timeout, auto-reload it.
    // After reload, fall through to the name-matching check below — don't return Ok
    // blindly, since the client may have requested a different model than what was
    // idle-unloaded.
    if (defaultModel == null && keepAliveUnloadedModelName != null && reloadModelFromIdle() == null) {
      return ModelSelection.Error(
        503,
        "Failed to reload model after idle timeout — check logs for details",
        retryAfterSeconds = IDLE_RELOAD_RETRY_SECONDS,
      )
    }

    // The HTTP layer holds RequestAdmission across this call and the complete response.
    // This lock makes selection atomic with unload/reload lifecycle transitions.
    synchronized(keepAliveLock) {
      val active = defaultModel
        ?: return ModelSelection.Error(503, "No model is currently loaded")

      wrongTypeError(active, isForEmbedding)?.let { return it }
      return selectByName(active, requestedModel, neighborName = if (isForEmbedding) null else ServerMetrics.secondaryModel.value.availableName)
    }
  }

  private fun wrongTypeError(model: Model, isForEmbedding: Boolean): ModelSelection.Error? = when {
    model.isEmbedding == isForEmbedding -> null
    isForEmbedding -> noEmbeddingModelError()
    else -> ModelSelection.Error(
      400,
      "'${model.name}' is an embedding model and cannot chat. Send texts to /v1/embeddings, or start a chat model in OlliteRT.",
    )
  }

  // ── Utilities ──────────────────────────────────────────────────────────────

  /** Builds the LiteRT systemInstruction from the per-model system prompt stored in prefs. */
  fun buildSystemInstruction(modelPrefsKey: String): Contents? {
    if (!ServerPrefs.isCustomPromptsEnabled(context)) return null
    val prompt = ServerPrefs.getSystemPrompt(context, modelPrefsKey)
    if (prompt.isBlank()) return null
    return Contents.of(listOf(Content.Text(prompt)))
  }

  /**
   * Decodes base64 image data URIs from chat messages into raw byte arrays for multimodal
   * inference. Delegates to [MultimodalPayloadDecoder] — kept as a delegate so existing
   * handler wiring keeps compiling.
   */
  fun decodeImageDataUris(messages: List<ChatMessage>): List<ByteArray> =
    payloadDecoder.decodeImageDataUris(messages)

  /** See [MultimodalPayloadDecoder.replaceUnusableOldMedia]. */
  fun replaceUnusableOldMedia(messages: List<ChatMessage>, hasImages: Boolean, hasAudio: Boolean): List<ChatMessage> =
    payloadDecoder.replaceUnusableOldMedia(messages, hasImages, hasAudio)

  /** See [MultimodalPayloadDecoder.prepareUnusableOldMedia]. */
  internal fun prepareUnusableOldMedia(
    messages: List<ChatMessage>,
    hasImages: Boolean,
    hasAudio: Boolean,
  ): PreparedMultimodalMessages =
    payloadDecoder.prepareUnusableOldMedia(messages, hasImages, hasAudio)

  /** See [MultimodalPayloadDecoder.decodeMediaPayloads]. */
  internal fun decodeMediaPayloads(
    messages: List<ChatMessage>,
    includeImages: Boolean,
    includeAudio: Boolean,
    prepared: PreparedMultimodalMessages? = null,
  ): Pair<List<ByteArray>, List<ByteArray>> =
    payloadDecoder.decodeMediaPayloads(messages, includeImages, includeAudio, prepared)

  /**
   * Decodes base64 audio data strings from `input_audio` content parts into raw byte arrays.
   * Delegates to [MultimodalPayloadDecoder].
   */
  fun decodeAudioData(dataStrings: List<String>): List<ByteArray> =
    payloadDecoder.decodeAudioData(dataStrings)
}

/**
 * A client can leave the name out, or write it in another way (e.g. "gemma-4-e2b" for "Gemma_4_E2B_it").
 *
 * @param neighborName The model of the other type that runs next to [active]. The client can see it in
 *   the model list, so an error must not say that it is not loaded.
 */
internal fun selectByName(active: Model, requestedModel: String?, neighborName: String?): ModelLifecycle.ModelSelection {
  val requested = requestedModel?.trim().orEmpty()
  if (requested.isEmpty() || requested.equals("local", ignoreCase = true) ||
    requested.equals("default", ignoreCase = true)
  ) {
    return ModelLifecycle.ModelSelection.Ok(active)
  }
  val requestedKey = BridgeUtils.normalizeModelKey(requested)
  val activeKey = BridgeUtils.normalizeModelKey(active.name)
  val legacyStorageKey = if (active.imported) {
    BridgeUtils.normalizeModelKey(active.storageFileName)
  } else {
    null
  }
  if (requestedKey == activeKey || requestedKey == legacyStorageKey) {
    return ModelLifecycle.ModelSelection.Ok(active)
  }
  if (neighborName != null && requestedKey == BridgeUtils.normalizeModelKey(neighborName)) {
    return ModelLifecycle.ModelSelection.Error(
      400,
      if (active.isEmbedding) "'$neighborName' is a chat model and cannot make embeddings. Please select '${active.name}' for them."
      else "'$neighborName' is an embedding model and cannot chat. Send texts to /v1/embeddings, or select '${active.name}' to chat.",
    )
  }
  return ModelLifecycle.ModelSelection.Error(
    400,
    "Model '${requested}' is not loaded. Currently loaded: '${active.name}'. " +
      "Please select '${active.name}' in your client or load the requested model on the device first.",
    loggableMessage = "Model '${BridgeUtils.safeClientLabel(requested)}' is not loaded. Currently loaded: '${active.name}'",
  )
}
