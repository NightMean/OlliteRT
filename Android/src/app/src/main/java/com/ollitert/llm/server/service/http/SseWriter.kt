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

interface SseWriter {
  val isCancelled: Boolean

  /** True when the response has its status. A later error can only go into the stream. */
  val isStarted: Boolean

  /** Sends the status 200 now. Without this call, the first [emit] sends it. */
  suspend fun start()

  /** Sends [response] in place of the stream. Possible only until [isStarted]. */
  suspend fun respondInstead(response: HttpResponse.Json)

  /** Calls [action] when the client closes the connection, also while nothing is written. */
  fun onClientDisconnected(action: () -> Unit) {}

  suspend fun emit(text: String)
  suspend fun finish()
}
