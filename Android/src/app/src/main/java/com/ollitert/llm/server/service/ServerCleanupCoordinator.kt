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

import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.data.prefs.CLEANUP_AWAIT_TIMEOUT_SECONDS
import com.ollitert.llm.server.data.storage.ModelDownloadLocks
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val TAG = "OlliteRT.Service"

/**
 * Coordinates native LiteRT engine cleanup synchronization across service lifecycles.
 */
internal object ServerCleanupCoordinator {

  /**
   * The runtime can crash the app if an engine is closed while it still works. A slow phone
   * can need more than 15 seconds to stop. The limit is for a runtime that never returns.
   */
  const val NATIVE_WORK_STOP_TIMEOUT_MS = 60_000L

  /**
   * Latch that the background cleanup thread in onDestroy signals when native memory is released.
   * The next service instance's model load thread waits on this before initializing to avoid
   * racing with the old instance's Engine/Conversation cleanup.
   *
   * Uses AtomicReference instead of @Volatile to avoid race conditions where the latch is
   * nulled out between the new instance's read and wait. The latch is never nulled — once
   * counted down, it stays counted-down and await() returns immediately.
   */
  val cleanupLatch get() = ModelDownloadLocks.cleanupLatch

  /** Runs [cleanup] on its own thread after all cleanups before it. */
  fun enqueueCleanup(threadName: String, cleanup: () -> Unit) {
    lateinit var predecessor: CountDownLatch
    val next = CountDownLatch(1)
    while (true) {
      val current = cleanupLatch.get()
      if (cleanupLatch.compareAndSet(current, next)) {
        predecessor = current ?: CountDownLatch(0)
        break
      }
    }
    Thread({
      var wasInterrupted = false
      try {
        while (predecessor.count > 0) {
          try {
            predecessor.await()
          } catch (_: InterruptedException) {
            wasInterrupted = true
          }
        }
        cleanup()
      } finally {
        if (wasInterrupted) Thread.currentThread().interrupt()
        next.countDown()
      }
    }, threadName).start()
  }

  /** Default cleanup-await timeout supplier; configured by [ServerService] to read live user prefs. */
  @Volatile
  private var awaitTimeoutMsProvider: () -> Long = { CLEANUP_AWAIT_TIMEOUT_SECONDS * 1_000L }

  /** Configures how [awaitCleanup] resolves its wait limit when no explicit [timeoutMs] is passed. */
  fun configureAwaitTimeoutMs(provider: () -> Long) {
    awaitTimeoutMsProvider = provider
  }

  /** Restores the default cleanup-await timeout supplier (for tests). */
  internal fun resetAwaitTimeoutMsProvider() {
    awaitTimeoutMsProvider = { CLEANUP_AWAIT_TIMEOUT_SECONDS * 1_000L }
  }

  /** The last queued native cleanup. A new load must wait for it. */
  fun lastCleanup(): CountDownLatch? = cleanupLatch.get()

  /**
   * Waits until [cleanup] and all cleanups before it have finished, bounded by [timeoutMs].
   * A cleanup that is queued after a load job was replaced waits for that job, so the job must
   * not wait for it. Read [lastCleanup] before the job starts, or on the main thread after a check
   * that the job is still the current one.
   *
   * @return `true` if cleanup completed within [timeoutMs] (or was already finished), `false` if
   *   the wait timed out before cleanup finished. The old model can still be in memory then, so
   *   the caller must not load another one.
   */
  fun awaitCleanup(
    cleanup: CountDownLatch?,
    timeoutMs: Long = awaitTimeoutMsProvider(),
  ): Boolean {
    if (cleanup == null || cleanup.count == 0L) return true
    val effectiveTimeoutMs = timeoutMs.coerceAtLeast(0L)
    Log.i(TAG, "Waiting up to ${effectiveTimeoutMs}ms for previous model cleanup to finish...")
    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMs)
    var wasInterrupted = false
    var completed = false
    while (cleanup.count > 0) {
      val remainingNs = deadlineNs - System.nanoTime()
      if (remainingNs <= 0L) break
      try {
        if (cleanup.await(remainingNs, TimeUnit.NANOSECONDS)) {
          completed = true
          break
        }
      } catch (_: InterruptedException) {
        wasInterrupted = true
      }
    }
    if (wasInterrupted) Thread.currentThread().interrupt()
    if (!completed && cleanup.count == 0L) completed = true
    if (completed) {
      Log.i(TAG, "Previous cleanup finished, proceeding with model load")
    } else {
      Log.w(TAG, "Previous model cleanup did not finish within ${effectiveTimeoutMs}ms")
    }
    return completed
  }

  /**
   * Shared teardown sequence for service destruction and reload: collect the
   * loaded/cached models, clear lifecycle
   * references, and enqueue a chained background cleanup that waits for idle
   * cleanup, the in-flight load job, and executor termination before closing
   * native engines. Previously duplicated in `ServerService.onDestroy` and
   * `ServerReloadCoordinator.executeReloadCleanup` — and already drifted in
   * cancelAllPending ordering — so both paths now share this single sequence.
   *
   * @param source label used in thread name / diagnostics.
   */
  fun collectAndEnqueueModelCleanup(
    modelLifecycle: com.ollitert.llm.server.service.inference.ModelLifecycle,
    loadJob: kotlinx.coroutines.Job?,
    inferenceExecutor: java.util.concurrent.ExecutorService?,
    source: String,
  ) {
    val modelsToCleanUp = modelLifecycle.takeModelsForCleanup()
    if (
      loadJob != null || inferenceExecutor != null || modelsToCleanUp.isNotEmpty() ||
      modelLifecycle.hasActiveIdleCleanup() || modelLifecycle.hasActiveIdleReload()
    ) {
      enqueueCleanup("OlliteRT-$source") {
        modelLifecycle.awaitIdleCleanup()
        modelLifecycle.awaitIdleReload()
        loadJob?.let { job -> kotlinx.coroutines.runBlocking { job.join() } }
        if (inferenceExecutor?.awaitTermination(NATIVE_WORK_STOP_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) == false) {
          Log.w(TAG, "Inference executor did not terminate during $source")
        }
        for (model in modelsToCleanUp) {
          com.ollitert.llm.server.runtime.ServerLlmModelHelper.safeCleanup(model)
        }
        System.gc()
      }
    }
  }
}
