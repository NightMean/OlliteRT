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
import com.ollitert.llm.server.common.SecondaryModels
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.activeName
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.type

/** The models that the server runs now: a main model, and maybe models of other types next to it. */
@Immutable
data class RunningModels(
  val status: ServerStatus = ServerStatus.STOPPED,
  val mainName: String? = null,
  val mainType: ModelType = ModelType.CHAT,
  val lastError: String? = null,
  val secondary: SecondaryModels = SecondaryModels(),
) {
  val isServerActive get() = status == ServerStatus.RUNNING || status == ServerStatus.LOADING
  /** The secondary models keep running after the main model has failed. */
  val usesMemory get() = isServerActive || secondary.activeNames.isNotEmpty()
  val isLoading
    get() = status == ServerStatus.LOADING ||
      secondary.states.values.any { it is SecondaryModelState.Loading || it is SecondaryModelState.Waiting }

  fun isMain(model: Model) = model.name.equals(mainName, ignoreCase = true)

  /** True if the model runs or will run next to the main model. */
  fun isSecondary(model: Model) = model.name == secondary[model.type].activeName

  /** Also after a failed load, when a new start uses the changed values. */
  fun uses(model: Model) = (status != ServerStatus.STOPPED && isMain(model)) || isSecondary(model)

  fun isInUse(model: Model) = (isServerActive && isMain(model)) || isSecondary(model)

  /** The models that run next to this one if it runs. */
  fun neighborsOf(model: Model): List<String> = listOfNotNull(mainName) + secondary.activeNames - model.name
}

/** The names of the models that run after a start of a model: the ones that stay next to it, and one that it replaces. */
internal data class Neighbors(val kept: List<String>, val freed: String? = null)

/** Null if the model will run alone. Then only the size of the model counts. */
internal fun neighborsAfterStart(model: Model, running: RunningModels, add: Boolean): Neighbors? {
  val main = running.mainName.takeIf { running.status == ServerStatus.RUNNING }
  // Only one model of each type can run. The others keep running, also after the main model has failed.
  val replaced = running.secondary[model.type].activeName
  val others = running.secondary.activeNames - listOfNotNull(replaced).toSet()
  val neighbors = when (modelCardState(model, running)) {
    is ModelCardState.SwitchOrAdd -> if (add) Neighbors(listOfNotNull(main) + others) else Neighbors(others, freed = main)
    is ModelCardState.ReplaceSecond -> Neighbors(listOfNotNull(main) + others, freed = replaced)
    ModelCardState.Start -> Neighbors(others, freed = main ?: replaced)
    else -> return null
  }
  return neighbors.takeIf { it.kept.isNotEmpty() }
}

/** What the user can do with a downloaded model. Names are the names of other models that this changes. */
internal sealed interface ModelCardState {
  /** Starts the server, or replaces the main model by a model of the same type. */
  data object Start : ModelCardState

  data object Loading : ModelCardState

  data object LoadingSecondary : ModelCardState

  data class StopServer(val alsoStops: List<String>) : ModelCardState

  data class StopSecondary(val keepsRunning: String?) : ModelCardState

  /** The model can replace the main model, or run together with it. */
  data class SwitchOrAdd(val runs: String) : ModelCardState

  data class ReplaceSecond(val stops: String) : ModelCardState
}

internal fun modelCardState(model: Model, running: RunningModels): ModelCardState {
  val main = running.mainName.takeIf { running.status == ServerStatus.RUNNING }
  val ofSameType = running.secondary[model.type]
  return when {
    running.isMain(model) && running.status == ServerStatus.LOADING -> ModelCardState.Loading
    running.isMain(model) && main != null -> ModelCardState.StopServer(alsoStops = running.secondary.activeNames)
    running.isSecondary(model) ->
      if (ofSameType is SecondaryModelState.Running) ModelCardState.StopSecondary(keepsRunning = main) else ModelCardState.LoadingSecondary
    main == null || model.type == running.mainType -> ModelCardState.Start
    else -> ofSameType.activeName?.let(ModelCardState::ReplaceSecond) ?: ModelCardState.SwitchOrAdd(main)
  }
}
