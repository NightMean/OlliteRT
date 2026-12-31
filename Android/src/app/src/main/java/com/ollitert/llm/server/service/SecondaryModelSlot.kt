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

import android.content.Context
import android.os.SystemClock
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.AppStateException
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_LONG_CHARS
import com.ollitert.llm.server.data.repository.ImportedModelRecoveryException
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.runtime.activeEmbeddingSettings
import com.ollitert.llm.server.service.inference.EmbeddingModelAccess
import com.ollitert.llm.server.service.inference.ModelLifecycle.ModelSelection
import com.ollitert.llm.server.service.inference.noEmbeddingModelError
import com.ollitert.llm.server.service.inference.selectByName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** What [SecondaryModelSlot] needs from the rest of the app. */
internal interface SecondaryModelRuntime {
  /**
   * Returns the model with its saved settings, or null if its file is not on the phone.
   *
   * @param lastUsed the model before its idle time. The model list can lose a model while it runs.
   */
  suspend fun find(modelName: String, lastUsed: Model?): Model?

  fun hasEnoughRam(model: Model): Boolean

  /** Takes seconds. Returns the error text for the user, or an empty text. */
  fun load(model: Model, isCancelled: () -> Boolean): String

  /** Reads the settings again, because the user can change them during the load. */
  fun refreshSettings(model: Model)

  /** Waits until the runtime stops. Must not throw. */
  fun unload(model: Model)

  /** Null if an idle model stays loaded. */
  fun keepAliveMinutes(): Int?
}

/**
 * Holds the embedding model that runs next to the main model. It lives as long as the service, so
 * a change of the main model does not unload it. A failure must not stop the main model.
 *
 * All functions except [acquire] return at once, so that the main thread can call them.
 */
