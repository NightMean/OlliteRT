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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

internal const val MAX_IN_FLIGHT_INFERENCE_REQUESTS = 2
internal const val MAX_IN_FLIGHT_CONTROL_REQUESTS = 1

/** Control requests are short, so two at the same time must both work. */
internal const val CONTROL_REQUEST_WAIT_MS = 5_000L

/**
 * For requests that do not chat. Apps such as Open WebUI send the parts of a document, or the
 * sentences to speak, in many requests at the same time and give up after the first refusal.
 * The wait ends before the usual ten minutes of the OpenAI libraries.
 */
internal const val NON_CHAT_REQUEST_WAIT_MS = 300_000L
internal const val REQUEST_BODY_READ_TIMEOUT_MS = 120_000L

/** Bounds request bodies held during parsing, queueing, inference and streaming. */
internal class RequestBodyAdmission(private val maxRequests: Int = MAX_IN_FLIGHT_INFERENCE_REQUESTS) {
  private val permits = Semaphore(maxRequests)
  @Volatile private var isDraining = false

  fun tryAcquire(): AutoCloseable? {
    if (!permits.tryAcquire()) return null
    return permit()
  }

  /** Waits for a free place. The requests get it in the order in which they came. */
  suspend fun acquire(timeoutMs: Long): AutoCloseable? {
    // The timeout can also come after the permit was taken, so its result is not used.
    var acquired = false
    try {
      withTimeoutOrNull(timeoutMs) {
        permits.acquire()
        acquired = true
      }
    } catch (e: CancellationException) {
      // The client can also leave between the permit and the return of this function.
      if (acquired) permits.release()
      throw e
    }
    if (!acquired) return null
    // Requests that already waited are before [drain] in the queue.
    if (isDraining) {
      permits.release()
      return null
    }
    return permit()
  }

  /**
   * Takes all places before the server stops. New requests are refused, and the requests that
   * were just cancelled get up to [timeoutMs] to send their error answer. Returns true if all did.
   */
  suspend fun drain(timeoutMs: Long): Boolean {
    isDraining = true
    return withTimeoutOrNull(timeoutMs) {
      repeat(maxRequests) { permits.acquire() }
      true
    } ?: false
  }

  private fun permit(): AutoCloseable {
    val released = AtomicBoolean(false)
    return AutoCloseable {
      if (released.compareAndSet(false, true)) permits.release()
    }
  }
}
