/*
 * Copyright 2025 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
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
import com.ollitert.llm.server.data.model.isNpuOnly
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelBadge
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.ModelFile
import com.ollitert.llm.server.data.model.RuntimeType
import com.ollitert.llm.server.data.model.llmSupportAudio
import com.ollitert.llm.server.data.model.llmSupportImage
import com.ollitert.llm.server.data.model.llmSupportSpeculativeDecoding
import com.ollitert.llm.server.data.model.llmSupportThinking
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.SpeechToTextInfo
import com.ollitert.llm.server.data.model.TextToSpeechInfo
import com.ollitert.llm.server.data.model.languages
import com.ollitert.llm.server.data.prefs.Config
import com.ollitert.llm.server.data.prefs.DEFAULT_ACCELERATORS
import com.ollitert.llm.server.data.prefs.DEFAULT_MAX_TOKEN
import com.ollitert.llm.server.data.prefs.DEFAULT_TEMPERATURE
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPK
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPP
import com.ollitert.llm.server.data.prefs.DEFAULT_VISION_ACCELERATOR
import com.ollitert.llm.server.data.prefs.SOC
import com.ollitert.llm.server.data.prefs.createEmbeddingConfigs
import com.ollitert.llm.server.data.prefs.createSpeechToTextConfigs
import com.ollitert.llm.server.data.prefs.createTextToSpeechConfigs
import com.ollitert.llm.server.data.prefs.createLlmChatConfigs
import com.ollitert.llm.server.data.prefs.createLlmChatConfigsForNpuModel

import com.ollitert.llm.server.diagnostics.Log
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.ollitert.llm.server.common.GitHubConfig
import com.ollitert.llm.server.common.SemVer
import com.ollitert.llm.server.common.isPixel10
import com.ollitert.llm.server.common.isPixelDevice
import java.util.Locale

private const val TAG = "OlliteRT.Allowlist"

@Serializable
data class DefaultConfig(
  @SerialName("topK") val topK: Int? = null,
  @SerialName("topP") val topP: Float? = null,
  @SerialName("temperature") val temperature: Float? = null,
  @SerialName("accelerators") val accelerators: String? = null,
  @SerialName("visionAccelerator") val visionAccelerator: String? = null,
  @SerialName("maxContextLength") val maxContextLength: Int? = null,
  @SerialName("maxTokens") val maxTokens: Int? = null,
  /** Only for an embedding model. */
  @SerialName("vectorSize") val vectorSize: Int? = null,
  /** Only for a text-to-speech model. */
  @SerialName("voice") val voice: String? = null,
  @SerialName("speed") val speed: Float? = null,
)

/** A model file on HF for a specific SOC. */
@Serializable
data class SocModelFile(
  @SerialName("modelFile") val modelFile: String? = null,
  @SerialName("url") val url: String? = null,
  @SerialName("commitHash") val commitHash: String? = null,
  @SerialName("sizeInBytes") val sizeInBytes: Long? = null,
  /** Context size this file was compiled for, when it differs from the entry's default config. */
  @SerialName("maxContextLength") val maxContextLength: Int? = null,
)

/** Third-party lists are written by hand, so case and spaces are ignored. */
private fun parseAccelerator(value: String): Accelerator? = when (value.trim().lowercase(Locale.ROOT)) {
  "cpu" -> Accelerator.CPU
  "gpu" -> Accelerator.GPU
  "npu" -> Accelerator.NPU
  "tpu" -> Accelerator.TPU
  else -> null
}

internal fun parseAccelerators(value: String): List<Accelerator> =
  value.split(",").mapNotNull(::parseAccelerator).distinct()

/** The accelerators this phone can use for the model. Empty when the list names none that it can use. */
internal fun AllowedModel.acceleratorsOnDevice(): List<Accelerator> {
  val listed = parseAccelerators(defaultConfig.accelerators ?: return DEFAULT_ACCELERATORS)
  return listed
    .filterNot { it == Accelerator.GPU && isPixel10() }
    .map { if (it == Accelerator.NPU && isPixelDevice()) Accelerator.TPU else it }
    .distinct()
}

/**
 * True when [segment] is a safe single path component (non-blank, no path separators,
 * no dot navigation, and no ISO control characters).
 */
