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

package com.ollitert.llm.server.data.model

/** What a model does. The server runs at most one model of each type at the same time. */
enum class ModelType {
  CHAT,
  EMBEDDING,
  SPEECH_TO_TEXT,
  TEXT_TO_SPEECH,
}

val ModelType.isSpeech: Boolean get() = this == ModelType.SPEECH_TO_TEXT || this == ModelType.TEXT_TO_SPEECH

/** The runtime for speech models has no support for an NPU. */
internal val SPEECH_ACCELERATORS = listOf(Accelerator.CPU, Accelerator.GPU)

/** A model with one of these cannot chat. */
internal val NON_CHAT_CAPABILITIES = setOf(ModelCapability.EMBEDDING, ModelCapability.SPEECH_TO_TEXT, ModelCapability.TEXT_TO_SPEECH)

val Model.type: ModelType
  get() = when {
    ModelCapability.EMBEDDING in capabilities -> ModelType.EMBEDDING
    ModelCapability.SPEECH_TO_TEXT in capabilities -> ModelType.SPEECH_TO_TEXT
    ModelCapability.TEXT_TO_SPEECH in capabilities -> ModelType.TEXT_TO_SPEECH
    else -> ModelType.CHAT
  }

val Model.isChat: Boolean get() = type == ModelType.CHAT
val Model.isEmbedding: Boolean get() = type == ModelType.EMBEDDING
