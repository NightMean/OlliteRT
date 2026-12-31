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
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.data.repository.DefaultDiscoveredModelsRepository
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.proto.LlmConfig

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiscoveredModelsTest {
  @get:Rule val temporary = TemporaryFolder()
  private fun model(path: String = "nested/model file.litertlm") = DiscoveredModel(
    repository = "author/model", path = path, revision = "a".repeat(40), size = 123,
    vision = true, accelerators = listOf("cpu", "gpu"),
  )

  private fun DiscoveredModel.chatConfig() = (toDefaults() as ModelDefaults.Chat).config

  @Test fun legacyHuggingFaceCatalogKeepsIdentity() {
    val directory = temporary.newFolder()
    val id = "c2fc03b7-086f-4419-a966-0cc28c89cf02"
    val expected = model("model.litertlm").copy(localId = id, vision = false, accelerators = listOf("cpu"))
    File(directory, "huggingface_models.json").writeText(
      """[{"repository":"author/model","path":"model.litertlm","revision":"${"a".repeat(40)}","size":123,"localId":"$id"}]"""
    )
    val restored = DiscoveredModels(directory).read().single()
    assertEquals(expected, restored)
    assertEquals(expected.toAllowedModel().name, restored.toAllowedModel().name)
  }

  @Test fun modelScopeAndHuggingFaceSelectionsAreIsolatedAndReachServerCatalog() {
    val directory = temporary.newFolder()
    val huggingFace = model()
    val modelScope = huggingFace.copy(provider = DiscoveredProvider.MODELSCOPE)
    val hfStore = DiscoveredModels(directory)
    val msStore = DiscoveredModels(directory, DiscoveredProvider.MODELSCOPE)
    assertTrue(hfStore.add(huggingFace))
    assertTrue(msStore.add(modelScope))
    assertThrows(IllegalArgumentException::class.java) { hfStore.add(modelScope) }
    assertEquals(listOf(huggingFace), DiscoveredModels(directory).read())
    assertEquals(listOf(modelScope), DiscoveredModels(directory, DiscoveredProvider.MODELSCOPE).read())
    val allowed = modelScope.toAllowedModel()
    assertNotEquals(huggingFace.toAllowedModel().name, allowed.name)
    assertTrue(allowed.url!!.startsWith("$MODELSCOPE_BASE_URL/api/v1/models/"))
    assertTrue(allowed.modelFile.startsWith("ms-"))
    assertEquals("$MODELSCOPE_BASE_URL/models/author/model", allowed.toModel(soc = "test-soc").learnMoreUrl)
    assertEquals(setOf(huggingFace.toAllowedModel().name, allowed.name), ModelCatalogMerger(directory).load().map { it.name }.toSet())
    assertTrue(msStore.remove(allowed.name))
    assertEquals(listOf(huggingFace), hfStore.read())
  }

  @Test fun corruptModelScopeCatalogDoesNotHideHuggingFaceModels() {
    val directory = temporary.newFolder()
    val huggingFace = model()
    DiscoveredModels(directory).add(huggingFace)
    File(directory, "modelscope_models.json").writeText("broken")
    val failures = mutableListOf<String>()
    val result = ModelCatalogMerger(directory, onError = { source, _ -> failures.add(source) }).load()
    assertEquals(listOf(huggingFace.toAllowedModel().name), result.map { it.name })
    assertEquals(listOf("modelscope-models"), failures)
  }

  @Test fun modelScopeSitesPersistSeparatelyAndOldRecordsStayOnChina() {
    val directory = temporary.newFolder()
    val china = model().copy(provider = DiscoveredProvider.MODELSCOPE)
    val international = china.copy(localId = java.util.UUID.randomUUID().toString(), modelScopeSite = ModelScopeSite.INTERNATIONAL)
    val store = DiscoveredModels(directory, DiscoveredProvider.MODELSCOPE)
    assertTrue(store.add(china))
    assertTrue(store.add(international))
    val restored = DiscoveredModels(directory, DiscoveredProvider.MODELSCOPE).read()
    assertEquals(listOf(china, international), restored)
    assertTrue(restored[0].toAllowedModel().url!!.startsWith(ModelScopeSite.CHINA.baseUrl))
    val allowed = restored[1].toAllowedModel()
    assertTrue(allowed.url!!.startsWith(ModelScopeSite.INTERNATIONAL.baseUrl))
    assertEquals("${ModelScopeSite.INTERNATIONAL.baseUrl}/models/author/model", allowed.toModel(soc = "test").learnMoreUrl)
  }

  @Test fun aBrokenRegistryOnlyFallsBackForCatalogReads() {
    val directory = temporary.newFolder()
    val huggingFace = model()
    val modelScope = model().copy(provider = DiscoveredProvider.MODELSCOPE)
    DiscoveredModels(directory).add(huggingFace)
    DiscoveredModels(directory, DiscoveredProvider.MODELSCOPE).add(modelScope)
    val repository = DefaultDiscoveredModelsRepository { directory }

    val cached = repository.load(DiscoveredProvider.HUGGING_FACE).entries
    assertEquals(huggingFace, cached.single().record)
    File(directory, DiscoveredProvider.HUGGING_FACE.catalogFile).writeText("broken")

    val failedSnapshot = repository.load(DiscoveredProvider.HUGGING_FACE)
    assertEquals(cached, failedSnapshot.entries)
    assertTrue(failedSnapshot.failure != null)
    assertThrows(IllegalArgumentException::class.java) { repository.read(DiscoveredProvider.HUGGING_FACE) }
    assertEquals(modelScope, repository.load(DiscoveredProvider.MODELSCOPE).entries.single().record)
  }

  @Test fun registryRemovalInvalidatesOnlyItsProviderSnapshot() {
    val directory = temporary.newFolder()
    val huggingFace = model()
    val modelScope = model().copy(provider = DiscoveredProvider.MODELSCOPE)
    DiscoveredModels(directory).add(huggingFace)
    DiscoveredModels(directory, DiscoveredProvider.MODELSCOPE).add(modelScope)
    val repository = DefaultDiscoveredModelsRepository { directory }
    val identity = repository.load(DiscoveredProvider.HUGGING_FACE).entries.single().allowed.name
    repository.load(DiscoveredProvider.MODELSCOPE)

    assertTrue(repository.remove(DiscoveredProvider.HUGGING_FACE, identity, "model-files") { })
    assertEquals(mapOf(DiscoveredProvider.HUGGING_FACE to 1L), repository.revisions.value)
    File(directory, DiscoveredProvider.HUGGING_FACE.catalogFile).writeText("broken")
    assertTrue(repository.load(DiscoveredProvider.HUGGING_FACE).entries.isEmpty())
    assertEquals(modelScope, repository.load(DiscoveredProvider.MODELSCOPE).entries.single().record)
  }

  @Test fun successfulImportPublishesARevisionAndDuplicateDoesNot() {
    val directory = temporary.newFolder()
    val registry = DefaultDiscoveredModelsRepository { directory }
    val provider = DiscoveredProvider.MODELSCOPE
    val repoFile = model()
    val config = ImportedModel.newBuilder()
      .setLlmConfig(LlmConfig.newBuilder().addCompatibleAccelerators("CPU"))
      .build()
    fun import() = registry.add(
      provider, repoFile.repository, repoFile.path, repoFile.revision, repoFile.size, config, ModelScopeSite.INTERNATIONAL,
    )

    val name = checkNotNull(import())
    assertEquals(mapOf(provider to 1L), registry.revisions.value)
    assertEquals(name, registry.read(provider).single().allowed.name)
    assertEquals(null, import())
    assertEquals(mapOf(provider to 1L), registry.revisions.value)
  }

  @Test fun selectedFilesSurviveRestartAndHaveDistinctIdentity() {
    val directory = temporary.newFolder()
    val store = DiscoveredModels(directory)
    val first = model()
    val second = model("other/model file.litertlm")
    assertTrue(store.add(first))
    assertTrue(store.add(second))
    assertFalse(store.add(first.copy(revision = "b".repeat(40))))

    assertEquals(listOf(first, second), DiscoveredModels(directory).read())
    val firstAllowed = first.toAllowedModel()
    val secondAllowed = second.toAllowedModel()
    assertNotEquals(firstAllowed.name, secondAllowed.name)
    assertNotEquals(firstAllowed.modelFile, secondAllowed.modelFile)
    assertTrue(firstAllowed.url!!.contains("/nested/model%20file.litertlm"))
    assertEquals("cpu,gpu", firstAllowed.defaultConfig.accelerators)
    assertEquals(true, firstAllowed.llmSupportImage)
  }

  @Test fun defaultsEditReachesServerCatalogAndPreservesThePinnedDownload() {
    val directory = temporary.newFolder()
    val provider = DiscoveredProvider.HUGGING_FACE
    val original = model().copy(displayName = "Custom name", topK = 42, accelerators = listOf("cpu", "npu"))
    val other = model("other.litertlm")
    val store = DiscoveredModels(directory, provider)
    store.add(original)
    store.add(other)
    val registry = DefaultDiscoveredModelsRepository { directory }
    val entry = registry.load(provider).entries.first()
    val before = entry.allowed
    val capabilities = setOf(ModelCapability.AUDIO, ModelCapability.THINKING, ModelCapability.TOOLS, ModelCapability.SPECULATIVE_DECODING)
    val edited = original.chatConfig().toBuilder()
      .setDefaultMaxTokens(2048)
      .setDefaultTopk(55)
      .setDefaultTopp(0.8f)
      .setDefaultTemperature(0.6f)
      .addCompatibleAccelerators("GPU")
      .setSupportImage(false)
      .setSupportAudio(true)
      .setSupportThinking(true)
      .setSupportTools(true)
      .setSupportSpeculativeDecoding(true)
      .build()
      .let(ModelDefaults::Chat)
    var configResets = 0

    registry.updateDefaults(entry, "Updated-name", edited) { configResets++ }
    val current = registry.read(provider).first()
    registry.updateDefaults(current, "Updated-name", edited) { configResets++ }
    assertThrows(IllegalStateException::class.java) {
      registry.updateDefaults(entry, "Stale-name", edited) { configResets++ }
    }
    assertEquals(mapOf(provider to 1L), registry.revisions.value)
    assertEquals(2, configResets)

    val entries = ModelCatalogMerger(directory).load().associateBy { it.name }
    val after = entries.getValue(before.name)
    assertEquals(before.copy(displayName = "Updated-name", defaultConfig = before.defaultConfig.copy(
      accelerators = "cpu,npu,gpu", maxTokens = 2048, maxContextLength = 2048, topK = 55, topP = 0.8f, temperature = 0.6f,
    ), llmSupportImage = false, llmSupportAudio = true, llmSupportThinking = true,
      llmSupportTools = true, llmSupportSpeculativeDecoding = true), after)
    assertEquals(capabilities + ModelCapability.NPU, after.toModel(soc = "test-soc").capabilities)
    assertEquals(other.toAllowedModel(), entries.getValue(other.toAllowedModel().name))

    assertTrue(registry.remove(provider, before.name, "model-files") {})
    assertThrows(IllegalStateException::class.java) {
      registry.updateDefaults(current, "Removed-name", edited) { configResets++ }
    }
    assertEquals(2, configResets)
    assertEquals(mapOf(provider to 2L), registry.revisions.value)
    assertEquals(listOf(other), store.read())
  }

  @Test fun embeddingModelKeepsItsSizesAfterRestartAndEdit() {
    val directory = temporary.newFolder()
    val provider = DiscoveredProvider.HUGGING_FACE
    val sizes = EmbeddingSizes(maxTokens = listOf(256, 2048), vectorSizes = listOf(128, 768))
    DefaultDiscoveredModelsRepository { directory }.add(
      provider, "author/model", "model.litertlm", "a".repeat(40), 123,
      ImportedModel.newBuilder().setFileName("model.litertlm")
        .setEmbeddingConfig(embeddingConfigOf(sizes, listOf("GPU", "CPU"))).build(),
      ModelScopeSite.CHINA,
    )

    val registry = DefaultDiscoveredModelsRepository { directory }
    val entry = registry.read(provider).single()
    registry.updateDefaults(entry, "Embedder", ModelDefaults.Embedding(embeddingConfigOf(sizes, listOf("CPU"), 256, 128))) {}

    val model = ModelCatalogMerger(directory).load().single().toModel(soc = "test-soc")
    assertTrue(model.isEmbedding)
    assertEquals(sizes, model.embeddingSizes)
    assertEquals(mapOf("max_tokens" to 256, "vector_size" to 128, "accelerator" to "CPU"), model.configs.associate { it.key.id to it.defaultValue })
  }

  @Test fun textToSpeechModelKeepsItsVoicesAfterRestartAndEdit() {
    val directory = temporary.newFolder()
    val provider = DiscoveredProvider.HUGGING_FACE
    val voices = listOf(Voice("af_heart", "en-US"), Voice("somebody_new"), Voice("bf_emma", "en-GB"))
    DefaultDiscoveredModelsRepository { directory }.add(
      provider, "author/model", "model.litertlm", "a".repeat(40), 123,
      ImportedModel.newBuilder().setFileName("model.litertlm").build()
        .withDefaults(ModelDefaults.TextToSpeech(textToSpeechConfigOf(voices, listOf("GPU", "CPU")))),
      ModelScopeSite.CHINA,
    )

    val registry = DefaultDiscoveredModelsRepository { directory }
    val entry = registry.read(provider).single()
    registry.updateDefaults(entry, "Speaker", ModelDefaults.TextToSpeech(textToSpeechConfigOf(voices, listOf("CPU"), "bf_emma", 1.5f))) {}

    val model = ModelCatalogMerger(directory).load().single().toModel(soc = "test-soc")
    assertEquals(ModelType.TEXT_TO_SPEECH, model.type)
    assertEquals(voices.toSet(), model.voices.toSet())
    assertEquals(mapOf("voice" to "bf_emma", "speed" to 1.5f, "accelerator" to "CPU"), model.configs.associate { it.key.id to it.defaultValue })
  }

  @Test fun editingLegacyModelPreservesImplicitContextLimit() {
    val directory = temporary.newFolder()
    val provider = DiscoveredProvider.MODELSCOPE
    val original = model().copy(provider = provider, modelScopeSite = ModelScopeSite.INTERNATIONAL)
    DiscoveredModels(directory, provider).add(original)
    val registry = DefaultDiscoveredModelsRepository { directory }
    val entry = registry.read(provider).single()

    registry.updateDefaults(entry, entry.allowed.name, ModelDefaults.Chat(original.chatConfig().toBuilder().setSupportTools(true).build())) {}

    val updated = registry.read(provider).single()
    assertEquals(original.copy(tools = true), updated.record)
    assertEquals(null, updated.allowed.defaultConfig.maxContextLength)
    assertEquals(entry.allowed.url, updated.allowed.url)
  }

  @Test fun selectedSettingsSurviveStorageAndReachCatalog() {
    val directory = temporary.newFolder()
    val entry = model().copy(displayName = "My model", maxTokens = 2048, topK = 42, topP = 0.8f,
      temperature = 0.6f, speculativeDecoding = true, accelerators = listOf("npu"))
    DiscoveredModels(directory).add(entry)
    val restored = DiscoveredModels(directory).read().single()
    val allowed = restored.toAllowedModel()
    assertEquals(entry, restored)
    assertEquals("My model", allowed.displayName)
    assertEquals(2048, allowed.defaultConfig.maxTokens)
    assertEquals(2048, allowed.defaultConfig.maxContextLength)
    assertEquals(42, allowed.defaultConfig.topK)
    assertEquals(0.8f, allowed.defaultConfig.topP!!, 0f)
    assertEquals(0.6f, allowed.defaultConfig.temperature!!, 0f)
    assertEquals(true, allowed.llmSupportSpeculativeDecoding)
    assertEquals("npu", allowed.defaultConfig.accelerators)
    val built = allowed.toModel(soc = "test-soc")
    assertEquals("My model", built.displayName)
    assertEquals(2048, built.llmMaxToken)
    assertTrue(built.capabilities.contains(com.ollitert.llm.server.data.model.ModelCapability.SPECULATIVE_DECODING))
    assertFalse(built.configs.any { it.key == com.ollitert.llm.server.data.prefs.ConfigKeys.TOPK })
  }

  @Test fun catalogMergerKeepsLocalFilesEvenWhenOfficialRepositoryHasSameId() {
    val directory = temporary.newFolder()
    val first = model()
    val second = model("second.litertlm")
    val store = DiscoveredModels(directory)
    store.add(first)
    store.add(second)
    val bundled = """{"models":[{"name":"Official","modelId":"author/model","modelFile":"official.litertlm","description":"","sizeInBytes":1,"defaultConfig":{}}]}"""
    val merger = ModelCatalogMerger(directory, assetReader = { bundled })
    assertEquals(setOf("Official", first.toAllowedModel().name, second.toAllowedModel().name), merger.load().map { it.name }.toSet())

    assertTrue(store.remove(first.toAllowedModel().name))
    assertFalse(store.remove(first.toAllowedModel().name))
    assertEquals(setOf("Official", second.toAllowedModel().name), merger.load().map { it.name }.toSet())
    val readded = model()
    assertTrue(store.add(readded))
    assertNotEquals(first.toAllowedModel().modelFile, readded.toAllowedModel().modelFile)
  }

  @Test fun invalidOrCorruptRecordsAreNeverOverwritten() {
    val directory = temporary.newFolder()
    val store = DiscoveredModels(directory)
    assertThrows(IllegalArgumentException::class.java) { store.add(model("../escape.litertlm")) }
    assertThrows(IllegalArgumentException::class.java) { store.add(model().copy(accelerators = emptyList())) }
    val catalog = File(directory, "huggingface_models.json")
    catalog.writeText("invalid")
    assertThrows(Exception::class.java) { store.add(model()) }
    assertEquals("invalid", catalog.readText())
  }

  @Test fun mergerRetainsLastValidLocalCatalogOnReadFailure() {
    val directory = temporary.newFolder()
    val entry = model()
    DiscoveredModels(directory).add(entry)
    val errors = mutableListOf<String>()
    val merger = ModelCatalogMerger(directory, onError = { source, _ -> errors.add(source) })
    assertEquals(listOf(entry.toAllowedModel().name), merger.load().map { it.name })
    File(directory, "huggingface_models.json").writeText("broken")
    assertEquals(listOf(entry.toAllowedModel().name), merger.load().map { it.name })
    assertEquals(listOf("huggingface-models"), errors)
  }
}
