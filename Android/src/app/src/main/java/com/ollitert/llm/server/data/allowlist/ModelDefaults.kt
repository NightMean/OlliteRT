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

package com.ollitert.llm.server.data.allowlist

import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.DEFAULT_SPEECH_SPEED
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.SPEECH_ACCELERATORS
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.defaultVoiceOf
import com.ollitert.llm.server.data.prefs.DEFAULT_MAX_TOKEN
import com.ollitert.llm.server.data.prefs.DEFAULT_TEMPERATURE
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPK
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPP
import com.ollitert.llm.server.proto.EmbeddingConfig
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.proto.LlmConfig
import com.ollitert.llm.server.proto.SpeechToTextConfig
import com.ollitert.llm.server.proto.TextToSpeechConfig

/** The settings that a model starts with. Their kind is also the type of the model. */
internal sealed interface ModelDefaults {
  data class Chat(val config: LlmConfig) : ModelDefaults
  data class Embedding(val config: EmbeddingConfig) : ModelDefaults
  data class SpeechToText(val config: SpeechToTextConfig) : ModelDefaults
  data class TextToSpeech(val config: TextToSpeechConfig) : ModelDefaults
}

internal val ModelDefaults.type: ModelType
  get() = when (this) {
    is ModelDefaults.Chat -> ModelType.CHAT
    is ModelDefaults.Embedding -> ModelType.EMBEDDING
    is ModelDefaults.SpeechToText -> ModelType.SPEECH_TO_TEXT
    is ModelDefaults.TextToSpeech -> ModelType.TEXT_TO_SPEECH
  }

internal val ModelDefaults.accelerators: List<String>
  get() = when (this) {
    is ModelDefaults.Chat -> config.compatibleAcceleratorsList
    is ModelDefaults.Embedding -> config.compatibleAcceleratorsList
    is ModelDefaults.SpeechToText -> config.compatibleAcceleratorsList
    is ModelDefaults.TextToSpeech -> config.compatibleAcceleratorsList
  }

internal val ImportedModel.defaults: ModelDefaults
  get() = when (configCase) {
    ImportedModel.ConfigCase.EMBEDDING_CONFIG -> ModelDefaults.Embedding(embeddingConfig)
    ImportedModel.ConfigCase.SPEECH_TO_TEXT_CONFIG -> ModelDefaults.SpeechToText(speechToTextConfig)
    ImportedModel.ConfigCase.TEXT_TO_SPEECH_CONFIG -> ModelDefaults.TextToSpeech(textToSpeechConfig)
    ImportedModel.ConfigCase.LLM_CONFIG, ImportedModel.ConfigCase.CONFIG_NOT_SET, null -> ModelDefaults.Chat(llmConfig)
  }

internal fun ImportedModel.withDefaults(defaults: ModelDefaults): ImportedModel = toBuilder().apply {
  when (defaults) {
    is ModelDefaults.Chat -> llmConfig = defaults.config
    is ModelDefaults.Embedding -> embeddingConfig = defaults.config
    is ModelDefaults.SpeechToText -> speechToTextConfig = defaults.config
    is ModelDefaults.TextToSpeech -> textToSpeechConfig = defaults.config
  }
}.build()

internal fun speechToTextConfigOf(accelerators: List<String>): SpeechToTextConfig =
  SpeechToTextConfig.newBuilder().addAllCompatibleAccelerators(speechAcceleratorsOf(accelerators)).build()

/** Drops accelerators that the speech runtime does not have. */
private fun speechAcceleratorsOf(labels: List<String>): List<String> =
  SPEECH_ACCELERATORS.map { it.label }.filter { it in labels }.ifEmpty { listOf(Accelerator.CPU.label) }

internal val TextToSpeechConfig.voices: List<Voice>
  get() = voicesList.map { Voice(it.id, it.language) }

internal fun textToSpeechConfigOf(
  voices: List<Voice>,
  accelerators: List<String>,
  voice: String? = null,
  speed: Float? = null,
): TextToSpeechConfig = TextToSpeechConfig.newBuilder()
  .addAllCompatibleAccelerators(speechAcceleratorsOf(accelerators))
  .addAllVoices(voices.map { TextToSpeechConfig.Voice.newBuilder().setId(it.id).setLanguage(it.language).build() })
  .setDefaultVoice(defaultVoiceOf(voices, voice))
  .setDefaultSpeed(speed ?: DEFAULT_SPEECH_SPEED)
  .build()

internal val EmbeddingConfig.sizes: EmbeddingSizes
  get() = EmbeddingSizes(maxTokenSizesList, vectorSizesList)

internal fun embeddingConfigOf(
  sizes: EmbeddingSizes,
  accelerators: List<String>,
  maxTokens: Int? = sizes.defaultMaxTokens,
  vectorSize: Int? = sizes.defaultVectorSize,
): EmbeddingConfig = EmbeddingConfig.newBuilder()
  .addAllCompatibleAccelerators(accelerators)
  .setDefaultMaxTokens(maxTokens ?: 0)
  .setDefaultVectorSize(vectorSize ?: 0)
  .addAllMaxTokenSizes(sizes.maxTokens)
  .addAllVectorSizes(sizes.vectorSizes)
  .build()

/**
 * Corrects what the user had to choose because the file could not be checked before the import: the
 * type, and the accelerator of an NPU file. With a wrong one, the model could never start. Also adds
 * sizes that were not known yet.
 */
internal fun ModelDefaults.correctedBy(target: ModelFileTarget?): ModelDefaults {
  val content = target?.content ?: return this
  val npu = target as? ModelFileTarget.NpuOnly
  val accelerators = if (npu != null) listOf(Accelerator.NPU.label) else accelerators
  return when (content) {
    ModelFileContent.Chat -> {
      val chat = (this as? ModelDefaults.Chat)?.config ?: LlmConfig.newBuilder()
        .setDefaultMaxTokens(DEFAULT_MAX_TOKEN)
        .setDefaultTopk(DEFAULT_TOPK)
        .setDefaultTopp(DEFAULT_TOPP)
        .setDefaultTemperature(DEFAULT_TEMPERATURE)
        .build()
      ModelDefaults.Chat(
        chat.toBuilder()
          .clearCompatibleAccelerators().addAllCompatibleAccelerators(accelerators)
          .setDefaultMaxTokens(npu?.contextTokens ?: chat.defaultMaxTokens)
          .build(),
      )
    }
    is ModelFileContent.Embedding -> {
      val current = (this as? ModelDefaults.Embedding)?.config?.takeIf { it.sizes != EmbeddingSizes() }
      ModelDefaults.Embedding(
        current?.toBuilder()?.clearCompatibleAccelerators()?.addAllCompatibleAccelerators(accelerators)?.build()
          ?: embeddingConfigOf(content.sizes, accelerators),
      )
    }
    is ModelFileContent.SpeechToText -> ModelDefaults.SpeechToText(speechToTextConfigOf(accelerators))
    is ModelFileContent.TextToSpeech -> {
      val current = (this as? ModelDefaults.TextToSpeech)?.config
      ModelDefaults.TextToSpeech(
        textToSpeechConfigOf(content.voices, accelerators, current?.defaultVoice, current?.defaultSpeed?.takeIf { it > 0 }),
      )
    }
  }
}
