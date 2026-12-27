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
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.Repository
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository

import android.content.Context
import android.util.Log
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SemVer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OlliteRT.RepoManager"

/** One repo whose fetch, version guard, and disk write all succeeded. */
data class RefreshedRepo(
  val repoId: String,
  val allowlist: ModelAllowlist,
)

data class RefreshResult(
  val failedRepoIds: Set<String>,
  /** Successfully refreshed repos in processing order; consumers (e.g. the
   *  update-notification worker) analyze these instead of re-fetching. */
  val refreshed: List<RefreshedRepo> = emptyList(),
)

data class LoadResult(
  val models: List<Model>,
  val repositories: List<Repository>,
  val totalBeforeVersionFilter: Int = 0,
  val droppedByVersionFilter: Int = 0,
  val lowestRequiredVersion: String? = null,
)

@Singleton
class RepositoryManager @Inject constructor(
  private val protoDataStoreRepository: ProtoDataStoreRepository,
  @param:dagger.hilt.android.qualifiers.ApplicationContext private val context: Context,
) {

  suspend fun loadAll(
    appVersion: SemVer?,
    allowlistLoader: AllowlistLoader,
    ignoreDisabled: Boolean = false,
    modelFilter: (AllowedModel) -> Boolean = { true },
  ): LoadResult = withContext(Dispatchers.IO) {
    var repoEntries = protoDataStoreRepository.readRepositories()
      .sortedByDescending { it.isBuiltIn }

    if (repoEntries.isEmpty()) {
      val legacyVersion = ServerPrefs.getAllowlistContentVersion(context)
      try {
        seedOfficialRepo(legacyContentVersion = legacyVersion)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to seed Official repo", e)
        return@withContext LoadResult(models = emptyList(), repositories = emptyList())
      }
      repoEntries = protoDataStoreRepository.readRepositories()
        .sortedByDescending { it.isBuiltIn }
      if (repoEntries.isEmpty()) {
        Log.e(TAG, "Seeding succeeded but repo list is still empty")
        return@withContext LoadResult(models = emptyList(), repositories = emptyList())
      }
    }

    data class RepoModels(val models: List<AllowedModel>, val name: String, val id: String)

    val repoModelsList = mutableListOf<RepoModels>()
    val repositories = mutableListOf<Repository>()
    var totalBeforeVersionFilter = 0
    var droppedByVersionFilter = 0
    val droppedMinVersions = mutableListOf<String>()

    // Kept from before modelFilter, which removes the variants for other chips.
    val compatibleModels = mutableMapOf<String, List<AllowedModel>>()

    for (entry in repoEntries) {
      if (!entry.enabled && !ignoreDisabled) {
        repositories.add(entry.copy(modelCount = 0))
        continue
      }

      val cacheFilename = entry.cacheFilename
      var allowlist = allowlistLoader.readFromDiskCache(cacheFilename)
        ?: if (entry.isBuiltIn) allowlistLoader.readFromAssets() else null

      // App update may bundle a newer allowlist than the disk cache (e.g. remote JSON regression).
      // Always prefer the higher contentVersion to prevent stale remote data from shadowing updates.
      if (entry.isBuiltIn && allowlist != null) {
        val bundled = allowlistLoader.readFromAssets()
        if (bundled != null && bundled.contentVersion > allowlist.contentVersion) {
          allowlist = bundled
        }
      }

      if (allowlist == null) {
        val derivedName = if (entry.name.isEmpty()) deriveRepositoryName(entry.url) else entry.name
        repositories.add(entry.copy(name = derivedName, modelCount = null))
        repoModelsList.add(RepoModels(emptyList(), derivedName, entry.id))
        continue
      }

      val filtered = if (appVersion != null) allowlist.filterCompatible(appVersion) else allowlist
      totalBeforeVersionFilter += allowlist.models.size
      val dropped = allowlist.models.size - filtered.models.size
      droppedByVersionFilter += dropped
      if (dropped > 0 && appVersion != null) {
        allowlist.models
          .filter { !it.isCompatibleWith(appVersion) }
          .mapNotNull { it.minAppVersion }
          .minByOrNull { SemVer.parse(it) ?: SemVer(Int.MAX_VALUE, 0, 0) }
          ?.let { droppedMinVersions.add(it) }
      }
      val repoName = allowlist.sourceName.ifEmpty { deriveRepositoryName(entry.url) }
        .let { truncateMetadata(it, MAX_REPO_NAME_LENGTH) }
      val repoDesc = truncateMetadata(allowlist.sourceDescription, MAX_REPO_DESCRIPTION_LENGTH)
      val repoIcon = truncateMetadata(allowlist.sourceIconUrl, MAX_REPO_ICON_URL_LENGTH)

      val sanitizedCompatible = filtered.models
        .filter { it.hasValidArtifactPaths() }
        .map { it.copy(localModelFilePathOverride = null) }
      compatibleModels[entry.id] = sanitizedCompatible.take(MAX_MODELS_PER_REPO)
      val validModels = sanitizedCompatible
        .filter(modelFilter)
        .withUsableAccelerator()
        .take(MAX_MODELS_PER_REPO)

      repositories.add(
        entry.copy(
          name = repoName,
          description = repoDesc,
          iconUrl = repoIcon,
          modelCount = validModels.size,
        )
      )
      repoModelsList.add(RepoModels(validModels, repoName, entry.id))
    }

    val deduped = deduplicateAllowedModels(
      repoModelsList.map { it.models },
      repoModelsList.map { it.name },
      repoModelsList.map { it.id },
    )
    val models = deduped.map { (allowedModel, repoName, repoId) ->
      allowedModel.toModel(appVersion, repositoryName = repoName, repositoryId = repoId)
        .copy(unsupportedVariants = unsupportedVariantsOf(allowedModel, compatibleModels[repoId].orEmpty()))
    }
    val disambiguated = disambiguateDisplayNames(models.markRefusedDownloads())
    val lowestRequired = droppedMinVersions
      .mapNotNull { SemVer.parse(it) }
      .minOrNull()
      ?.toString()
    LoadResult(
      models = disambiguated,
      repositories = repositories,
      totalBeforeVersionFilter = totalBeforeVersionFilter,
      droppedByVersionFilter = droppedByVersionFilter,
      lowestRequiredVersion = lowestRequired,
    )
  }

  private suspend fun seedOfficialRepo(legacyContentVersion: Int = 0) {
    protoDataStoreRepository.seedRepositoryIfAbsent(
      Repository(
        id = OFFICIAL_REPO_ID,
        url = com.ollitert.llm.server.common.GitHubConfig.ALLOWLIST_URL,
        enabled = true,
        isBuiltIn = true,
        contentVersion = legacyContentVersion,
        lastRefreshMs = 0,
        lastError = "",
      )
    )
  }

  suspend fun refreshAll(allowlistLoader: AllowlistLoader): RefreshResult =
    refreshAll(allowlistLoader, ::fetchBoundedJsonResult)

  internal suspend fun refreshAll(
    allowlistLoader: AllowlistLoader,
    fetchJson: (String) -> FetchResult,
  ): RefreshResult = withContext(Dispatchers.IO) {
    val repos = protoDataStoreRepository.readRepositories()
    val failedIds = mutableSetOf<String>()
    val refreshed = mutableListOf<RefreshedRepo>()
    for (repo in repos) {
      if (!repo.enabled || repo.url.isBlank()) continue
      try {
        val rawJson = when (val fetchResult = fetchJson(repo.url)) {
          is FetchResult.Success -> fetchResult.body
          is FetchResult.HttpError -> {
            val errorMessage = "HTTP ${fetchResult.code}".take(MAX_REPO_ERROR_LENGTH)
            failedIds.add(repo.id)
            updateSourceInfo(repo.id) { it.copy(lastError = errorMessage) }
            continue
          }
          is FetchResult.NetworkError -> {
            val errorMessage = fetchResult.message.ifBlank { UNKNOWN_ERROR_FALLBACK }.take(MAX_REPO_ERROR_LENGTH)
            failedIds.add(repo.id)
            updateSourceInfo(repo.id) { it.copy(lastError = errorMessage) }
            continue
          }
          FetchResult.PublicHttpRefused -> {
            val errorMessage = context.getString(R.string.http_only_in_own_network)
              .ifBlank { "http:// is allowed only in the own network" }
              .take(MAX_REPO_ERROR_LENGTH)
            failedIds.add(repo.id)
            updateSourceInfo(repo.id) { it.copy(lastError = errorMessage) }
            continue
          }
        }
        val allowlist = ModelAllowlistJson.decode(rawJson)
        if (allowlist.models.isEmpty()) {
          Log.w(TAG, "Fetched allowlist for '${repo.id}' is empty — skipping disk write")
          continue
        }

        // Compare against the saved list and the bundled asset (for Official repo) to prevent
        // a regressed remote JSON from overwriting a newer version. A list that is missing or
        // damaged on disk has no version, so it is saved again.
        var minVersion = allowlistLoader.readFromDiskCache(repo.cacheFilename)?.contentVersion ?: -1
        if (repo.isBuiltIn) {
          val bundled = allowlistLoader.readFromAssets()
          if (bundled != null && bundled.contentVersion > minVersion) {
            minVersion = bundled.contentVersion
          }
        }
        if (allowlist.contentVersion <= minVersion) {
          Log.d(TAG, "Repo '${repo.id}': fetched v${allowlist.contentVersion} <= min v$minVersion — skipping")
          if (repo.lastError.isNotEmpty()) {
            updateSourceInfo(repo.id) { it.copy(lastRefreshMs = System.currentTimeMillis(), lastError = "") }
          }
          continue
        }

        allowlistLoader.saveToDisk(rawJson, repo.cacheFilename)
        // With a full storage the previous version of the file can still be there.
        if (allowlistLoader.readFromDiskCache(repo.cacheFilename)?.contentVersion != allowlist.contentVersion) {
          Log.w(TAG, "Disk cache write failed for '${repo.id}' — skipping DataStore update")
          failedIds.add(repo.id)
          continue
        }
        updateSourceInfo(repo.id) {
          it.copy(
            contentVersion = allowlist.contentVersion,
            lastRefreshMs = System.currentTimeMillis(),
            lastError = "",
          )
        }
        Log.d(TAG, "Repo '${repo.id}' refreshed: v${allowlist.contentVersion}")
        refreshed.add(RefreshedRepo(repo.id, allowlist))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.w(TAG, "Failed to refresh repo '${repo.id}'", e)
        failedIds.add(repo.id)
        updateSourceInfo(repo.id) { it.copy(lastError = e.message?.take(MAX_REPO_ERROR_LENGTH) ?: UNKNOWN_ERROR_FALLBACK) }
      }
    }
    RefreshResult(failedRepoIds = failedIds, refreshed = refreshed)
  }

  /**
   * Stores the result of a refresh, which only the source screens show. With a full storage this
   * fails, and that must not stop the refresh of the other sources or the load of the saved lists.
   */
  private suspend fun updateSourceInfo(repoId: String, change: (Repository) -> Repository) {
    try {
      protoDataStoreRepository.changeRepository(repoId, change)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Failed to store the refresh result of repo '$repoId'", e)
    }
  }

  private fun fetchBoundedJsonResult(url: String): FetchResult =
    fetchBoundedResult(url, userAgent = "OlliteRT-RepoRefresh")

  companion object {
    /** Dedup with [ModelListMerger] — first repo wins. Returns (AllowedModel, repoName, repoId) triples. */
    fun deduplicateAllowedModels(
      repoModels: List<List<AllowedModel>>,
      repoNames: List<String>,
      repoIds: List<String> = emptyList(),
    ): List<Triple<AllowedModel, String, String>> {
      val merger = ModelListMerger()
      return repoModels.flatMapIndexed { repoIndex, models ->
        val repoName = repoNames.getOrElse(repoIndex) { "" }
        val repoId = repoIds.getOrElse(repoIndex) { "" }
        merger.accept(models).map { Triple(it, repoName, repoId) }
      }
    }

    /**
     * Append (repoName) to displayName for all models that share a name with another.
     *
     * IMPORTANT: Mutates displayName, NOT name. Model.name is the identity key used
     * throughout the codebase (model cache, download status, prefs, notifications).
     */
    fun disambiguateDisplayNames(models: List<Model>): List<Model> {
      val nameCount = mutableMapOf<String, Int>()
      for (model in models) {
        nameCount[model.name] = (nameCount[model.name] ?: 0) + 1
      }
      val duplicateNames = nameCount.filter { it.value > 1 }.keys
      if (duplicateNames.isEmpty()) return models

      return models.map { model ->
        if (model.name in duplicateNames) {
          val label = model.displayName.ifEmpty { model.name }
          val repoLabel = model.sourceRepository.ifEmpty { UNKNOWN_REPO_LABEL }
          model.copy(displayName = "$label ($repoLabel)")
        } else {
          model
        }
      }
    }

    fun isValidDownloadFileName(filename: String): Boolean = isSafePathSegment(filename)

    fun truncateMetadata(value: String, maxLength: Int): String = value.take(maxLength)
  }
}
