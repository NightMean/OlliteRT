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

import com.ollitert.llm.server.data.model.isThinkingEnabled
import com.ollitert.llm.server.data.model.maxContextTokens
import com.ollitert.llm.server.data.prefs.MIN_MAX_TOKENS
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.proto.LlmConfig
import org.junit.Assert.assertEquals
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
