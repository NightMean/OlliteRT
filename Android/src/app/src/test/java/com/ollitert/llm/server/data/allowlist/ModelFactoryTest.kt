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

import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.data.model.isThinkingEnabled
import com.ollitert.llm.server.data.model.maxContextTokens
import com.ollitert.llm.server.data.prefs.MIN_MAX_TOKENS
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.proto.LlmConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class ModelFactoryTest {
  @Test
  fun buildImportedModelSeparatesLogicalIdentityFromStorageFile() {
    val model = ModelFactory.buildImportedModel(
      ImportedModel.newBuilder()
        .setFileName("Qwen3.5-2B_int8.litertlm")
        .setLlmConfig(importedLlmConfig())
        .build(),
    )

    assertEquals("Qwen3.5-2B_int8", model.name)
    assertEquals("Qwen3.5-2B_int8", model.displayName)
    assertEquals("__imports/Qwen3.5-2B_int8.litertlm", model.downloadFileName)
    assertEquals("Qwen3.5-2B_int8.litertlm", model.prefsKey)
  }

  @Test
  fun buildImportedModelKeepsCustomDisplayNameSeparateFromLogicalIdentity() {
    val model = ModelFactory.buildImportedModel(
      ImportedModel.newBuilder()
        .setFileName("Qwen3.5-2B_int8.litertlm")
        .setDisplayName("My Qwen")
        .setLlmConfig(importedLlmConfig())
        .build(),
    )

    assertEquals("Qwen3.5-2B_int8", model.name)
    assertEquals("My Qwen", model.displayName)
  }

  @Test
  fun buildAllowedModelPrefersNamedImportOverrideWhenPresent() {
    val importsDir = createTempDirectory(prefix = "imports-dir").toFile()
    try {
      File(importsDir, "Gemma3-1B-IT.litertlm").writeText("stub")

      val model =
        ModelFactory.buildAllowedModel(
          allowedModel = allowedModel(name = "Gemma3-1B-IT"),
          importsDir = importsDir,
        )

      assertEquals(
        File(importsDir, "Gemma3-1B-IT.litertlm").absolutePath,
        model.localModelFilePathOverride,
      )
    } finally {
      importsDir.deleteRecursively()
    }
  }

  private fun allowedModel(name: String): AllowedModel {
    return AllowedModel(
      name = name,
      modelId = "google/$name",
      modelFile = "$name.litertlm",
      description = "test model",
      sizeInBytes = 1L,
      defaultConfig = DefaultConfig(),
    )
  }

  private fun importedLlmConfig(maxTokens: Int = 1_024): LlmConfig = LlmConfig.newBuilder()
    .addCompatibleAccelerators("CPU")
    .setDefaultMaxTokens(maxTokens)
    .build()

  @Test
  fun modelWithoutAContextLimitKeepsItsMaxTokens() {
    // The smallest size gives the model no limit to choose from, so its config is a text label.
    val model = ModelFactory.buildImportedModel(
      ImportedModel.newBuilder()
        .setFileName("Tiny.litertlm")
        .setLlmConfig(importedLlmConfig(maxTokens = MIN_MAX_TOKENS))
        .build(),
    )
    assertEquals(MIN_MAX_TOKENS, model.maxContextTokens)

    ModelFactory.applyInferenceConfig(model, mapOf("max_tokens" to 2_048))
    assertEquals(2_048, model.maxContextTokens)
  }

  @Test
  fun embeddingModelIgnoresASavedSizeThatItDoesNotHave() {
    fun modelWith(sizes: EmbeddingSizes) = ModelFactory.buildImportedModel(
      ImportedModel.newBuilder().setFileName("Embedder.litertlm")
        .setEmbeddingConfig(embeddingConfigOf(sizes, listOf("CPU"))).build(),
    ).also { ModelFactory.applyInferenceConfig(it, mapOf("max_tokens" to 767, "vector_size" to 256.0)) }

    val model = modelWith(EmbeddingSizes(maxTokens = listOf(512, 1024, 2048, 8192), vectorSizes = listOf(256, 768)))
    assertEquals(1024, model.configValues["max_tokens"])
    assertEquals(256, model.configValues["vector_size"])
    // Without known sizes, nothing proves that the saved value is wrong.
    assertEquals(767, modelWith(EmbeddingSizes()).configValues["max_tokens"])
  }

  @Test
  fun textToSpeechModelKeepsOnlyVoicesThatItHas() {
    val voices = listOf(Voice("af_bella", "en-US"), Voice("bf_emma", "en-GB"))
    val chosen = ModelDefaults.TextToSpeech(textToSpeechConfigOf(voices, listOf("CPU"), voice = "bf_emma", speed = 1.5f))
    fun fileWith(voices: List<Voice>) = ModelFileTarget.Portable(content = ModelFileContent.TextToSpeech(voices))
    // A chat import from an older app version gets its real type from the file.
    val corrected = ModelDefaults.Chat(importedLlmConfig()).correctedBy(fileWith(voices)) as ModelDefaults.TextToSpeech
    assertEquals("af_bella" to 1f, corrected.config.defaultVoice to corrected.config.defaultSpeed)
    assertEquals(chosen, chosen.correctedBy(fileWith(voices)))
    assertEquals("af_bella", (chosen.correctedBy(fileWith(voices.take(1))) as ModelDefaults.TextToSpeech).config.defaultVoice)

    fun modelWith(savedVoice: String) = ModelFactory.buildImportedModel(
      ImportedModel.newBuilder().setFileName("Kokoro.litertlm").build().withDefaults(chosen),
    ).also { ModelFactory.applyInferenceConfig(it, mapOf("voice" to savedVoice, "speed" to 2.0)) }
    assertEquals(ModelType.TEXT_TO_SPEECH to listOf("en-US", "en-GB"), modelWith("af_bella").let { it.type to it.languages })
    assertEquals("af_bella" to 2f, modelWith("af_bella").configValues.let { it["voice"] to it["speed"] })
    assertEquals("bf_emma", modelWith("af_gone").configValues["voice"])
  }

  @Test
  fun theFileDecidesTheModelTypeOfAnImport() {
    val sizes = EmbeddingSizes(maxTokens = listOf(256), vectorSizes = listOf(768))
    val chat = ModelDefaults.Chat(importedLlmConfig())
    val embedding = ModelDefaults.Embedding(embeddingConfigOf(EmbeddingSizes(), listOf("CPU")))
    val chatFile = ModelFileTarget.Portable()
    val embeddingFile = ModelFileTarget.Portable(content = ModelFileContent.Embedding(sizes))

    assertEquals(chat, chat.correctedBy(chatFile))
    for (chosen in listOf(chat, embedding)) {
      assertEquals(sizes, (chosen.correctedBy(embeddingFile) as ModelDefaults.Embedding).config.sizes)
      for (unchecked in listOf(null, ModelFileTarget.Unknown)) assertEquals(chosen, chosen.correctedBy(unchecked))
    }
    assertTrue(embedding.correctedBy(chatFile) is ModelDefaults.Chat)
    // NPU code runs nowhere else, and its context size is fixed.
    for (chosen in listOf(chat, embedding)) {
      val npuChat = (chosen.correctedBy(ModelFileTarget.UnnamedChip(contextTokens = 1280)) as ModelDefaults.Chat).config
      assertEquals(listOf("NPU") to 1280, npuChat.compatibleAcceleratorsList.toList() to npuChat.defaultMaxTokens)
      val npuEmbedding = chosen.correctedBy(ModelFileTarget.UnnamedChip(content = ModelFileContent.Embedding(sizes))) as ModelDefaults.Embedding
      assertEquals(listOf("NPU"), npuEmbedding.config.compatibleAcceleratorsList.toList())
    }
    // Sizes that the user added from the page of the model are not in the file.
    val custom = ModelDefaults.Embedding(embeddingConfigOf(sizes.copy(vectorSizes = listOf(256, 768)), listOf("CPU")))
    assertEquals(custom, custom.correctedBy(embeddingFile))
  }

  @Test
  fun npuModelKeepsTheSavedThinkingSetting() {
    val entry = allowedModel(name = "Gemma-NPU")
      .copy(defaultConfig = DefaultConfig(accelerators = "npu"), llmSupportThinking = true)
    for (saved in listOf(true, false)) {
      val model = entry.toModel(soc = "chip-a").apply { preProcess() }
      ModelFactory.applyInferenceConfig(model, mapOf("enable_thinking" to saved))
      assertEquals(saved, model.isThinkingEnabled)
    }
  }

  @Test
  fun npuFileKeepsTheContextSizeItWasCompiledFor() {
    val entry = allowedModel(name = "Gemma3-1B-IT").copy(
      defaultConfig = DefaultConfig(accelerators = "npu", maxTokens = 1_000, maxContextLength = 1_280),
      socToModelFiles = mapOf(
        "chip-b" to SocModelFile("b.litertlm", url = null, commitHash = null, sizeInBytes = null, maxContextLength = 4_096),
      ),
    )
    for ((soc, expected) in listOf("chip-a" to 1_280, "chip-b" to 4_096)) {
      val model = entry.toModel(soc = soc).apply { preProcess() }
      // A size that was saved earlier, for example through the API while the model was unloaded.
      ModelFactory.applyInferenceConfig(model, mapOf("max_tokens" to 32_000))

      assertEquals(expected, model.fixedContextTokens)
      assertEquals(expected, model.maxContextTokens)
    }
  }

  @Test
  fun partialSocEntryFallsBackToBaseFileMetadata() {
    // A SoC entry that only pins the commitHash must not produce sentinel
    // values ("-", negative sizes, null-interpolated URLs) for the rest.
    val model =
      allowedModel(name = "Gemma3-1B-IT").copy(
        commitHash = "basehash",
        socToModelFiles = mapOf(
          "test-soc" to SocModelFile(modelFile = null, url = null, commitHash = "sochash", sizeInBytes = null),
        ),
      ).toModel(soc = "test-soc")

    assertEquals("sochash", model.version)
    assertEquals("Gemma3-1B-IT.litertlm", model.downloadFileName)
    assertEquals(
      "https://huggingface.co/google/Gemma3-1B-IT/resolve/sochash/Gemma3-1B-IT.litertlm?download=true",
      model.url,
    )
    assertEquals(1L, model.sizeInBytes)
  }

  @Test
  fun emptySocCommitHashDoesNotMakeABrokenDownloadUrl() {
    val entry = allowedModel(name = "Gemma3-1B-IT").copy(commitHash = "basehash")
    fun modelFor(socFile: SocModelFile) =
      entry.copy(socToModelFiles = mapOf("test-soc" to socFile)).toModel(soc = "test-soc")

    val fromRepository = modelFor(SocModelFile(modelFile = "soc.litertlm", commitHash = ""))
    assertEquals("basehash", fromRepository.version)
    assertEquals(
      "https://huggingface.co/google/Gemma3-1B-IT/resolve/basehash/soc.litertlm?download=true",
      fromRepository.url,
    )

    // The file of a direct link does not belong to the revision of the entry.
    val directUrl = "https://example.com/soc.litertlm"
    val fromDirectUrl = modelFor(SocModelFile(modelFile = "soc.litertlm", url = directUrl, commitHash = ""))
    assertEquals("", fromDirectUrl.version)
    assertEquals(directUrl, fromDirectUrl.url)
  }

  @Test
  fun fullSocEntryOverridesAllFileFields() {
    val model =
      allowedModel(name = "Gemma3-1B-IT").copy(
        commitHash = "basehash",
        socToModelFiles = mapOf(
          "test-soc" to SocModelFile(
            modelFile = "soc.litertlm",
            url = null,
            commitHash = "sochash",
            sizeInBytes = 99L,
          ),
        ),
      ).toModel(soc = "test-soc")

    assertEquals("sochash", model.version)
    assertEquals("soc.litertlm", model.downloadFileName)
    assertEquals(
      "https://huggingface.co/google/Gemma3-1B-IT/resolve/sochash/soc.litertlm?download=true",
      model.url,
    )
    assertEquals(99L, model.sizeInBytes)
  }
}
