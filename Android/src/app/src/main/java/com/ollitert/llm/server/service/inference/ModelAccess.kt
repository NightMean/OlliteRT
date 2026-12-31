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
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.service.SecondaryModelSlots

private const val RECOVERY_RETRY_SECONDS = 5

/** The answer to the question which model works on a request that is not for a chat model. */
internal sealed interface ModelAccess {
  /** The model stays loaded until [close]. */
  class Ready(
    val model: Model,
    /** False if the model runs next to another one. */
    val isMainModel: Boolean,
    private val release: () -> Unit,
  ) : ModelAccess, AutoCloseable {
    override fun close() = release()
  }

  class Refused(val error: ModelLifecycle.ModelSelection.Error) : ModelAccess
}

/** Waits for a model that loads, so not for the main thread. */
internal fun acquireModel(
  modelLifecycle: ModelLifecycle,
  secondaryModels: SecondaryModelSlots,
  type: ModelType,
  requestedModel: String?,
): ModelAccess {
  val isSecondary = type != ModelType.CHAT && ServerMetrics.secondaryModels.value[type] != SecondaryModelState.None &&
    modelLifecycle.currentModel?.type != type
  return if (isSecondary) secondaryModels[type].acquire(requestedModel) else modelLifecycle.acquireModel(type, requestedModel)
}

/** All models that a client can see in the model list. */
internal fun availableModels(): Map<String, ModelType> =
  ServerMetrics.secondaryModels.value.available +
    listOfNotNull(ServerMetrics.activeModelName.value?.let { it to ServerMetrics.mainModelType.value })

/** Waits for the model if it must load again after its idle time. */
internal fun ModelLifecycle.acquireModel(type: ModelType, requestedModel: String?): ModelAccess {
  // Before the admission, which would keep a model of another type awake.
  if (currentModel?.let { it.type == type } == false) return ModelAccess.Refused(noModelError(type))
  val admission = tryAcquireRequestAdmission() ?: return ModelAccess.Refused(
    ModelLifecycle.ModelSelection.Error(503, MODEL_RECOVERY_IN_PROGRESS_MESSAGE, RECOVERY_RETRY_SECONDS),
  )
  var isReady = false
  try {
    return when (val selection = selectModel(requestedModel, type)) {
      is ModelLifecycle.ModelSelection.Error -> ModelAccess.Refused(selection)
      is ModelLifecycle.ModelSelection.Ok -> {
        ServerMetrics.onInferenceStarted()
        isReady = true
        ModelAccess.Ready(selection.model, isMainModel = true) {
          ServerMetrics.onInferenceCompleted()
          admission.close()
        }
      }
    }
  } finally {
    if (!isReady) admission.close()
  }
}

/** The type in the messages for clients, which are always in English. */
internal val ModelType.label: String
  get() = when (this) {
    ModelType.CHAT -> "chat"
    ModelType.EMBEDDING -> "embedding"
    ModelType.SPEECH_TO_TEXT -> "speech-to-text"
    ModelType.TEXT_TO_SPEECH -> "text-to-speech"
  }

internal fun noModelError(type: ModelType) = ModelLifecycle.ModelSelection.Error(
  400,
  "No ${type.label} model is running. Start one on the Models screen of OlliteRT.",
)

/** Tells a client that wants to chat with a model of another [type] what the model can do. */
internal fun cannotChatText(modelName: String, type: ModelType): String = when (type) {
  ModelType.CHAT -> error("A chat model can chat")
  ModelType.EMBEDDING -> "'$modelName' is an embedding model and cannot chat. Send texts to /v1/embeddings"
  ModelType.SPEECH_TO_TEXT -> "'$modelName' is a speech-to-text model and cannot chat. Send recordings to /v1/audio/transcriptions"
  ModelType.TEXT_TO_SPEECH -> "'$modelName' is a text-to-speech model and cannot chat. Send texts to /v1/audio/speech"
}
