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

import com.ollitert.llm.server.data.prefs.DEFAULT_MAX_TOKEN
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.SpeechToTextInfo
import com.ollitert.llm.server.data.model.TextToSpeechInfo
import com.ollitert.llm.server.data.prefs.DEFAULT_TEMPERATURE
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPK
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPP
import com.ollitert.llm.server.data.prefs.MIN_MAX_TOKENS
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.proto.LlmConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val DISCOVERED_SOURCE_ID = "huggingface-discovered"
internal const val MODELSCOPE_SOURCE_ID = "modelscope-discovered"

internal enum class DiscoveredProvider(val sourceId: String, val catalogFile: String, val filePrefix: String, val displayName: String) {
  HUGGING_FACE(DISCOVERED_SOURCE_ID, "huggingface_models.json", "hf", "Hugging Face"),
  MODELSCOPE(MODELSCOPE_SOURCE_ID, "modelscope_models.json", "ms", "ModelScope"),
}

internal fun isDiscoveredSource(sourceId: String): Boolean =
  DiscoveredProvider.entries.any { it.sourceId == sourceId }

@Serializable
internal data class DiscoveredModel(
  val repository: String,
  val path: String,
  val revision: String,
  val size: Long,
  val vision: Boolean = false,
  val audio: Boolean = false,
  val thinking: Boolean = false,
  val tools: Boolean = false,
  val accelerators: List<String> = listOf("cpu"),
  val localId: String = UUID.randomUUID().toString(),
  val displayName: String? = null,
  val maxTokens: Int? = null,
  val topK: Int? = null,
  val topP: Float? = null,
  val temperature: Float? = null,
  val speculativeDecoding: Boolean = false,
  val provider: DiscoveredProvider = DiscoveredProvider.HUGGING_FACE,
  // Records written before site selection always came from the China site.
  val modelScopeSite: ModelScopeSite = ModelScopeSite.CHINA,
  /** The sizes of an embedding model, or null for a chat model. */
  val embedding: EmbeddingSizes? = null,
  val vectorSize: Int? = null,
  /** Not null for a speech-to-text model. */
  val speechToText: SpeechToTextInfo? = null,
  /** Not null for a text-to-speech model. */
  val textToSpeech: TextToSpeechInfo? = null,
  val voice: String? = null,
  val speed: Float? = null,
) {
  fun toDefaults(): ModelDefaults {
    val labels = accelerators.map { it.uppercase(Locale.ROOT) }
    return when {
      embedding != null -> ModelDefaults.Embedding(embeddingConfigOf(embedding, labels, maxTokens, vectorSize))
      speechToText != null -> ModelDefaults.SpeechToText(speechToTextConfigOf(labels))
      textToSpeech != null -> ModelDefaults.TextToSpeech(textToSpeechConfigOf(textToSpeech.toVoices(), labels, voice, speed))
      else -> ModelDefaults.Chat(toLlmConfig())
    }
  }

  private fun toLlmConfig(): LlmConfig = LlmConfig.newBuilder()
    .setDefaultMaxTokens(maxTokens ?: DEFAULT_MAX_TOKEN)
    .setDefaultTopk(topK ?: DEFAULT_TOPK)
    .setDefaultTopp(topP ?: DEFAULT_TOPP)
    .setDefaultTemperature(temperature ?: DEFAULT_TEMPERATURE)
    .addAllCompatibleAccelerators(accelerators.map { it.uppercase(Locale.ROOT) })
    .setSupportImage(vision)
    .setSupportAudio(audio)
    .setSupportThinking(thinking)
    .setSupportTools(tools)
    .setSupportSpeculativeDecoding(speculativeDecoding)
    .build()

  fun withDefaults(name: String?, defaults: ModelDefaults, preserveImplicitDefaults: Boolean = false): DiscoveredModel =
    when (defaults) {
      is ModelDefaults.Chat -> withChatDefaults(name, defaults.config, preserveImplicitDefaults)
      is ModelDefaults.Embedding -> withoutType(name, defaults).copy(
        maxTokens = defaults.config.defaultMaxTokens.takeIf { it > 0 },
        vectorSize = defaults.config.defaultVectorSize.takeIf { it > 0 },
        embedding = defaults.config.sizes,
      )
      is ModelDefaults.SpeechToText -> withoutType(name, defaults).copy(speechToText = speechToText ?: SpeechToTextInfo())
      is ModelDefaults.TextToSpeech -> withoutType(name, defaults).copy(
        textToSpeech = TextToSpeechInfo.of(defaults.config.voices),
        voice = defaults.config.defaultVoice.takeIf { it.isNotEmpty() },
        speed = defaults.config.defaultSpeed.takeIf { it > 0 },
      )
    }

  /** The caller adds the values of the new type. */
  private fun withoutType(name: String?, defaults: ModelDefaults) = copy(
    displayName = name,
    accelerators = defaults.accelerators.map { it.trim().lowercase(Locale.ROOT) },
    maxTokens = null, embedding = null, vectorSize = null, speechToText = null, textToSpeech = null, voice = null, speed = null,
  )

  private fun withChatDefaults(name: String?, config: LlmConfig, preserveImplicitDefaults: Boolean): DiscoveredModel {
    val previous = if (preserveImplicitDefaults) toLlmConfig() else null
    // Saving another field must not turn a legacy implicit default into an explicit limit.
    return withoutType(name, ModelDefaults.Chat(config)).copy(
      maxTokens = if (config.defaultMaxTokens == previous?.defaultMaxTokens) maxTokens else config.defaultMaxTokens,
      topK = if (config.defaultTopk == previous?.defaultTopk) topK else config.defaultTopk,
      topP = if (config.defaultTopp == previous?.defaultTopp) topP else config.defaultTopp,
      temperature = if (config.defaultTemperature == previous?.defaultTemperature) temperature else config.defaultTemperature,
      vision = config.supportImage,
      audio = config.supportAudio,
      thinking = config.supportThinking,
      tools = config.supportTools,
      speculativeDecoding = config.supportSpeculativeDecoding,
    )
  }

  fun toAllowedModel(): AllowedModel {
    require(isValidHuggingFaceModelId(repository))
    require(isSupportedHuggingFaceFile(path))
    require(revision.matches(Regex("[a-fA-F0-9]{40}")))
    require(size > 0)
    require(runCatching { UUID.fromString(localId) }.isSuccess)
    require(accelerators.isNotEmpty() && accelerators.all { it in setOf("cpu", "gpu", "npu") })
    // Keep existing Hugging Face IDs stable while separating ModelScope identities.
    val identity = "$repository\u0000$path\u0000$localId" +
      if (provider == DiscoveredProvider.MODELSCOPE) "\u0000modelscope" else ""
    val digest = MessageDigest.getInstance("SHA-256")
      .digest(identity.toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    return AllowedModel(
      name = "${repository.substringAfter('/')}-${digest.take(12)}",
      modelId = repository,
      modelFile = "${provider.filePrefix}-$digest.litertlm",
      commitHash = revision,
      description = "$repository — $path",
      sizeInBytes = size,
      displayName = displayName,
      defaultConfig = DefaultConfig(
        accelerators = accelerators.distinct().joinToString(","),
        maxTokens = maxTokens,
        maxContextLength = maxTokens?.takeIf { it > MIN_MAX_TOKENS },
        topK = topK, topP = topP, temperature = temperature, vectorSize = vectorSize, voice = voice, speed = speed,
      ),
      url = when (provider) {
        DiscoveredProvider.HUGGING_FACE -> huggingFaceFileUrl(repository, revision, path)
        DiscoveredProvider.MODELSCOPE -> modelScopeFileUrl(repository, revision, path, modelScopeSite)
      },
      llmSupportImage = vision,
      llmSupportAudio = audio,
      llmSupportThinking = thinking,
      llmSupportTools = tools,
      llmSupportSpeculativeDecoding = speculativeDecoding,
      embedding = embedding,
      speechToText = speechToText,
      textToSpeech = textToSpeech,
    )
  }
}

internal data class DiscoveredModelEntry(val record: DiscoveredModel, val allowed: AllowedModel)

/** Owns downloaded-model metadata independently of user-managed model sources. */
internal class DiscoveredModels(
  private val directory: File,
  private val provider: DiscoveredProvider = DiscoveredProvider.HUGGING_FACE,
) {
  private val json = Json { ignoreUnknownKeys = true }
  private val file = File(directory, provider.catalogFile)

  fun readEntries(): List<DiscoveredModelEntry> = synchronized(lock) { readLocked() }

  fun read(): List<DiscoveredModel> = readEntries().map { it.record }

  fun addConfiguredFile(
    repository: String,
    path: String,
    revision: String,
    size: Long,
    info: ImportedModel,
    site: ModelScopeSite = ModelScopeSite.CHINA,
  ): String? {
    val model = DiscoveredModel(
      repository = repository,
      path = path,
      revision = revision,
      size = size,
      provider = provider,
      modelScopeSite = site,
    ).withDefaults(info.displayName, info.defaults)
    return if (add(model)) model.toAllowedModel().name else null
  }

  /** A selection remains pinned to its original revision when added again. */
  fun add(model: DiscoveredModel): Boolean = synchronized(lock) {
    require(model.provider == provider)
    model.toAllowedModel()
    val entries = readLocked().map { it.record }
    if (entries.any { it.repository == model.repository && it.path == model.path && it.modelScopeSite == model.modelScopeSite }) return false
    writeLocked(entries + model)
    true
  }

  fun remove(modelName: String): Boolean = synchronized(lock) {
    val entries = readLocked()
    val remaining = entries.filterNot { it.allowed.name == modelName }
    if (remaining.size == entries.size) return false
    writeLocked(remaining.map { it.record })
    true
  }

  fun updateDefaults(expected: DiscoveredModelEntry, name: String, defaults: ModelDefaults): Boolean = synchronized(lock) {
    val entries = readLocked()
    val index = entries.indexOfFirst { it.allowed.name == expected.allowed.name }
    check(index >= 0) { "Discovered model is no longer registered" }
    val current = entries[index].record
    check(current == expected.record) { "Discovered model defaults changed while editing" }
    val displayName = if (name == (current.displayName ?: expected.allowed.name)) current.displayName else name
    val updated = current.withDefaults(displayName, defaults, preserveImplicitDefaults = true)
    if (updated == current) return false
    updated.toAllowedModel()
    writeLocked(entries.mapIndexed { i, entry -> if (i == index) updated else entry.record })
    true
  }

  private fun writeLocked(entries: List<DiscoveredModel>) {
    val encoded = json.encodeToString(entries).toByteArray(Charsets.UTF_8)
    require(encoded.size <= MAX_ALLOWLIST_RESPONSE_BYTES) { "${provider.sourceId} catalog is too large" }
    val temporary = File.createTempFile("${provider.filePrefix}-catalog-", ".tmp", directory)
    try {
      temporary.writeBytes(encoded)
      Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
      temporary.delete()
    }
  }

  private fun readLocked(): List<DiscoveredModelEntry> {
    if (!file.exists()) return emptyList()
    require(file.length() <= MAX_ALLOWLIST_RESPONSE_BYTES) { "${provider.sourceId} catalog is too large" }
    return json.decodeFromString<List<DiscoveredModel>>(file.readText()).map { record ->
      require(record.provider == provider)
      DiscoveredModelEntry(record, record.toAllowedModel())
    }
  }

  companion object { private val lock = Any() }
}
