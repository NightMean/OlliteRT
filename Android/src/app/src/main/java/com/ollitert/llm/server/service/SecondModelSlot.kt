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
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SecondModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.Log

/**
 * Holds the embedding model that runs next to the main model. It lives as long as the service, so
 * a change of the main model does not unload it.
 */
internal class SecondModelSlot(private val context: Context) {
  private var isClosed = false

  /** Replaces a model that is already in the slot. A failure must not stop the main model. */
  @Synchronized
  fun load(modelName: String) {
    if (isClosed) return
    unload()
    // The app has no runtime for embedding models yet.
    fail(modelName, context.getString(R.string.error_embedding_not_supported))
  }

  /** Two models must not load at the same time, because this can use all the memory of the phone. */
  @Synchronized
  fun loadAfterMainModel(modelName: String) {
    if (isClosed) return
    unload()
    ServerMetrics.setSecondModel(SecondModelState.Waiting(modelName))
  }

  @Synchronized
  fun unload() {
    if (!isClosed) ServerMetrics.setSecondModel(SecondModelState.None)
  }

  /** The start of the server can still run on another thread while the service stops. */
  @Synchronized
  fun close() {
    unload()
    isClosed = true
  }

  private fun fail(modelName: String, message: String) {
    Log.e(TAG, "Second model: $message")
    ServerMetrics.setSecondModel(SecondModelState.Failed(modelName, message))
    // Not in the error count: the server keeps running, and the success rate uses it for requests.
    RequestLogStore.addEvent(message, level = LogLevel.ERROR, modelName = modelName, category = EventCategory.MODEL)
  }

  private companion object {
    const val TAG = "OlliteRT.SecondModel"
  }
}
