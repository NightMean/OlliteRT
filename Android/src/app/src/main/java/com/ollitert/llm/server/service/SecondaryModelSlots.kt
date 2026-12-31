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
import com.ollitert.llm.server.data.model.ModelType
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex

/** One [SecondaryModelSlot] for each type that can run next to the main model. A chat model is always the main model. */
internal class SecondaryModelSlots(
  context: Context,
  runtime: SecondaryModelRuntime,
  scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
  private val loadTurn = Mutex()
  private val slots = (ModelType.entries - ModelType.CHAT).associateWith { SecondaryModelSlot(context, it, runtime, scope, loadTurn) }

  operator fun get(type: ModelType): SecondaryModelSlot =
    requireNotNull(slots[type]) { "A model of the type $type cannot run next to the main model" }

  /** Call before each load of a main model, see [SecondaryModelSlot.retryAfterMainModel]. */
  fun retryAfterMainModel(mainModelName: String) = slots.values.forEach { it.retryAfterMainModel(mainModelName) }

  /** Release the old engine before the new one needs its RAM. The load must wait for this cleanup. */
  fun prepareForMainModel(mainType: ModelType): CountDownLatch? {
    slots[mainType]?.unload()
    return ServerCleanupCoordinator.lastCleanup()
  }

  /** A request for another model of the same type can arrive while the main model loads. */
  fun onMainModelLoaded(mainType: ModelType) {
    slots[mainType]?.unload()
    slots.values.forEach { it.loadWaitingModel() }
  }

  fun resetKeepAliveTimers() = slots.values.forEach { it.resetKeepAliveTimer() }

  fun close() = slots.values.forEach { it.close() }
}
