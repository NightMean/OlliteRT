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
import com.ollitert.llm.server.data.model.IMPORTS_DIR
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.languages
import com.ollitert.llm.server.data.prefs.Config
import com.ollitert.llm.server.data.model.RuntimeType
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.MIN_MAX_TOKENS
import com.ollitert.llm.server.data.prefs.NumberChoiceConfig
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.convertValueToTargetType
import com.ollitert.llm.server.data.prefs.createEmbeddingConfigs
import com.ollitert.llm.server.data.prefs.createSpeechToTextConfigs
import com.ollitert.llm.server.data.prefs.createTextToSpeechConfigs
import com.ollitert.llm.server.data.prefs.createLlmChatConfigs

import android.content.Context
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.common.SemVer
import com.ollitert.llm.server.data.repository.PreferencesRepository
import com.ollitert.llm.server.proto.EmbeddingConfig
import com.ollitert.llm.server.proto.ImportedModel
import java.io.File

/**
 * Single source of truth for building [Model] instances from different data sources.
 * Both the service layer (ModelLifecycle) and the UI layer (ModelManagerViewModel)
 * should use these methods to ensure imported and allowlist models are constructed identically.
 */
object ModelFactory {
  private const val LITERT_MODEL_EXTENSION = ".litertlm"

  internal fun importedModelId(fileName: String): String =
    if (fileName.endsWith(LITERT_MODEL_EXTENSION, ignoreCase = true)) {
      fileName.dropLast(LITERT_MODEL_EXTENSION.length)
    } else {
      fileName.substringBeforeLast('.', missingDelimiterValue = fileName)
    }

  fun buildAllowedModel(allowedModel: AllowedModel, importsDir: File): Model {
    val base = allowedModel.toModel(appVersion = SemVer.parse(BuildConfig.VERSION_NAME))
    val imported = File(importsDir, "${allowedModel.name}.litertlm")
    return withImportOverride(base, imported)
  }

  /**
   * Builds a [Model] from an [ImportedModel] proto entry (stored in DataStore).
   * Called by both the service (pickModelByName) and the UI (ModelManagerViewModel)
   * so that imported models are constructed identically in both layers.
   */
  fun buildImportedModel(info: ImportedModel): Model = when (val defaults = info.defaults) {
    is ModelDefaults.Chat -> buildImportedChatModel(info)
    is ModelDefaults.Embedding -> buildImportedEmbeddingModel(info, defaults.config)
    is ModelDefaults.SpeechToText -> buildImportedSpeechModel(info, defaults, ModelCapability.SPEECH_TO_TEXT, ::createSpeechToTextConfigs)
    is ModelDefaults.TextToSpeech -> {
      val voices = defaults.config.voices
      buildImportedSpeechModel(info, defaults, ModelCapability.TEXT_TO_SPEECH, voices = voices, configs = {
        createTextToSpeechConfigs(voices, defaults.config.defaultVoice, defaults.config.defaultSpeed, it)
      })
    }
  }

  private fun acceleratorsOf(labels: List<String>): List<Accelerator> = labels.mapNotNull { label ->
    Accelerator.entries.firstOrNull { it.label == label.trim() }
  }

  private fun buildImportedEmbeddingModel(info: ImportedModel, config: EmbeddingConfig): Model {
    val accelerators = acceleratorsOf(config.compatibleAcceleratorsList)
    val sizes = config.sizes
    val logicalId = importedModelId(info.fileName)
    return Model(
      name = logicalId,
      displayName = info.displayName.ifEmpty { logicalId },
      configs = createEmbeddingConfigs(sizes, config.defaultMaxTokens, config.defaultVectorSize, accelerators),
      sizeInBytes = info.fileSize,
      downloadFileName = "$IMPORTS_DIR/${info.fileName}",
      imported = true,
      capabilities = capabilitiesOf(ModelCapability.EMBEDDING, accelerators),
      embeddingSizes = sizes,
      llmMaxToken = config.defaultMaxTokens,
      accelerators = accelerators,
      runtimeType = RuntimeType.LITERT_LM,
    ).also { it.preProcess() }
  }

  private fun buildImportedSpeechModel(
    info: ImportedModel,
    defaults: ModelDefaults,
    type: ModelCapability,
    configs: (List<Accelerator>) -> List<Config>,
    voices: List<Voice> = emptyList(),
  ): Model {
    val accelerators = acceleratorsOf(defaults.accelerators)
    val logicalId = importedModelId(info.fileName)
    return Model(
      name = logicalId,
      displayName = info.displayName.ifEmpty { logicalId },
      configs = configs(accelerators),
      sizeInBytes = info.fileSize,
      downloadFileName = "$IMPORTS_DIR/${info.fileName}",
      imported = true,
      capabilities = capabilitiesOf(type, accelerators),
      voices = voices,
      languages = voices.languages(),
      accelerators = accelerators,
      runtimeType = RuntimeType.LITERT_LM,
    ).also { it.preProcess() }
  }

  /** The capabilities of a model that cannot chat. */
  internal fun capabilitiesOf(type: ModelCapability, accelerators: List<Accelerator>): Set<ModelCapability> = buildSet {
    add(type)
    if (accelerators.any { it == Accelerator.NPU || it == Accelerator.TPU }) add(ModelCapability.NPU)
  }

