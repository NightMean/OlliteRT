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

package com.ollitert.llm.server.common

/** State of the embedding model that runs next to the main model of the server. */
sealed interface SecondModelState {
  data object None : SecondModelState

  /** Loads as soon as the main model runs. */
  data class Waiting(val modelName: String, val isAutoStart: Boolean = false) : SecondModelState

  data class Loading(
    val modelName: String,
    val sizeBytes: Long = 0,
    /** [android.os.SystemClock.elapsedRealtime] at the start, or 0 if unknown. */
    val startedAtElapsedMs: Long = 0,
    /** A request wakes the model after its idle time and waits for it. */
    val isReload: Boolean = false,
  ) : SecondModelState

  data class Running(
    val modelName: String,
    val sizeBytes: Long = 0,
    val accelerator: String? = null,
    val loadTimeMs: Long = 0,
    /** Keep Alive freed its memory. The next request loads it again. */
    val isIdleUnloaded: Boolean = false,
    val settings: EmbeddingSettings = EmbeddingSettings(),
    val hasUpdate: Boolean = false,
  ) : SecondModelState

  /** The main model keeps running. */
  data class Failed(val modelName: String, val message: String, val isLowRam: Boolean = false) : SecondModelState
}

/** The sizes that a loaded embedding model uses. Null means that the size is not known. */
data class EmbeddingSettings(
  val vectorSize: Int? = null,
  /** The longest input in tokens. */
  val maxTokens: Int? = null,
)

/** Embedding requests since the server started. The common counters include them too. */
data class EmbeddingMetrics(
  val requests: Long = 0,
  val tokensIn: Long = 0,
  val lastMs: Long = 0,
  val totalMs: Long = 0,
) {
  val avgMs: Long get() = if (requests > 0) totalMs / requests else 0
}

/** The second model if it can answer a request, also if the request must wait for a new load. */
val SecondModelState.availableName: String?
  get() = when (this) {
    is SecondModelState.Running -> modelName
    is SecondModelState.Loading -> modelName.takeIf { isReload }
    is SecondModelState.Waiting, is SecondModelState.Failed, SecondModelState.None -> null
  }

/** The second model that runs or will run, or null. */
val SecondModelState.activeName: String?
  get() = when (this) {
    is SecondModelState.Waiting -> modelName
    is SecondModelState.Loading -> modelName
    is SecondModelState.Running -> modelName
    is SecondModelState.Failed, SecondModelState.None -> null
  }
