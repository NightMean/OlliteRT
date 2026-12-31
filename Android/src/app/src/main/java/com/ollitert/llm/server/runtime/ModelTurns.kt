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

package com.ollitert.llm.server.runtime

import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.recordHang
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A loaded model that is not a chat model. A chat model is an [LlmModelInstance]. */
interface NonChatModelInstance : AutoCloseable

/** The model was unloaded while the request waited. */
internal class ModelClosedException : IllegalStateException("The model was unloaded")

/** The runtime needs too long. If it cannot be stopped, the model is blocked until it returns. */
internal class ModelTimeoutException : IllegalStateException("The model did not answer in time")

/**
 * Lets requests use a loaded model one after the other, because the runtime of a model that is not a
 * chat model works on one thing at a time.
 *
 * @param kind the kind of model in the diagnostic log, such as "embedding"
 */
internal class ModelTurns(private val kind: String, private val closeRuntime: () -> Unit) : AutoCloseable {
  private val turn = Mutex()

  /** Not the scope of a request: the runtime goes on after the client left, and keeps its turn. */
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  @Volatile private var isClosed = false
  @Volatile private var timedOutWork: Deferred<*>? = null

  init {
    openCount.incrementAndGet()
  }

  /** When a turn started or ended, or when its work last asked if it must stop. From [System.nanoTime]. */
  @Volatile private var lastProgressAtNs = System.nanoTime()

  /** The current work can set this while it loads a part of the model, which shows no progress. */
  @Volatile var isLoading = false

  /**
   * @param timeoutMs how long the model can work without progress, for this request or for one before
   *   it. A long text or recording needs more time than that, but it shows progress. While
   *   [isLoading], the limit is at least [LOAD_TIMEOUT_MS]
   * @param stopWaitMs how long to wait for [work] after the timeout, if it checks `isStopped`
   * @param work gets a function that tells if it must stop: nobody waits for the result any more, or
   *   the model closes. The result is then lost
   */
  suspend fun <T : Any> take(timeoutMs: Long, stopWaitMs: Long = 0, work: (isStopped: () -> Boolean) -> T): T {
    if (timedOutWork?.isActive == true) throw ModelTimeoutException()
    var started: Deferred<T>? = null
    val isAbandoned = AtomicBoolean()
    try {
      withProgressTimeoutOrNull(timeoutMs) {
        turn.lock()
        scope.async {
          try {
            showProgress()
            if (isClosed) throw ModelClosedException()
            var wasStopped = false
            val result = work {
              showProgress()
              (isAbandoned.get() || isClosed).also { if (it) wasStopped = true }
            }
            if (wasStopped) throw ModelClosedException()
            result
          } finally {
            isLoading = false
            showProgress()
            turn.unlock()
          }
        }.also { started = it }.await()
      }?.let { return it }
    } finally {
      isAbandoned.set(true)
    }
    started?.let { work ->
      withTimeoutOrNull(stopWaitMs) { work.join() }
      if (!work.isActive) return@let
      timedOutWork = work
      recordHang("$kind-timeout", "The $kind model showed no progress for ${limitOf(timeoutMs)} ms")
    }
    throw ModelTimeoutException()
  }

  private fun limitOf(timeoutMs: Long) = if (isLoading) timeoutMs.coerceAtLeast(LOAD_TIMEOUT_MS) else timeoutMs

  private fun showProgress() {
    lastProgressAtNs = System.nanoTime()
  }

  private suspend fun <T : Any> withProgressTimeoutOrNull(timeoutMs: Long, block: suspend () -> T): T? = coroutineScope {
    val startNs = System.nanoTime()
    // At once, so that the requests get their turns in the order in which they came.
    val result = async(start = CoroutineStart.UNDISPATCHED) { block() }
    while (!result.isCompleted) {
      // The time before this request does not count.
      val idleMs = (System.nanoTime() - startNs).coerceAtMost(System.nanoTime() - lastProgressAtNs) / 1_000_000
      val limitMs = limitOf(timeoutMs)
      if (idleMs >= limitMs) {
        result.cancel()
        return@coroutineScope null
      }
      withTimeoutOrNull(limitMs - idleMs) { result.join() }
    }
    result.await()
  }

  /** Waits for the work of the runtime. Not for the main thread. */
  override fun close() {
    if (isClosed) return
    isClosed = true
    // A timeout can discard the result even after lock() has returned.
    var hasTurn = false
    runBlocking {
      withTimeoutOrNull(STOP_TIMEOUT_MS) {
        turn.lock()
        hasTurn = true
      }
    }
    if (!hasTurn) {
      // The runtime would wait for the same work, and then no other model could load.
      Log.e(TAG, "The $kind model does not stop. Its memory stays in use until its work ends")
      scope.launch {
        turn.lock()
        try {
          closeAndUnlock()
        } catch (e: Exception) {
          // The caller that handles a synchronous close has already returned.
          Log.e(TAG, "Failed to close the $kind model after its work ended", e)
        }
      }
      return
    }
    closeAndUnlock()
  }

  private fun closeAndUnlock() {
    try {
      closeRuntime()
    } finally {
      openCount.decrementAndGet()
      turn.unlock()
    }
  }

  companion object {
    private const val TAG = "OlliteRT.ModelTurns"
    private const val STOP_TIMEOUT_MS = 60_000L
    private const val LOAD_TIMEOUT_MS = 120_000L
    private val openCount = AtomicInteger()

    /** Whether the runtime can have text of a request although no chat model is loaded. */
    val isAnyOpen: Boolean get() = openCount.get() > 0
  }
}