  private fun buildImportedChatModel(info: ImportedModel): Model {
    val accelerators = acceleratorsOf(info.llmConfig.compatibleAcceleratorsList)

    // Use the user-configured max tokens as both the default and the context window upper bound,
    // so the inference settings sheet shows a slider the user can adjust up to their chosen limit.
    // Only pass defaultMaxContextLength when the value exceeds the slider minimum used in
    // createLlmChatConfigs — otherwise the slider range would be inverted (min > max).
    val maxTokens = info.llmConfig.defaultMaxTokens
    val contextLength = if (maxTokens > MIN_MAX_TOKENS) maxTokens else null
    val configs = createLlmChatConfigs(
      defaultMaxToken = maxTokens,
      defaultMaxContextLength = contextLength,
      defaultTopK = info.llmConfig.defaultTopk,
      defaultTopP = info.llmConfig.defaultTopp,
      defaultTemperature = info.llmConfig.defaultTemperature,
      accelerators = accelerators,
      supportThinking = info.llmConfig.supportThinking,
      supportSpeculativeDecoding = info.llmConfig.supportSpeculativeDecoding,
    ).toMutableList()

    // Logical identity is independent of the package filename. The full filename remains
    // authoritative for storage, registry operations, and existing per-model preferences.
    val logicalId = importedModelId(info.fileName)
    val displayName = info.displayName.ifEmpty { logicalId }

    val model = Model(
      name = logicalId,
      displayName = displayName,
      url = "",
      configs = configs,
      sizeInBytes = info.fileSize,
      downloadFileName = "$IMPORTS_DIR/${info.fileName}",
      imported = true,
      capabilities = buildSet {
        if (info.llmConfig.supportImage) add(ModelCapability.VISION)
        if (info.llmConfig.supportAudio) add(ModelCapability.AUDIO)
        if (info.llmConfig.supportThinking) add(ModelCapability.THINKING)
        if (info.llmConfig.supportTools) add(ModelCapability.TOOLS)
        if (accelerators.any { it == Accelerator.NPU || it == Accelerator.TPU }) add(ModelCapability.NPU)
        if (info.llmConfig.supportSpeculativeDecoding) add(ModelCapability.SPECULATIVE_DECODING)
      },
      llmMaxToken = info.llmConfig.defaultMaxTokens,
      accelerators = accelerators,
      isLlm = true,
      runtimeType = RuntimeType.LITERT_LM,
      // Estimate minimum device RAM from file size since imported models have no allowlist
      // metadata. LiteRT needs substantial headroom for the Android OS, app, GPU buffers,
      // and scratch space on top of the raw model weights. Thresholds derived from the
      // allowlist: 0.58GB→6GB, 1.6GB→6GB, 2.6GB→8GB, 3.7GB→12GB, 4.9GB→12GB.
      minDeviceMemoryInGb = estimateMinMemoryGb(info.fileSize),
    )
    model.preProcess()
    return model
  }

  /**
   * Applies persisted inference config (temperature, topK, etc.) onto a model.
   * Pure domain logic operating on model configuration structures without direct Android dependencies.
   */
  fun applyInferenceConfig(model: Model, savedConfig: Map<String, Any>?) {
    if (savedConfig == null) return
    val restored = model.configValues.toMutableMap()
    // The thinking budget is optional: a model has no default value for it, and a saved
    // config without it means that the user removed it.
    if (ConfigKeys.THINKING_BUDGET.id !in savedConfig) restored.remove(ConfigKeys.THINKING_BUDGET.id)
    for ((key, savedValue) in savedConfig) {
      // A value saved before the file's size was known must not replace the size in the file.
      if (key == ConfigKeys.MAX_TOKENS.id && model.fixedContextTokens != null) continue
      if (key in restored || key == ConfigKeys.THINKING_BUDGET.id) {
        val config = model.configs.find { it.key.id == key }
        if (config is NumberChoiceConfig) {
          // The sizes of the model can change, for example with an update of the file.
          val value = convertValueToTargetType(savedValue, config.valueType) as Int
          if (config.accepts(value)) restored[key] = value
        } else if (key == ConfigKeys.VOICE.id && model.voices.isNotEmpty() && model.voices.none { it.id == savedValue }) {
          // A new version of the file can lose a voice, and then the default voice speaks.
          continue
        } else if (config != null) {
          restored[key] = convertValueToTargetType(savedValue, config.valueType)
        } else {
          restored[key] = savedValue
        }
      }
    }
    model.configValues = restored.toMap()
  }

  /**
   * Restores persisted inference config (temperature, topK, etc.) from [PreferencesRepository]
   * onto a model. Preferred overload avoiding direct [Context] access in business layers.
   */
  fun restoreInferenceConfig(preferencesRepository: PreferencesRepository, model: Model) {
    applyInferenceConfig(model, preferencesRepository.getInferenceConfig(model.prefsKey))
  }

  /**
   * Restores persisted inference config (temperature, topK, etc.) from SharedPreferences
   * onto a model. Called after building a model to apply user-customized settings that
   * survive app/service restarts.
   */
  fun restoreInferenceConfig(context: Context, model: Model) {
    applyInferenceConfig(model, ServerPrefs.getInferenceConfig(context, model.prefsKey))
  }

  /**
   * Estimates the minimum device RAM (in GB) needed to run an imported model based on its
   * file size. Imported models lack allowlist metadata, so this heuristic provides a
   * reasonable memory warning threshold. Derived from the allowlist's known file-size-to-RAM
   * ratios: small models (< 1 GB) still need ~6 GB for Android + GPU overhead; larger models
   * scale up because LiteRT allocates GPU buffers and scratch space proportional to model size.
   */
  private fun estimateMinMemoryGb(fileSizeBytes: Long): Int {
    val fileSizeGb = fileSizeBytes / (1024.0 * 1024 * 1024)
    return when {
      fileSizeGb < 1.0 -> 6
      fileSizeGb < 3.0 -> 8
      fileSizeGb < 5.0 -> 12
      else -> 16
    }
  }

  private fun withImportOverride(base: Model, importedFile: File): Model =
    if (importedFile.exists()) {
      base.copy(localModelFilePathOverride = importedFile.absolutePath)
    } else {
      base
    }
}