internal class SecondaryModelSlot(
  private val context: Context,
  private val runtime: SecondaryModelRuntime,
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
  /** Guards all fields and the state in [ServerMetrics]. Never held while a model loads or closes. */
  private val lock = Any()
  private var isClosed = false

  /** Changes when another model, or none, takes the slot. An older load then drops its result. */
  private var generation = 0
  private var loaded: Model? = null
  private var loadJob: Job? = null

  /** The state and the model before the idle time, for the next load. */
  private var idle: Pair<SecondaryModelState.Running, Model>? = null
  private var idleTimer: Job? = null
  private var activeRequests = 0

  /** After a failed reload, requests fail fast until this time. */
  private var nextReloadAtMs = 0L

  /** Set after a failed auto start, because nobody is there to load the model again. */
  private var nextAutoStartAtMs: Long? = null

  /** The model that waits for the main model. Stays set if the main model fails, for the next start. */
  private var waiting: SecondaryModelState.Waiting? = null

  /** Replaces a model that is already in the slot. */
  fun load(modelName: String): Unit = synchronized(lock) {
    if (isClosed) return
    clear()
    startLoad(modelName)
    return
  }

  /** Two models must not load at the same time, because this can use all the memory of the phone. */
  fun loadAfterMainModel(modelName: String, isAutoStart: Boolean = false): Unit = synchronized(lock) {
    if (isClosed) return
    clear()
    val state = SecondaryModelState.Waiting(modelName, isAutoStart)
    waiting = state
    ServerMetrics.setSecondaryModel(state)
  }

  /**
   * Call before each load of a main model. A model that failed, or that never loaded because the
   * main model failed, gets another chance, because a client can reload only the server.
   */
  fun retryAfterMainModel(mainModelName: String): Unit = synchronized(lock) {
    val retry = when (val state = ServerMetrics.secondaryModel.value) {
      is SecondaryModelState.Failed -> SecondaryModelState.Waiting(state.modelName, isAutoStart = true)
      SecondaryModelState.None -> waiting
      else -> null
    }
    if (retry != null && retry.modelName != mainModelName) loadAfterMainModel(retry.modelName, retry.isAutoStart)
  }

  fun loadWaitingModel(): Unit = synchronized(lock) {
    val waiting = ServerMetrics.secondaryModel.value as? SecondaryModelState.Waiting ?: return
    startLoad(waiting.modelName, waiting.isAutoStart)
    return
  }

  fun unload(): Unit = synchronized(lock) {
    if (isClosed) return
    clear()
    ServerMetrics.setSecondaryModel(SecondaryModelState.None)
  }

  /** The start of the server can still run on another thread while the service stops. */
  fun close() = synchronized(lock) {
    unload()
    isClosed = true
  }

  /** Applies a setting that needs no new load. */
  fun updateConfigValues(modelName: String, configValues: Map<String, Any>): Unit = synchronized(lock) {
    val model = (loaded ?: idle?.second)?.takeIf { it.name == modelName } ?: return
    val state = ServerMetrics.secondaryModel.value as? SecondaryModelState.Running ?: return
    model.configValues = configValues.toMap()
    val newState = state.copy(settings = model.activeEmbeddingSettings ?: state.settings)
    idle = idle?.copy(first = newState)
    ServerMetrics.setSecondaryModel(newState)
  }

  /** Starts the idle time again, also with a new value from the settings. */
  fun resetKeepAliveTimer(): Unit = synchronized(lock) {
    idleTimer?.cancel()
    idleTimer = null
    if (loaded == null || activeRequests > 0) return
    val minutes = runtime.keepAliveMinutes() ?: return
    idleTimer = scope.launch {
      delay(minutes * 60_000L)
      unloadIdleModel(minutes, currentCoroutineContext().job)
    }
  }

  /** Waits for a model that loads, so not for the main thread. */
  fun acquire(requestedModel: String?): EmbeddingModelAccess {
    val job = synchronized(lock) {
      tryAcquire(requestedModel)?.let { return it }
      loadJob?.takeIf { it.isActive } ?: startReload()
    }
    // With a limit, because a load can wait for a download of the same model.
    runBlocking { withTimeoutOrNull(MAX_LOAD_WAIT_MS) { job?.join() } }
    return synchronized(lock) { tryAcquire(requestedModel) }
      ?: refused(503, "The embedding model is still loading. Retry shortly.", LOADING_RETRY_SECONDS)
  }

  /** Returns null if the model must load first. */
  private fun tryAcquire(requestedModel: String?): EmbeddingModelAccess? {
    val model = loaded
    // Without the check, a request for another model would load this one for nothing.
    (model ?: idle?.second)?.let { selectByName(it, requestedModel, neighborName = ServerMetrics.activeModelName.value) as? ModelSelection.Error }
      ?.let { return EmbeddingModelAccess.Refused(it) }
    if (model != null) {
      activeRequests++
      idleTimer?.cancel()
      val isReleased = AtomicBoolean()
      return EmbeddingModelAccess.Ready(model, isMainModel = false) {
        if (isReleased.compareAndSet(false, true)) release()
      }
    }
    return when (val state = ServerMetrics.secondaryModel.value) {
      SecondaryModelState.None -> EmbeddingModelAccess.Refused(noEmbeddingModelError())
      is SecondaryModelState.Waiting ->
        refused(503, "The embedding model loads after the chat model. Retry shortly.", LOADING_RETRY_SECONDS)
      is SecondaryModelState.Failed ->
        if (nextAutoStartAtMs?.let { SystemClock.elapsedRealtime() >= it } == true) null
        else refused(
          503,
          "The embedding model '${state.modelName}' is not loaded. The Status screen of OlliteRT shows the reason and can load it again.",
        )
      is SecondaryModelState.Loading -> null
      is SecondaryModelState.Running ->
        if (SystemClock.elapsedRealtime() >= nextReloadAtMs) null
        else refused(503, "The embedding model could not load again after its idle time. The Logs screen of OlliteRT shows the reason.", RELOAD_RETRY_SECONDS)
    }
  }

  private fun release() = synchronized(lock) {
    activeRequests--
    resetKeepAliveTimer()
  }

  private fun refused(statusCode: Int, message: String, retryAfterSeconds: Int? = null) =
    EmbeddingModelAccess.Refused(ModelSelection.Error(statusCode, message, retryAfterSeconds))

  /** The caller holds [lock] and sets the next state. */
  private fun clear() {
    generation++
    nextReloadAtMs = 0
    nextAutoStartAtMs = null
    waiting = null
    idleTimer?.cancel()
    val job = loadJob?.takeIf { it.isActive }
    // Ends only the waiting before the load. The runtime cannot stop, and the job then drops its result.
    job?.cancel()
    val model = loaded
    loadJob = null
    loaded = null
    idle = null
    if (model != null) addEvent("Unloading model: ${model.name}", model.name)
    if (job != null || model != null) enqueueUnload(model, job)
  }

  /** In the common queue, so that the next model loads only after the memory is free. */
  private fun enqueueUnload(model: Model?, job: Job? = null) =
    ServerCleanupCoordinator.enqueueCleanup("OlliteRT-SecondaryModelCleanup") {
      runBlocking { job?.join() }
      model?.let(runtime::unload)
    }

  /** The caller holds [lock]. */
  private fun startReload(): Job? {
    val failed = ServerMetrics.secondaryModel.value as? SecondaryModelState.Failed
    if (failed != null) return startLoad(failed.modelName, isAutoStart = true)
    val (_, model) = idle ?: return null
    addEvent("Auto-reloading model: ${model.name} (keep_alive wake-up)", model.name)
    return startLoad(model.name)
  }

  /**
   * The caller holds [lock].
   *
   * @param isAutoStart Nobody can answer a question at an auto start. If Android closes the app
   *   because of too little RAM, the server stays off, so the chat model then runs alone.
   */
  private fun startLoad(modelName: String, isAutoStart: Boolean = false): Job {
    val ownGeneration = generation
    nextAutoStartAtMs = null
    waiting = null
    val startMs = SystemClock.elapsedRealtime()
    // Read before the job starts: a later cleanup waits for the job.
    val previousCleanup = ServerCleanupCoordinator.lastCleanup()
    ServerMetrics.setSecondaryModel(SecondaryModelState.Loading(modelName, idle?.second?.totalBytes ?: 0, startMs, isReload = idle != null))
    val job = scope.launch {
      try {
        loadModel(modelName, ownGeneration, startMs, previousCleanup, isAutoStart)
      } catch (t: Throwable) {
        // Also an OutOfMemoryError, because the chat model can still work.
        onLoadFailed(modelName, ownGeneration, isAutoStart, t)
      }
    }
    loadJob = job
    return job
  }

  private suspend fun loadModel(
    modelName: String,
    ownGeneration: Int,
    startMs: Long,
    previousCleanup: CountDownLatch?,
    isAutoStart: Boolean,
  ) {
    fun isStale() = synchronized(lock) { ownGeneration != generation }
    if (!ServerCleanupCoordinator.awaitCleanup(previousCleanup)) {
      throw AppStateException(context.getString(R.string.error_previous_model_still_unloading))
    }
    val lastUsed = synchronized(lock) { idle?.second }
    val model = runtime.find(modelName, lastUsed)
      ?: throw AppStateException(context.getString(R.string.error_secondary_model_missing))
    if (!model.isEmbedding) throw AppStateException(context.getString(R.string.error_secondary_model_not_embedding))
    if (isAutoStart && !runtime.hasEnoughRam(model)) {
      synchronized(lock) { if (ownGeneration == generation) failForLowRam(modelName) }
      return
    }
    synchronized(lock) {
      if (ownGeneration != generation) return
      ServerMetrics.setSecondaryModel(SecondaryModelState.Loading(model.name, model.totalBytes, startMs, isReload = lastUsed != null))
    }
    if (lastUsed == null) addEvent("Loading model: ${model.name}", model.name)

    val error = runtime.load(model, ::isStale)
    if (error.isNotEmpty()) throw IllegalStateException(context.getString(R.string.error_model_init_failed, error))

    val loadMs = SystemClock.elapsedRealtime() - startMs
    var isPublished = false
    try {
      synchronized(lock) {
        if (ownGeneration != generation) {
          Log.i(TAG, "Another action replaced the secondary model while it loaded")
          return
        }
        runtime.refreshSettings(model)
        val state = SecondaryModelState.Running(
          modelName = model.name,
          sizeBytes = model.totalBytes,
          accelerator = model.loadedAccelerator,
          loadTimeMs = loadMs,
          settings = checkNotNull(model.activeEmbeddingSettings),
          hasUpdate = model.updatable && !model.downloadRefused,
        )
        loaded = model
        isPublished = true
        loadJob = null
        idle = null
        ServerMetrics.setSecondaryModel(state)
        resetKeepAliveTimer()
      }
    } finally {
      if (!isPublished) runtime.unload(model)
    }
    addEvent(
      if (lastUsed == null) "Model ready: ${model.name} (${loadMs}ms)"
      else "Model reloaded: ${model.name} (${loadMs}ms, keep_alive wake-up)",
      model.name,
    )
  }

  private fun onLoadFailed(modelName: String, ownGeneration: Int, isAutoStart: Boolean, error: Throwable) {
    synchronized(lock) {
      if (ownGeneration != generation) return
      Log.e(TAG, "The secondary model '$modelName' did not load", error)
      loadJob = null
      val message = when (error) {
        is ImportedModelRecoveryException -> context.getString(R.string.imported_model_recovery_error)
        else -> error.message?.take(LOG_ERROR_PREVIEW_LONG_CHARS) ?: context.getString(R.string.error_model_init_unknown)
      }
      val idleState = idle?.first
      if (idleState != null) {
        // Memory can be short for only a moment, and nobody is there to load the model again.
        nextReloadAtMs = SystemClock.elapsedRealtime() + RELOAD_RETRY_SECONDS * 1000L
        ServerMetrics.setSecondaryModel(idleState)
      } else {
        if (isAutoStart) retryAutoStartLater()
        ServerMetrics.setSecondaryModel(SecondaryModelState.Failed(modelName, message))
      }
      // Not in the error count: the server keeps running, and the success rate uses it for requests.
      addEvent(if (idleState != null) "Keep-alive reload failed" else "Model load failed", modelName, LogLevel.ERROR, message)
    }
  }

  private fun failForLowRam(modelName: String) {
    Log.noteWithState(TAG, "Secondary model skipped at auto start: not enough free RAM")
    loadJob = null
    retryAutoStartLater()
    ServerMetrics.setSecondaryModel(
      SecondaryModelState.Failed(modelName, context.getString(R.string.error_secondary_model_low_ram), isLowRam = true),
    )
    addEvent(context.getString(R.string.event_secondary_model_low_ram, modelName), modelName, LogLevel.WARNING)
  }

  private fun retryAutoStartLater() {
    nextAutoStartAtMs = SystemClock.elapsedRealtime() + AUTO_START_RETRY_MS
  }

  private fun unloadIdleModel(minutes: Int, timer: Job): Unit = synchronized(lock) {
    val model = loaded
    val state = ServerMetrics.secondaryModel.value as? SecondaryModelState.Running
    // A request can arrive between the end of the time and this lock.
    if (timer !== idleTimer || activeRequests > 0 || model == null || state == null) return
    idleTimer = null
    loaded = null
    val idleState = state.copy(isIdleUnloaded = true)
    idle = idleState to model
    ServerMetrics.setSecondaryModel(idleState)
    enqueueUnload(model)
    addEvent("Model unloaded: ${model.name} (after ${minutes}m idle, keep_alive)", model.name)
  }

  private fun addEvent(message: String, modelName: String, level: LogLevel = LogLevel.INFO, error: String? = null) =
    RequestLogStore.addEvent(message, unsafeDetails = error, level = level, modelName = modelName, category = EventCategory.MODEL)

  private companion object {
    const val TAG = "OlliteRT.SecondaryModel"
    const val LOADING_RETRY_SECONDS = 5
    const val RELOAD_RETRY_SECONDS = 30
    /** Long, because each failure adds an event to the Logs screen. */
    const val AUTO_START_RETRY_MS = 5 * 60_000L
    const val MAX_LOAD_WAIT_MS = 120_000L
  }
}