internal fun isSafePathSegment(segment: String): Boolean =
  segment.isNotEmpty() &&
    segment.isNotBlank() &&
    segment != "." &&
    segment != ".." &&
    !segment.contains('/') &&
    !segment.contains('\\') &&
    segment.none { it.isISOControl() }

private fun isValidCommitHash(hash: String): Boolean = hash.isEmpty() || isSafePathSegment(hash)

/**
 * Validates that every filesystem path segment declared by this entry is safe.
 * A commit hash may be empty, as for a file that a direct URL provides.
 */
internal fun AllowedModel.hasValidArtifactPaths(): Boolean {
  if (!isSafePathSegment(modelFile)) return false
  if (!isValidCommitHash(commitHash)) return false
  if (socToModelFiles?.values?.any { socFile ->
      (socFile.modelFile != null && !isSafePathSegment(socFile.modelFile)) ||
        (socFile.commitHash != null && !isValidCommitHash(socFile.commitHash))
    } == true
  ) return false
  if (updatableModelFiles?.any { updatable ->
      !isSafePathSegment(updatable.fileName) || !isValidCommitHash(updatable.commitHash)
    } == true
  ) return false
  return true
}

/** A model in the model allowlist. */
@Serializable
data class AllowedModel(
  val name: String,
  val modelId: String,
  val modelFile: String,
  val commitHash: String = "",
  val description: String,
  val sizeInBytes: Long,
  val defaultConfig: DefaultConfig,
  val displayName: String? = null,
  val llmSupportImage: Boolean? = null,
  val llmSupportAudio: Boolean? = null,
  val llmSupportThinking: Boolean? = null,
  val llmSupportTools: Boolean? = null,
  val llmSupportSpeculativeDecoding: Boolean? = null,
  val minDeviceMemoryInGb: Int? = null,
  val localModelFilePathOverride: String? = null,
  val url: String? = null,
  val socToModelFiles: Map<String, SocModelFile>? = null,
  val runtimeType: RuntimeType? = null,
  val badge: String? = null,
  val pinned: Boolean? = null,
  val minAppVersion: String? = null,
  val maxAppVersion: String? = null,
  val updatableModelFiles: List<ModelFile>? = null,
  val updateInfo: String? = null,
  /** Name of the model in the same list that this entry is a variant of, such as its NPU version. */
  val parentModelName: String? = null,
  /** The sizes of an embedding model. An entry without this and the next two fields is a chat model. */
  val embedding: EmbeddingSizes? = null,
  val speechToText: SpeechToTextInfo? = null,
  val textToSpeech: TextToSpeechInfo? = null,
) {
  val isChat: Boolean get() = embedding == null && speechToText == null && textToSpeech == null

  fun isCompatibleWith(appVersion: SemVer): Boolean {
    val min = minAppVersion?.let { SemVer.parse(it) }
    val max = maxAppVersion?.let { SemVer.parse(it) }
    val effectiveMax = if (min != null && max != null && max < min) null else max
    // Compare base versions only (strip pre-release) so dev/beta builds aren't
    // excluded by their own release's minAppVersion (e.g. 0.9.0-dev.1 >= 0.9.0).
    val appBase = appVersion.copy(preRelease = null)
    if (min != null && appBase < min.copy(preRelease = null)) return false
    if (effectiveMax != null && appBase > effectiveMax.copy(preRelease = null)) return false
    return true
  }

  internal fun incompatibilityReasonFor(appVersion: SemVer): String? {
    val min = minAppVersion?.let { SemVer.parse(it) }
    val max = maxAppVersion?.let { SemVer.parse(it) }
    val effectiveMax = if (min != null && max != null && max < min) null else max
    val appBase = appVersion.copy(preRelease = null)
    return when {
      min != null && appBase < min.copy(preRelease = null) -> "Requires app version $minAppVersion"
      effectiveMax != null && appBase > effectiveMax.copy(preRelease = null) -> "Not available after version $maxAppVersion"
      else -> null
    }
  }

  fun toModel(
    appVersion: SemVer? = null,
    repositoryName: String = "",
    repositoryId: String = "",
    // Injectable for JVM tests, where Build.SOC_MODEL is unavailable.
    // Null keeps the lazy DeviceUtils lookup — it must only be evaluated when
    // an SoC map is actually present.
    soc: String? = null,
  ): Model {
    fun huggingFaceDownloadUrl(version: String, fileName: String): String =
      "${GitHubConfig.HUGGINGFACE_BASE_URL}/$modelId/resolve/$version/$fileName?download=true"

    // Construct the base artifact identity.
    var version = commitHash
    var downloadedFileName = modelFile
    var downloadUrl = url ?: huggingFaceDownloadUrl(commitHash, modelFile)
    var sizeInBytes = sizeInBytes
    var llmMaxContextLength = defaultConfig.maxContextLength

    // Handle per-soc model files.
    if (socToModelFiles?.isNotEmpty() == true) {
      socToModelFiles.get(soc ?: SOC)?.let { info ->
        Log.d(TAG, "Found soc-specific model files for model $name: $info")
        // Per-field fallback: allowlist SoC entries may be partial. Missing
        // fields must inherit the model's base file metadata — sentinel values
        // here ("-", negative sizes, null-interpolated URLs) used to leak into
        // download paths and progress denominators.
        // An empty hash without a URL counts as missing: it cannot make a download URL.
        val socCommitHash = info.commitHash?.takeIf { it.isNotEmpty() || info.url != null }
        val overridesArtifactIdentity = socCommitHash != null || info.modelFile != null
        version = socCommitHash ?: version
        downloadedFileName = info.modelFile ?: downloadedFileName
        // An omitted SoC URL inherits the transport rule, not the old concrete
        // URL. Rebuild it from the final effective hash + filename whenever
        // either identity field changes so bytes are never stored under a
        // revision different from the one they were downloaded from.
        downloadUrl = info.url ?: if (overridesArtifactIdentity) {
          huggingFaceDownloadUrl(version, downloadedFileName)
        } else {
          downloadUrl
        }
        sizeInBytes = info.sizeInBytes ?: sizeInBytes
        llmMaxContextLength = info.maxContextLength ?: llmMaxContextLength
      }
    }

    // Config.
    val defaultTopK: Int = defaultConfig.topK ?: DEFAULT_TOPK
    val defaultTopP: Float = defaultConfig.topP ?: DEFAULT_TOPP
    val defaultTemperature: Float = defaultConfig.temperature ?: DEFAULT_TEMPERATURE
    val accelerators = acceleratorsOnDevice()
    var visionAccelerator: Accelerator = DEFAULT_VISION_ACCELERATOR

    var finalDescription = description

    if (isPixelDevice()) {
      finalDescription = description.replace(Regex("\\bNPU\\b"), "TPU")
    }

    defaultConfig.visionAccelerator?.let(::parseAccelerator)?.let {
      visionAccelerator = if (it == Accelerator.NPU && isPixelDevice()) Accelerator.TPU else it
    }
    val npuOnly = accelerators.isNpuOnly
    val embeddingSizes = embedding?.normalized()
    val voices = textToSpeech?.toVoices().orEmpty()
    // An NPU file always uses its full context size, so a smaller default does not apply to it.
    val llmMaxToken = if (embeddingSizes != null) defaultConfig.maxTokens ?: embeddingSizes.defaultMaxTokens ?: 0
      else llmMaxContextLength?.takeIf { npuOnly && it > 0 } ?: defaultConfig.maxTokens ?: DEFAULT_MAX_TOKEN
    val configs =
      (
        if (embeddingSizes != null) {
          createEmbeddingConfigs(embeddingSizes, llmMaxToken, defaultConfig.vectorSize, accelerators)
        } else if (speechToText != null) {
          createSpeechToTextConfigs(accelerators)
        } else if (textToSpeech != null) {
          createTextToSpeechConfigs(voices, defaultConfig.voice, defaultConfig.speed, accelerators)
        } else if (npuOnly) {
          createLlmChatConfigsForNpuModel(
            defaultMaxToken = llmMaxToken,
            accelerators = accelerators,
            supportThinking = llmSupportThinking == true,
          )
        } else {
          createLlmChatConfigs(
            defaultTopK = defaultTopK,
            defaultTopP = defaultTopP,
            defaultTemperature = defaultTemperature,
            defaultMaxToken = llmMaxToken,
            defaultMaxContextLength = llmMaxContextLength,
            accelerators = accelerators,
            supportThinking = llmSupportThinking == true,
            supportSpeculativeDecoding = llmSupportSpeculativeDecoding == true,
          )
        })
        .toMutableList()

    val incompatibilityReason = appVersion?.let { ver ->
      if (isCompatibleWith(ver)) null
      else incompatibilityReasonFor(ver)
    }

    return Model(
      name = name,
      displayName = displayName.orEmpty(),
      version = version,
      info = finalDescription,
      url = downloadUrl,
      sizeInBytes = sizeInBytes,
      minDeviceMemoryInGb = minDeviceMemoryInGb,
      configs = configs,
      downloadFileName = downloadedFileName,
      learnMoreUrl = ModelScopeSite.entries.firstOrNull { site -> (url?.startsWith("${site.baseUrl}/models/$modelId/resolve/") == true ||
        url?.startsWith("${site.baseUrl}/api/v1/models/$modelId/repo?") == true) &&
        isValidHuggingFaceModelId(modelId) }?.let { "${it.baseUrl}/models/$modelId" } ?:
        "${GitHubConfig.HUGGINGFACE_BASE_URL}/${modelId}",
      capabilities = if (!isChat) ModelFactory.capabilitiesOf(
        when {
          embedding != null -> ModelCapability.EMBEDDING
          speechToText != null -> ModelCapability.SPEECH_TO_TEXT
          else -> ModelCapability.TEXT_TO_SPEECH
        },
        accelerators,
      ) else buildSet {
        if (llmSupportImage == true) add(ModelCapability.VISION)
        if (llmSupportAudio == true) add(ModelCapability.AUDIO)
        if (llmSupportThinking == true) add(ModelCapability.THINKING)
        if (llmSupportTools == true) add(ModelCapability.TOOLS)
        if (accelerators.any { it == Accelerator.NPU || it == Accelerator.TPU }) add(ModelCapability.NPU)
        if (llmSupportSpeculativeDecoding == true) add(ModelCapability.SPECULATIVE_DECODING)
      },
      embeddingSizes = embeddingSizes ?: EmbeddingSizes(),
      voices = voices,
      languages = speechToText?.languages ?: voices.languages(),
      llmMaxToken = llmMaxToken,
      accelerators = accelerators,
      visionAccelerator = visionAccelerator,
      badge = badge?.let { ModelBadge.fromKey(it) },
      pinned = pinned == true,
      incompatibilityReason = incompatibilityReason,
      updatableModelFiles = updatableModelFiles ?: listOf(),
      updateInfo = updateInfo ?: "",
      parentModelName = parentModelName.orEmpty(),
      latestModelFile = ModelFile(fileName = downloadedFileName, commitHash = version),
      // External allowlists must never redirect model loading to arbitrary local paths.
      // Only user-imported local files set Model.localModelFilePathOverride via ModelFactory.
      localModelFilePathOverride = "",
      isLlm = isChat,
      runtimeType = runtimeType ?: RuntimeType.LITERT_LM,
      sourceRepository = repositoryName,
      sourceRepositoryId = repositoryId,
    )
  }

  override fun toString(): String {
    return "$modelId/$modelFile"
  }
}

