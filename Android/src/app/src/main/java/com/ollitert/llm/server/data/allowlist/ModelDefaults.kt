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
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.prefs.DEFAULT_MAX_TOKEN
import com.ollitert.llm.server.data.prefs.DEFAULT_TEMPERATURE
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPK
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPP
import com.ollitert.llm.server.proto.EmbeddingConfig
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.proto.LlmConfig

/** The settings that a model starts with. Their kind is also the type of the model. */
internal sealed interface ModelDefaults {
  data class Chat(val config: LlmConfig) : ModelDefaults
  data class Embedding(val config: EmbeddingConfig) : ModelDefaults
}

internal val ImportedModel.defaults: ModelDefaults
  get() = if (hasEmbeddingConfig()) ModelDefaults.Embedding(embeddingConfig) else ModelDefaults.Chat(llmConfig)

internal fun ImportedModel.withDefaults(defaults: ModelDefaults): ImportedModel = toBuilder().apply {
  when (defaults) {
    is ModelDefaults.Chat -> llmConfig = defaults.config
    is ModelDefaults.Embedding -> embeddingConfig = defaults.config
  }
}.build()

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
  if (target == null || target == ModelFileTarget.Unknown) return this
  val npu = target as? ModelFileTarget.NpuOnly
  val sizes = target.embedding
  val accelerators = if (npu != null) listOf(Accelerator.NPU.label) else when (this) {
    is ModelDefaults.Chat -> config.compatibleAcceleratorsList
    is ModelDefaults.Embedding -> config.compatibleAcceleratorsList
  }
  if (sizes == null) {
    val chat = (this as? ModelDefaults.Chat)?.config ?: LlmConfig.newBuilder()
      .setDefaultMaxTokens(DEFAULT_MAX_TOKEN)
      .setDefaultTopk(DEFAULT_TOPK)
      .setDefaultTopp(DEFAULT_TOPP)
      .setDefaultTemperature(DEFAULT_TEMPERATURE)
      .build()
    return ModelDefaults.Chat(
      chat.toBuilder()
        .clearCompatibleAccelerators().addAllCompatibleAccelerators(accelerators)
        .setDefaultMaxTokens(npu?.contextTokens ?: chat.defaultMaxTokens)
        .build(),
    )
  }
  val current = (this as? ModelDefaults.Embedding)?.config?.takeIf { it.sizes != EmbeddingSizes() }
  return ModelDefaults.Embedding(
    current?.toBuilder()?.clearCompatibleAccelerators()?.addAllCompatibleAccelerators(accelerators)?.build()
      ?: embeddingConfigOf(sizes, accelerators),
  )
}
