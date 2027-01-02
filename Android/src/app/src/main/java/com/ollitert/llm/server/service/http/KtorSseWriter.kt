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

import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import com.ollitert.llm.server.diagnostics.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.Writer

/**
 * [SseWriter] implementation that wraps Ktor's [Writer] from `respondTextWriter`.
 *
 * Ktor sends the status before it gives this [Writer]. So the writer exists before the response:
 * [awaitErrorResponse] tells the caller which response to send, and [open] connects the stream.
 *
 * Writes SSE-formatted text directly to the response stream and flushes after
 * each chunk so the client receives tokens in real time. If writing fails
 * (client disconnected), [isCancelled] is set so the inference loop can stop
 * generating tokens.
 */
class KtorSseWriterImpl(
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SseWriter {
  @Volatile
  override var isCancelled: Boolean = false
    private set

  @Volatile private var disconnectAction: (() -> Unit)? = null

  /** Null for a stream. */
  private val errorResponse = CompletableDeferred<HttpResponse.Json?>()

  /** Null when nothing can be written, because the client left or got an error response. */
  private val connection = CompletableDeferred<Writer?>()

  override val isStarted: Boolean get() = errorResponse.isCompleted

  override suspend fun start() {
    errorResponse.complete(null)
  }

  override suspend fun respondInstead(response: HttpResponse.Json) {
    if (!errorResponse.complete(response)) {
      Log.w(TAG, "An error response came after the start of its stream: ${response.statusCode}")
      return
    }
    connection.complete(null)
  }

  /** Waits for the decision about the response. Throws the error of a stream that failed before it. */
  suspend fun awaitErrorResponse(): HttpResponse.Json? = errorResponse.await()

  fun open(writer: Writer) {
    connection.complete(writer)
  }

  /** The stream ended, also when it never wrote anything. */
  fun ended(failure: Throwable?) {
    if (failure == null) errorResponse.complete(null) else errorResponse.completeExceptionally(failure)
  }

  override fun onClientDisconnected(action: () -> Unit) {
    disconnectAction = action
    if (isCancelled) action()
  }

  fun clientDisconnected() {
    isCancelled = true
    connection.complete(null)
    disconnectAction?.invoke()
  }

  // Serializes SSE frame writes without blocking the caller coroutine's thread.
  // The streaming heartbeat coroutine can emit ping events concurrently with token
  // deltas from the consume loop — without this mutex two coroutines could
  // interleave partial frames on the shared Writer.
  private val writeMutex = Mutex()

  override suspend fun emit(text: String) {
    start()
    val writer = connection.await() ?: return
    writeMutex.withLock {
      withContext(ioDispatcher) {
        try {
          writer.write(text)
          writer.flush()
        } catch (e: IOException) {
          Log.d(TAG, "SSE write failed (client disconnect): ${e.javaClass.simpleName}")
          clientDisconnected()
        } catch (e: Exception) {
          if (e is CancellationException) throw e
          Log.w(TAG, "SSE write failed (unexpected)", e)
          clientDisconnected()
        }
      }
    }
  }

  override suspend fun finish() {
    // No-op — Ktor closes the writer when the respondTextWriter block completes
  }

  private companion object {
    private const val TAG = "OlliteRT.SSE"
  }
}