/**
 * The model allowlist.
 *
 * [contentVersion] must be bumped in the JSON every time the allowlist content changes
 * (new models, changed fields, removed entries). Without this, app updates that ship a
 * newer bundled asset won't override a stale disk cache on existing devices.
 */
@Serializable
data class ModelAllowlist(
  val schemaVersion: Int = 1,
  val contentVersion: Int = 0,
  val sourceName: String = "",
  val sourceDescription: String = "",
  val sourceIconUrl: String = "",
  val models: List<AllowedModel> = emptyList(),
) {
  companion object {
    const val SUPPORTED_SCHEMA_VERSION = 1
  }

  fun filterCompatible(appVersion: SemVer): ModelAllowlist {
    if (schemaVersion > SUPPORTED_SCHEMA_VERSION) {
      return copy(models = emptyList())
    }
    return copy(models = models.filter { it.isCompatibleWith(appVersion) })
  }

  /**
   * A model can have one entry per range of app versions, all with the same name. This removes the
   * entries for other versions when [appVersion] has its own, so that they do not count as hidden models.
   */
  fun withoutReplacedEntries(appVersion: SemVer): ModelAllowlist {
    val available = filterCompatible(appVersion).models.mapTo(mutableSetOf()) { it.name }
    return copy(models = models.filter { it.name !in available || it.isCompatibleWith(appVersion) })
  }
}
