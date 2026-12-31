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

package com.ollitert.llm.server.ui.modelmanager

import androidx.compose.runtime.Immutable
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.activeName
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isEmbedding

/** The models that the server runs now: a main model, and maybe an embedding model next to a chat model. */
@Immutable
data class RunningModels(
  val status: ServerStatus = ServerStatus.STOPPED,
  val mainName: String? = null,
  val isMainEmbedding: Boolean = false,
  val lastError: String? = null,
  val second: SecondaryModelState = SecondaryModelState.None,
) {
  val isServerActive get() = status == ServerStatus.RUNNING || status == ServerStatus.LOADING
  /** The secondary model keeps running after the main model has failed. */
  val usesMemory get() = isServerActive || second.activeName != null
  val isLoading
    get() = status == ServerStatus.LOADING || second is SecondaryModelState.Loading || second is SecondaryModelState.Waiting

  fun isMain(model: Model) = model.name.equals(mainName, ignoreCase = true)

  /** Also after a failed load, when a new start uses the changed values. */
  fun uses(model: Model) = (status != ServerStatus.STOPPED && isMain(model)) || model.name == second.activeName

  fun isInUse(model: Model) = (isServerActive && isMain(model)) || model.name == second.activeName
}

/** The names of the models that run after a start of a model: one that stays next to it, and one that it replaces. */
internal data class Neighbors(val kept: String, val freed: String? = null)

/** Null if the model will run alone. Then only the size of the model counts. */
internal fun neighborsAfterStart(model: Model, running: RunningModels, add: Boolean): Neighbors? {
  val main = running.mainName.takeIf { running.status == ServerStatus.RUNNING }
  val second = running.second.activeName
  return when (modelCardState(model, running)) {
    is ModelCardState.SwitchOrAdd -> main?.takeIf { add }?.let { Neighbors(kept = it) }
    is ModelCardState.ReplaceSecond -> main?.let { Neighbors(kept = it, freed = second) }
    // The secondary model keeps running after the main model has failed. An embedding model starts alone.
    ModelCardState.Start -> second?.takeUnless { model.isEmbedding }?.let { Neighbors(kept = it, freed = main) }
    else -> null
  }
}

/** What the user can do with a downloaded model. Names are the names of other models that this changes. */
internal sealed interface ModelCardState {
  /** Starts the server, or replaces the main model by a model of the same kind. */
  data object Start : ModelCardState

  data object Loading : ModelCardState

  data object LoadingSecondary : ModelCardState

  data class StopServer(val alsoStops: String?) : ModelCardState

  data class StopSecondary(val keepsRunning: String?) : ModelCardState

  /** The model can replace the main model, or run together with it. */
  data class SwitchOrAdd(val runs: String) : ModelCardState

  data class ReplaceSecond(val stops: String) : ModelCardState
}

internal fun modelCardState(model: Model, running: RunningModels): ModelCardState {
  val main = running.mainName.takeIf { running.status == ServerStatus.RUNNING }
  val second = running.second
  return when {
    running.isMain(model) && running.status == ServerStatus.LOADING -> ModelCardState.Loading
    running.isMain(model) && main != null -> ModelCardState.StopServer(alsoStops = second.activeName)
    second.activeName == model.name ->
      if (second is SecondaryModelState.Running) ModelCardState.StopSecondary(keepsRunning = main) else ModelCardState.LoadingSecondary
    main == null || model.isEmbedding == running.isMainEmbedding -> ModelCardState.Start
    else -> second.activeName?.let(ModelCardState::ReplaceSecond) ?: ModelCardState.SwitchOrAdd(main)
  }
}
