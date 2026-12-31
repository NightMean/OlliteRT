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

package com.ollitert.llm.server.service.inference

import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.service.SecondaryModelSlot

private const val RECOVERY_RETRY_SECONDS = 5

/** The answer to the question which model turns the texts of a request into vectors. */
internal sealed interface EmbeddingModelAccess {
  /** The model stays loaded until [close]. */
  class Ready(
    val model: Model,
    /** False if the model runs next to a chat model. */
    val isMainModel: Boolean,
    private val release: () -> Unit,
  ) : EmbeddingModelAccess, AutoCloseable {
    override fun close() = release()
  }

  class Refused(val error: ModelLifecycle.ModelSelection.Error) : EmbeddingModelAccess
}

/** Waits for a model that loads, so not for the main thread. An embedding model as main model runs alone. */
internal fun acquireEmbeddingModel(
  modelLifecycle: ModelLifecycle,
  secondaryModel: SecondaryModelSlot,
  requestedModel: String?,
): EmbeddingModelAccess {
  val hasSecondaryModel = ServerMetrics.secondaryModel.value != SecondaryModelState.None
  return if (hasSecondaryModel && modelLifecycle.currentModel?.isEmbedding != true) secondaryModel.acquire(requestedModel)
  else modelLifecycle.acquireEmbeddingModel(requestedModel)
}

/** Waits for the model if it must load again after its idle time. */
internal fun ModelLifecycle.acquireEmbeddingModel(requestedModel: String?): EmbeddingModelAccess {
  // Before the admission, which would keep the chat model awake.
  if (currentModel?.isEmbedding == false) return EmbeddingModelAccess.Refused(noEmbeddingModelError())
  val admission = tryAcquireRequestAdmission() ?: return EmbeddingModelAccess.Refused(
    ModelLifecycle.ModelSelection.Error(503, MODEL_RECOVERY_IN_PROGRESS_MESSAGE, RECOVERY_RETRY_SECONDS),
  )
  var isReady = false
  try {
    return when (val selection = selectEmbeddingModel(requestedModel)) {
      is ModelLifecycle.ModelSelection.Error -> EmbeddingModelAccess.Refused(selection)
      is ModelLifecycle.ModelSelection.Ok -> {
        ServerMetrics.onInferenceStarted()
        isReady = true
        EmbeddingModelAccess.Ready(selection.model, isMainModel = true) {
          ServerMetrics.onInferenceCompleted()
          admission.close()
        }
      }
    }
  } finally {
    if (!isReady) admission.close()
  }
}

internal fun noEmbeddingModelError() = ModelLifecycle.ModelSelection.Error(
  400,
  "No embedding model is running. Start one on the Models screen of OlliteRT.",
)
