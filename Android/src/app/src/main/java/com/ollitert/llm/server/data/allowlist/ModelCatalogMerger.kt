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

import com.ollitert.llm.server.data.repository.DefaultDiscoveredModelsRepository
import com.ollitert.llm.server.data.repository.DiscoveredModelsRepository

import com.ollitert.llm.server.common.SemVer
import java.io.File

/**
 * Loads the model allowlist from the filesystem. Merges models from the official
 * allowlist file, per-repo cache files, and the bundled asset (fallback).
 * Repos can be individually enabled/disabled via [enabledCacheFilenames].
 *
 * Caches the last successful load so callers always get a valid list even
 * when the external files are temporarily unavailable.
 */
class ModelCatalogMerger internal constructor(
  private val externalFilesDir: File?,
  private val appVersionName: String = "",
  private val assetReader: () -> String? = { null },
  private val enabledCacheFilenames: () -> Set<String>? = { null },
  private val onError: (source: String, exception: Exception) -> Unit = { _, _ -> },
  private val discoveredModelsRepository: DiscoveredModelsRepository = DefaultDiscoveredModelsRepository { externalFilesDir },
  private val isSupported: (AllowedModel) -> Boolean = { true },
) {
  private val appVersion: SemVer? = SemVer.parse(appVersionName)
  @Volatile private var cached: ModelAllowlist? = null
  @Volatile var lastSource: String = "unknown"
  @Volatile var lastContentVersion: Int = 0

  /** Returns the current list of allowed models, falling back to cache on error. */
  fun load(): List<AllowedModel> {
    val raw = readFromFiles()
    val fresh = raw?.compatible()
    val remote = if (fresh != null && fresh.models.isNotEmpty()) {
      cached = fresh
      lastContentVersion = fresh.contentVersion
      fresh.models
    } else {
      if (lastSource == "unknown") lastSource = "empty"
      cached?.models ?: emptyList()
    }
    val discovered = DiscoveredProvider.entries.flatMap { provider ->
      val snapshot = discoveredModelsRepository.load(provider)
      snapshot.failure?.let { onError(provider.catalogFile.removeSuffix(".json").replace('_', '-'), it) }
      snapshot.entries.map { it.allowed }
    }
    return remote + discovered
  }

  private fun ModelAllowlist.compatible() = if (appVersion != null) filterCompatible(appVersion) else this

  private fun filterUsableModels(allowlist: ModelAllowlist): List<AllowedModel> =
    allowlist.compatible().models
      .filter { it.hasValidArtifactPaths() && isSupported(it) }
      .withUsableAccelerator()
      .map { it.copy(localModelFilePathOverride = null) }

  private fun readFromFiles(): ModelAllowlist? {
    if (externalFilesDir == null) {
      val assetContent = assetReader()
      if (assetContent != null) {
        try {
          val decoded = ModelAllowlistJson.decode(assetContent)
          lastSource = "asset"
          lastContentVersion = decoded.contentVersion
          return decoded.copy(models = filterUsableModels(decoded))
        } catch (e: Exception) { onError("asset", e) }
      }
      lastSource = "empty"
      return null
    }

    // Migrate legacy single-file cache to per-repo naming.
    // Must run here too — service may start before the ViewModel.
    migrateLegacyAllowlistCache(externalFilesDir)
    val officialFile = File(externalFilesDir, MODEL_ALLOWLIST_OFFICIAL_FILENAME)

    val allModels = mutableListOf<AllowedModel>()
    var bestContentVersion = 0

    // Process Official first (hardcoded filename), then the others in source order, as the Models
    // screen does. Otherwise the two could keep different entries of the same modelId.
    // When enabledCacheFilenames is provided, only load cache files for enabled repos.
    val enabled = enabledCacheFilenames()
    val otherFiles = externalFilesDir.listFiles { _, name ->
      name.startsWith(MODEL_ALLOWLIST_CACHE_PREFIX) && name.endsWith(".json") && name != MODEL_ALLOWLIST_OFFICIAL_FILENAME
          && (enabled == null || name in enabled)
    }?.sortedWith(compareBy({ enabled?.indexOf(it.name) ?: 0 }, { it.name })) ?: emptyList()

    // Official file is subject to the same enabled filter as third-party repos —
    // users can disable the built-in repo to hide its models from the server.
    val officialEnabled = enabled == null || MODEL_ALLOWLIST_OFFICIAL_FILENAME in enabled
    val filesToProcess = buildList {
      if (officialEnabled && officialFile.exists() && officialFile.length() > 0L) add(officialFile)
      addAll(otherFiles.filter { it.length() > 0L })
    }

    // If no disk files but we have a bundled asset, use it
    if (filesToProcess.isEmpty()) {
      val assetContent = assetReader()
      if (assetContent != null) {
        try {
          val decoded = ModelAllowlistJson.decode(assetContent)
          lastSource = "asset"
          lastContentVersion = decoded.contentVersion
          return decoded.copy(models = filterUsableModels(decoded))
        } catch (e: Exception) {
          onError("asset", e)
          lastSource = "error"
          return null
        }
      }
      lastSource = "empty"
      return null
    }

    // Also check bundled asset for Official (regression guard)
    var bundledAllowlist: ModelAllowlist? = null
    try {
      val assetContent = assetReader()
      if (assetContent != null) bundledAllowlist = ModelAllowlistJson.decode(assetContent)
    } catch (e: Exception) { onError("bundled-asset", e) }

    val decodedFiles = filesToProcess.mapNotNull { file ->
      try {
        file.name to ModelAllowlistJson.decode(file.readText())
      } catch (e: Exception) {
        onError(file.name, e)
        null
      }
    }.toMap()

    // The bundled list replaces an official file that is older, missing or damaged. Without
    // it, a custom source that is downloaded first hides all built-in models.
    val official = if (officialEnabled) {
      listOfNotNull(decodedFiles[MODEL_ALLOWLIST_OFFICIAL_FILENAME], bundledAllowlist)
        .maxByOrNull { it.contentVersion }
    } else null

    val merger = ModelListMerger()
    for (decoded in listOfNotNull(official) + (decodedFiles - MODEL_ALLOWLIST_OFFICIAL_FILENAME).values) {
      if (decoded.contentVersion > bestContentVersion) {
        bestContentVersion = decoded.contentVersion
      }

      // Filter first: an entry that this app or phone cannot use must not hide the entry for this one.
      allModels.addAll(merger.accept(filterUsableModels(decoded)))
    }

    // Expose only the filename, never the full device filesystem directory path.
    lastSource = "external:${filesToProcess.first().name}"
    lastContentVersion = bestContentVersion
    return ModelAllowlist(
      schemaVersion = 1,
      contentVersion = bestContentVersion,
      models = allModels,
    )
  }
}
