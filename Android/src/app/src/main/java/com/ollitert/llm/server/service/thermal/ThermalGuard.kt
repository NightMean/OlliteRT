/*
 * Copyright 2026 OlliteRT contributors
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

package com.ollitert.llm.server.service.thermal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** One gate shared by the server, its replacement pipelines and the Status screen. */
@Singleton
class ThermalGuard @Inject constructor() {
  private val current = MutableStateFlow<ThermalSnapshot?>(null)
  internal val state = current.asStateFlow()
  private val requests = mutableMapOf<Any, (ThermalSnapshot) -> Unit>()

  // Admission and a change to paused must be ordered. Never run callbacks under this lock.
  internal fun update(snapshot: ThermalSnapshot?) {
    val cancel = synchronized(requests) {
      current.value = snapshot
      if (snapshot?.pause == null) return
      requests.values.toList().also { requests.clear() }
    }
    val paused = checkNotNull(snapshot)
    cancel.forEach { it(paused) }
  }

  // Also register while disabled, so enabling protection can stop an existing generation.
  // Return the reason under the same lock. The phone may recover before the caller replies.
  internal fun admit(owner: Any, onHeat: (ThermalSnapshot) -> Unit): ThermalSnapshot? =
    synchronized(requests) {
      val snapshot = state.value
      if (snapshot?.pause != null) return snapshot
      requests[owner] = onHeat
      null
    }

  internal fun release(owner: Any) {
    synchronized(requests) { requests.remove(owner) }
  }
}
