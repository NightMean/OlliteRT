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
import com.ollitert.llm.server.common.SemVer
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelFile
import com.ollitert.llm.server.data.model.Repository
import com.ollitert.llm.server.data.model.UnsupportedModelVariant
import com.ollitert.llm.server.data.model.repoCacheFilename
import com.ollitert.llm.server.data.repository.FakeProtoDataStoreRepository
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import java.io.IOException

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryManagerTest {

  @Test
  fun deduplicatesByModelIdFirstRepoWins() {
    val officialModels = listOf(makeAllowedModel("ModelA", modelId = "community/modelA"))
    val thirdPartyModels = listOf(makeAllowedModel("ModelA-Custom", modelId = "community/modelA"))
    val deduped = RepositoryManager.deduplicateAllowedModels(
      repoModels = listOf(officialModels, thirdPartyModels),
      repoNames = listOf("Official", "Community"),
    )
    assertEquals(1, deduped.size)
    assertEquals("Official", deduped[0].second)
  }

  @Test
  fun variantsAreKeptOnlyNextToTheParentOfTheirOwnSource() {
    val official = listOf(
      makeAllowedModel("Gemma-NPU", modelId = "community/gemma").copy(parentModelName = "Gemma"),
      makeAllowedModel("Gemma", modelId = "community/gemma"),
      makeAllowedModel("gemma-npu", modelId = "community/gemma").copy(parentModelName = "Gemma"),
      makeAllowedModel("Orphan", modelId = "community/orphan").copy(parentModelName = "Missing"),
    )
    val thirdParty = listOf(
      makeAllowedModel("Gemma", modelId = "community/gemma"),
      makeAllowedModel("Gemma-Other-NPU", modelId = "community/gemma").copy(parentModelName = "Gemma"),
    )
    val sameFolder = listOf(
      makeAllowedModel("Other", modelId = "someone/other"),
      makeAllowedModel("Gemma NPU", modelId = "someone/other").copy(parentModelName = "Other"),
    )
    val deduped = RepositoryManager.deduplicateAllowedModels(
      repoModels = listOf(official, thirdParty, sameFolder),
      repoNames = listOf("Official", "Community", "Someone"),
    )
    assertEquals(listOf("Gemma", "Gemma-NPU", "Orphan", "Other"), deduped.map { it.first.name })
  }

  @Test
  fun variantWithItsOwnModelIdFollowsTheFirstSourceRule() {
    val standalone = listOf(makeAllowedModel("Gemma-NPU", modelId = "community/gemma-npu"))
    val withParent = listOf(
      makeAllowedModel("Gemma", modelId = "community/gemma"),
      makeAllowedModel("Gemma-NPU", modelId = "community/gemma-npu").copy(parentModelName = "Gemma"),
    )
    fun merge(vararg sources: List<AllowedModel>) =
      RepositoryManager.deduplicateAllowedModels(sources.toList(), listOf("First", "Second"))
        .map { it.first.name to it.second }
    assertEquals(listOf("Gemma-NPU" to "First", "Gemma" to "Second"), merge(standalone, withParent))
    assertEquals(listOf("Gemma" to "First", "Gemma-NPU" to "First"), merge(withParent, standalone))
  }

  @Test
  fun loadAllKeepsVariantsForOtherChipsOnlyOnTheirParent() = runTest {
    val npu = makeAllowedModel("Gemma-NPU", modelId = "test/Gemma").copy(
      parentModelName = "Gemma",
      defaultConfig = DefaultConfig(accelerators = "npu"),
      socToModelFiles = mapOf("tensor g6" to SocModelFile("npu.litertlm", url = null, commitHash = null, sizeInBytes = 6)),
    )
    val repository = Repository(
      id = "custom", url = "http://test/list.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    )
    val dataStore = mockk<ProtoDataStoreRepository> { coEvery { readRepositories() } returns listOf(repository) }
    val loader = mockk<AllowlistLoader> {
      every { readFromDiskCache(repository.cacheFilename) } returns ModelAllowlist(models = listOf(makeAllowedModel("Gemma"), npu))
    }

    val models = RepositoryManager(dataStore, mockk(relaxed = true))
      .loadAll(appVersion = null, loader, modelFilter = { !it.isNpuOnly }).models

    assertEquals(listOf("Gemma"), models.map { it.name })
    assertEquals(listOf(UnsupportedModelVariant("tensor g6", 6)), models.single().unsupportedVariants)
  }

  @Test
  fun loadAllUsesTheEntryForThisAppVersionAndHidesOnlyMissingModels() = runTest {
    val old = makeAllowedModel("Gemma").copy(commitHash = "a".repeat(40), minAppVersion = "0.8.0", maxAppVersion = "0.9.7")
    val new = old.copy(commitHash = "b".repeat(40), minAppVersion = "0.9.8", maxAppVersion = null)
    val later = makeAllowedModel("Later").copy(minAppVersion = "0.9.9")
    val repository = Repository(
      id = "custom", url = "http://test/list.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    )
    val dataStore = mockk<ProtoDataStoreRepository> { coEvery { readRepositories() } returns listOf(repository) }
    val loader = mockk<AllowlistLoader> {
      every { readFromDiskCache(repository.cacheFilename) } returns ModelAllowlist(models = listOf(old, new, later))
    }

    for ((version, expected) in mapOf(SemVer(0, 9, 7) to old, SemVer(0, 9, 8) to new)) {
      val result = RepositoryManager(dataStore, mockk(relaxed = true)).loadAll(version, loader)

      assertEquals(listOf(expected.commitHash), result.models.map { it.version })
      assertEquals(1, result.droppedByVersionFilter)
      assertEquals("0.9.9", result.lowestRequiredVersion)
    }
  }

  @Test
  fun loadAllSkipsOnlyTheEntriesWithoutAUsableAccelerator() = runTest {
    fun entry(name: String, accelerators: String) =
      makeAllowedModel(name, modelId = "test/$name").copy(defaultConfig = DefaultConfig(accelerators = accelerators))
    val repository = Repository(
      id = "custom", url = "http://test/list.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    )
    val dataStore = mockk<ProtoDataStoreRepository> { coEvery { readRepositories() } returns listOf(repository) }
    val loader = mockk<AllowlistLoader> {
      every { readFromDiskCache(repository.cacheFilename) } returns ModelAllowlist(
        models = listOf(entry("Empty", ""), entry("Unknown", "vulkan"), entry("Upper", "GPU"), entry("Spaced", "cpu, gpu")),
      )
    }

    val models = RepositoryManager(dataStore, mockk(relaxed = true)).loadAll(appVersion = null, loader).models

    assertEquals(
      mapOf("Upper" to setOf(Accelerator.GPU), "Spaced" to setOf(Accelerator.CPU, Accelerator.GPU)),
      models.associate { it.name to it.accelerators.toSet() },
    )
  }

  /** Uses numeric addresses only, so the test asks no name server. */
  @Test
  fun onlyModelsWithAPublicHttpLinkAreMarkedAsRefused() = runTest {
    fun entry(name: String, url: String?) = makeAllowedModel(name, modelId = "test/$name").copy(url = url)
    val refused = listOf(entry("Public", "http://8.8.8.8/a.litertlm"), entry("Same-Host", "HTTP://8.8.8.8/b.litertlm"))
    val usable = listOf(
      entry("Own-Network", "http://192.168.1.5/a.litertlm"), entry("Https", "https://8.8.8.8/a.litertlm"), entry("Default", null),
    )
    val list = ModelAllowlist(models = refused + usable)
    val repository = Repository(
      id = "custom", url = "http://test/list.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    )
    val dataStore = mockk<ProtoDataStoreRepository> { coEvery { readRepositories() } returns listOf(repository) }
    val loader = mockk<AllowlistLoader> { every { readFromDiskCache(repository.cacheFilename) } returns list }

    val models = RepositoryManager(dataStore, mockk(relaxed = true)).loadAll(appVersion = null, loader).models

    assertEquals(refused.map { it.name }, models.filter { it.downloadRefused }.map { it.name })
    assertFalse(list.hasOnlyRefusedDownloads())
    assertTrue(ModelAllowlist(models = refused).hasOnlyRefusedDownloads())
  }

  @Test
  fun unsupportedVariantsListsOnlyNpuFilesForOtherChips() {
    val parent = makeAllowedModel("Gemma")
    fun file(size: Long?) = SocModelFile("npu.litertlm", url = null, commitHash = null, sizeInBytes = size)
    val npu = makeAllowedModel("Gemma-NPU").copy(
      parentModelName = "Gemma",
      defaultConfig = DefaultConfig(accelerators = "npu"),
      socToModelFiles = mapOf("tensor g5" to file(5), "tensor g6" to file(null)),
    )
    val gpu = npu.copy(name = "Gemma-GPU", defaultConfig = DefaultConfig(accelerators = "gpu,npu"))
    assertEquals(
      listOf(UnsupportedModelVariant("tensor g6", npu.sizeInBytes)),
      unsupportedVariantsOf(parent, listOf(parent, npu, gpu, npu.copy(parentModelName = "Other")), soc = "tensor g5"),
    )
  }

  @Test
  fun differentModelIdsArePreserved() {
    val officialModels = listOf(makeAllowedModel("Gemma3", modelId = "community/gemma3"))
    val thirdPartyModels = listOf(makeAllowedModel("CustomLLM", modelId = "user/custom"))
    val deduped = RepositoryManager.deduplicateAllowedModels(
      repoModels = listOf(officialModels, thirdPartyModels),
      repoNames = listOf("Official", "Community"),
    )
    assertEquals(2, deduped.size)
  }

  @Test
  fun displayNameCollisionAppendsRepoNameToAllDuplicates() {
    val models = listOf(
      Model(name = "Gemma3", sourceRepository = "Official"),
      Model(name = "Gemma3", sourceRepository = "MyRepo"),
    )
    val result = RepositoryManager.disambiguateDisplayNames(models)
    assertEquals(2, result.size)
    assertEquals("Gemma3", result[0].name)
    assertEquals("Gemma3", result[1].name)
    assertEquals("Gemma3 (Official)", result[0].displayName)
    assertEquals("Gemma3 (MyRepo)", result[1].displayName)
  }

  @Test
  fun noCollisionWhenNamesAreDifferent() {
    val models = listOf(
      Model(name = "Gemma3-1B", sourceRepository = "Official"),
      Model(name = "Gemma3-4B", sourceRepository = "Community"),
    )
    val result = RepositoryManager.disambiguateDisplayNames(models)
    assertEquals("Gemma3-1B", result[0].name)
    assertEquals("Gemma3-4B", result[1].name)
    assertEquals("", result[0].displayName)
    assertEquals("", result[1].displayName)
  }

  @Test
  fun disambiguateWithEmptySourceRepositoryUsesUnknownFallback() {
    val models = listOf(
      Model(name = "Gemma3", sourceRepository = "Official"),
      Model(name = "Gemma3", sourceRepository = ""),
    )
    val result = RepositoryManager.disambiguateDisplayNames(models)
    assertEquals("Gemma3 (Official)", result[0].displayName)
    assertEquals("Gemma3 (Unknown)", result[1].displayName)
  }

  @Test
  fun deduplicatesPropagatesRepoIds() {
    val officialModels = listOf(makeAllowedModel("Gemma3", modelId = "community/gemma3"))
    val thirdPartyModels = listOf(makeAllowedModel("CustomLLM", modelId = "user/custom"))
    val deduped = RepositoryManager.deduplicateAllowedModels(
      repoModels = listOf(officialModels, thirdPartyModels),
      repoNames = listOf("Official", "Community"),
      repoIds = listOf("official", "uuid-123"),
    )
    assertEquals(2, deduped.size)
    assertEquals("official", deduped[0].third)
    assertEquals("uuid-123", deduped[1].third)
  }

  @Test
  fun emptyRepoListReturnsEmptyMerge() {
    val deduped = RepositoryManager.deduplicateAllowedModels(
      repoModels = emptyList(),
      repoNames = emptyList(),
    )
    assertTrue(deduped.isEmpty())
  }

  @Test
  fun validateDownloadFileNameRejectsPathSeparators() {
    assertTrue(RepositoryManager.isValidDownloadFileName("model.litertlm"))
    assertTrue(RepositoryManager.isValidDownloadFileName("model-v2.litertlm"))
    assertFalse(RepositoryManager.isValidDownloadFileName(""))
    assertFalse(RepositoryManager.isValidDownloadFileName("   "))
    assertFalse(RepositoryManager.isValidDownloadFileName("."))
    assertFalse(RepositoryManager.isValidDownloadFileName(".."))
    assertFalse(RepositoryManager.isValidDownloadFileName("../evil.bin"))
    assertFalse(RepositoryManager.isValidDownloadFileName("path/to/file.bin"))
    assertFalse(RepositoryManager.isValidDownloadFileName("path\\to\\file.bin"))
    assertFalse(RepositoryManager.isValidDownloadFileName("bad\u0000name.bin"))
  }

  @Test
  fun loadAllRejectsTraversalInCommitHashSocFilesAndUpdatableFiles() = runTest {
    val valid = makeAllowedModel("Valid", modelId = "test/valid").copy(
      commitHash = "abc123",
      socToModelFiles = mapOf("tensor g5" to SocModelFile(modelFile = "soc.litertlm", commitHash = "def456")),
      updatableModelFiles = listOf(ModelFile(fileName = "old.litertlm", commitHash = "old123")),
      localModelFilePathOverride = "/etc/passwd",
    )
    val emptyCommits = makeAllowedModel("EmptyCommits", modelId = "test/empty-commits").copy(
      socToModelFiles = mapOf("tensor g5" to SocModelFile(modelFile = "soc.litertlm", commitHash = "")),
      updatableModelFiles = listOf(ModelFile(fileName = "old.litertlm", commitHash = "")),
    )
    val badCommit = makeAllowedModel("BadCommit", modelId = "test/bad-commit").copy(commitHash = "../escape")
    val blankCommit = makeAllowedModel("BlankCommit", modelId = "test/blank-commit").copy(commitHash = "   ")
    val badSocFile = makeAllowedModel("BadSocFile", modelId = "test/bad-soc-file").copy(
      socToModelFiles = mapOf("tensor g5" to SocModelFile(modelFile = "../evil.litertlm", commitHash = "abc")),
    )
    val badSocCommit = makeAllowedModel("BadSocCommit", modelId = "test/bad-soc-commit").copy(
      socToModelFiles = mapOf("tensor g5" to SocModelFile(modelFile = "ok.litertlm", commitHash = "a/b")),
    )
    val badUpdatableFile = makeAllowedModel("BadUpdFile", modelId = "test/bad-upd-file").copy(
      updatableModelFiles = listOf(ModelFile(fileName = "../old.litertlm", commitHash = "abc")),
    )
    val badUpdatableCommit = makeAllowedModel("BadUpdCommit", modelId = "test/bad-upd-commit").copy(
      updatableModelFiles = listOf(ModelFile(fileName = "old.litertlm", commitHash = "..")),
    )

    val repository = Repository(
      id = "custom", url = "https://example.test/list.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    )
    val dataStore = mockk<ProtoDataStoreRepository> { coEvery { readRepositories() } returns listOf(repository) }
    val loader = mockk<AllowlistLoader> {
      every { readFromDiskCache(repository.cacheFilename) } returns ModelAllowlist(
        models = listOf(valid, emptyCommits, badCommit, blankCommit, badSocFile, badSocCommit, badUpdatableFile, badUpdatableCommit),
      )
    }

    val models = RepositoryManager(dataStore, mockk(relaxed = true)).loadAll(appVersion = null, loader).models

    assertEquals(listOf("Valid", "EmptyCommits"), models.map { it.name })
    assertEquals("", models.first().localModelFilePathOverride)
  }

  @Test
  fun refreshAllPersistsLastErrorOnHttpNetworkAndPublicHttpFailures() = runTest {
    val dataStore = FakeProtoDataStoreRepository()
    dataStore.addRepository(Repository(
      id = "http-fail", url = "https://example.test/http.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    ))
    dataStore.addRepository(Repository(
      id = "net-fail", url = "https://example.test/net.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    ))
    dataStore.addRepository(Repository(
      id = "public-http", url = "http://8.8.8.8/list.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    ))
    dataStore.addRepository(Repository(
      id = "no-json", url = "https://example.test/no-json.json", enabled = true, isBuiltIn = false,
      contentVersion = 1, lastRefreshMs = 0L, lastError = "",
    ))

    val loader = mockk<AllowlistLoader>(relaxed = true)
    val manager = RepositoryManager(dataStore, mockk(relaxed = true))
    val result = manager.refreshAll(loader) { url ->
      when (url) {
        "https://example.test/http.json" -> FetchResult.HttpError(503)
        "https://example.test/net.json" -> FetchResult.NetworkError(SourceError.TIMEOUT)
        "https://example.test/no-json.json" -> FetchResult.Success("not JSON")
        else -> FetchResult.PublicHttpRefused
      }
    }

    assertEquals(setOf("http-fail", "net-fail", "public-http", "no-json"), result.failedRepoIds)
    val byId = dataStore.readRepositories().associateBy { it.id }
    assertEquals("HTTP 503", byId.getValue("http-fail").lastError)
    assertEquals("timeout", byId.getValue("net-fail").lastError)
    assertEquals("public_http_refused", byId.getValue("public-http").lastError)
    assertEquals("invalid_list", byId.getValue("no-json").lastError)
  }

  @Test
  fun refreshAllContinuesWhenTheResultOfASourceCannotBeStored() = runTest {
    val stored = FakeProtoDataStoreRepository()
    for (id in listOf("first", "second")) {
      stored.addRepository(Repository(
        id = id, url = "https://example.test/$id.json", enabled = true, isBuiltIn = false,
        contentVersion = 1, lastRefreshMs = 0L, lastError = "",
      ))
    }
    val fullStorage = object : ProtoDataStoreRepository by stored {
      override suspend fun changeRepository(id: String, change: (Repository) -> Repository) =
        throw IOException("No space left on device")
    }

    val result = RepositoryManager(fullStorage, mockk(relaxed = true))
      .refreshAll(mockk(relaxed = true)) { url ->
        if (url.contains("first")) FetchResult.HttpError(503) else FetchResult.Success("not JSON")
      }

    assertEquals(setOf("first", "second"), result.failedRepoIds)
  }

  @Test
  fun truncateMetadataCapsLongStrings() {
    val longName = "A".repeat(200)
    val longDesc = "B".repeat(1000)
    val longIcon = "C".repeat(5000)
    assertEquals(MAX_REPO_NAME_LENGTH, RepositoryManager.truncateMetadata(longName, MAX_REPO_NAME_LENGTH).length)
    assertEquals(MAX_REPO_DESCRIPTION_LENGTH, RepositoryManager.truncateMetadata(longDesc, MAX_REPO_DESCRIPTION_LENGTH).length)
    assertEquals(MAX_REPO_ICON_URL_LENGTH, RepositoryManager.truncateMetadata(longIcon, MAX_REPO_ICON_URL_LENGTH).length)
  }

  @Test
  fun truncateMetadataPreservesShortStrings() {
    assertEquals("short", RepositoryManager.truncateMetadata("short", MAX_REPO_NAME_LENGTH))
  }

  @Test
  fun disambiguateThreeWayCollisionLabelsAll() {
    val models = listOf(
      Model(name = "LLM", sourceRepository = "RepoA"),
      Model(name = "LLM", sourceRepository = "RepoB"),
      Model(name = "LLM", sourceRepository = "RepoC"),
    )
    val result = RepositoryManager.disambiguateDisplayNames(models)
    assertEquals("LLM (RepoA)", result[0].displayName)
    assertEquals("LLM (RepoB)", result[1].displayName)
    assertEquals("LLM (RepoC)", result[2].displayName)
  }

  @Test
  fun disambiguateSingleModelNoChange() {
    val models = listOf(Model(name = "Solo", sourceRepository = "Official"))
    val result = RepositoryManager.disambiguateDisplayNames(models)
    assertEquals("", result[0].displayName)
  }

  @Test
  fun deduplicateAcrossThreeReposFirstWins() {
    val repo1 = listOf(makeAllowedModel("M1", modelId = "shared/model"))
    val repo2 = listOf(makeAllowedModel("M2", modelId = "shared/model"), makeAllowedModel("M3", modelId = "unique/a"))
    val repo3 = listOf(makeAllowedModel("M4", modelId = "unique/b"))
    val deduped = RepositoryManager.deduplicateAllowedModels(
      repoModels = listOf(repo1, repo2, repo3),
      repoNames = listOf("R1", "R2", "R3"),
    )
    assertEquals(3, deduped.size)
    assertEquals("R1", deduped[0].second)
    assertEquals("R2", deduped[1].second)
    assertEquals("R3", deduped[2].second)
  }

  @Test
  fun repoCacheFilenameMatchesRepositoryProperty() {
    val repo = Repository(
      id = "test-id", url = "https://example.com", enabled = true,
      isBuiltIn = false, contentVersion = 1, lastRefreshMs = 0, lastError = "",
    )
    assertEquals("model_allowlist_test-id.json", repo.cacheFilename)
    assertEquals(repo.cacheFilename, repoCacheFilename("test-id"))
  }

  private fun makeAllowedModel(name: String, modelId: String = "test/$name"): AllowedModel =
    AllowedModel(
      name = name,
      modelId = modelId,
      modelFile = "$name.litertlm",
      description = "test",
      sizeInBytes = 100,
      defaultConfig = DefaultConfig(),
    )
}
