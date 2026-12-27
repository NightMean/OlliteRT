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

package com.ollitert.llm.server.ui.modelmanager

import android.content.Context
import android.util.Log
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.GitHubConfig
import com.ollitert.llm.server.common.SemVer
import com.ollitert.llm.server.data.allowlist.AllowedModel
import com.ollitert.llm.server.data.repository.DefaultDiscoveredModelsRepository
import com.ollitert.llm.server.data.repository.DiscoveredModelsRepository
import com.ollitert.llm.server.data.allowlist.DiscoveredProvider
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_SHORT_CHARS
import com.ollitert.llm.server.data.allowlist.LoadResult
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.allowlist.ModelAllowlist
import com.ollitert.llm.server.data.allowlist.ModelAllowlistJson
import com.ollitert.llm.server.data.repository.DefaultModelStorageRepository
import com.ollitert.llm.server.data.repository.ModelStorageRepository
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.data.allowlist.ModelListImportManager
import com.ollitert.llm.server.data.allowlist.RefreshResult
import com.ollitert.llm.server.data.model.Repository
import com.ollitert.llm.server.data.allowlist.RepositoryManager
import com.ollitert.llm.server.data.allowlist.hasValidArtifactPaths
import com.ollitert.llm.server.data.allowlist.isSupportedOnDevice
import com.ollitert.llm.server.data.allowlist.unsupportedVariantsOf
import com.ollitert.llm.server.data.allowlist.withUsableAccelerator
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.SOC
import com.ollitert.llm.server.data.repository.DefaultPreferencesRepository
import com.ollitert.llm.server.data.repository.PreferencesRepository
import kotlinx.coroutines.CancellationException

private const val TAG = "OlliteRT.AllowlistCoord"

/**
 * Result data holder representing the outcome of an allowlist load / repository refresh operation.
 */
data class AllowlistLoadResult(
  val models: List<Model> = emptyList(),
  val allReposDisabled: Boolean = false,
  val errorMessage: String = "",
  val emptyReason: ModelEmptyReason = ModelEmptyReason.NONE,
  val requiredVersion: String? = null,
  val droppedByVersionFilter: Int = 0,
  val totalBeforeFilters: Int = 0,
  val isRawAllowlist: Boolean = false,
)

internal data class SourceVisibilityResult(
  val models: List<Model>,
  val allReposDisabled: Boolean,
)

/**
 * Coordinator responsible for allowlist network retrieval, repository synchronization,
 * device/version compatibility filtering, and error diagnostic calculation.
 */
class AllowlistLoadCoordinator internal constructor(
  private val context: Context,
  private val protoDataStoreRepository: ProtoDataStoreRepository,
  private val repositoryManager: RepositoryManager,
  private val modelStorageRepository: ModelStorageRepository = DefaultModelStorageRepository(context),
  private val importManager: ModelListImportManager,
  private val preferencesRepository: PreferencesRepository = DefaultPreferencesRepository(context),
  private val discoveredModelsRepository: DiscoveredModelsRepository =
    DefaultDiscoveredModelsRepository { context.getExternalFilesDir(null) },
) {
  private fun readDiscoveredModels(appVersion: SemVer?): Pair<List<Model>, String?> {
    var error: String? = null
    val models = DiscoveredProvider.entries.flatMap { provider ->
      val snapshot = discoveredModelsRepository.load(provider)
      snapshot.failure?.let { failure ->
        Log.e(TAG, "Failed to read ${provider.displayName} model catalog", failure)
        if (error == null) error = context.getString(when (provider) {
          DiscoveredProvider.HUGGING_FACE -> R.string.hf_explore_catalog_error
          DiscoveredProvider.MODELSCOPE -> R.string.modelscope_catalog_error
        })
      }
      snapshot.entries.map { it.allowed.toModel(appVersion, repositoryName = provider.displayName, repositoryId = provider.sourceId) }
    }
    return models to error
  }

  fun isModelSupportedOnDevice(allowedModel: AllowedModel): Boolean {
    val supported = allowedModel.isSupportedOnDevice()
    if (!supported) Log.d(TAG, "Ignoring model '${allowedModel.name}' because it's NPU-only and not supported on SOC: $SOC")
    return supported
  }

  suspend fun loadAllowlist(
    testAllowlistOverride: String = "",
    isManualRetry: Boolean = false,
    onToastError: (String) -> Unit = {},
  ): AllowlistLoadResult {
    modelStorageRepository.cleanupStaleImportTmpFiles()
    try {
      val testAllowlist = if (BuildConfig.DEBUG) modelStorageRepository.readTestAllowlist() else null
      if (testAllowlist != null || testAllowlistOverride.isNotEmpty()) {
        val allowlist = if (testAllowlistOverride.isNotEmpty()) {
          try {
            ModelAllowlistJson.decode(testAllowlistOverride)
          } catch (e: Exception) {
            Log.e(TAG, "Failed to parse local test json", e)
            null
          }
        } else {
          testAllowlist
        }

        if (allowlist != null) {
          return loadFromRawAllowlist(allowlist)
        }
      }

      importManager.migrateDiskCacheIfNeeded()
      syncOfficialRepoUrl()

      val refreshResult = repositoryManager.refreshAll(modelStorageRepository)
      val appVersion = SemVer.parse(BuildConfig.VERSION_NAME)
      val loadResult = repositoryManager.loadAll(appVersion, modelStorageRepository, modelFilter = ::isModelSupportedOnDevice)

      val sourceVisibility = retainDownloadedModelsFromDisabledSources(loadResult, appVersion)

      val enabledRepos = loadResult.repositories.filter { it.enabled }
      val errorMessage = computeRefreshErrorMessage(refreshResult, enabledRepos)
      logRepoRefreshFailures(enabledRepos, refreshResult)

      if (errorMessage.isNotEmpty() && isManualRetry) {
        onToastError(context.getString(R.string.error_model_server_unreachable))
      }

      val hasOfflineRepos = enabledRepos.any { it.id in refreshResult.failedRepoIds && it.modelCount == null }
      val (discovered, discoveredError) = readDiscoveredModels(appVersion)
      val models = sourceVisibility.models + discovered
      if (models.isEmpty() && hasOfflineRepos) {
        return AllowlistLoadResult(
          models = emptyList(),
          errorMessage = context.getString(R.string.error_all_repos_offline),
        )
      }
      val emptyReason = when {
        models.isNotEmpty() -> ModelEmptyReason.NONE
        loadResult.droppedByVersionFilter > 0 -> ModelEmptyReason.VERSION_TOO_OLD
        !hasOfflineRepos && enabledRepos.isNotEmpty() -> ModelEmptyReason.UNKNOWN
        else -> ModelEmptyReason.NONE
      }

      if (preferencesRepository.isVerboseDebugEnabled()) {
        RequestLogStore.addEvent(
          "Model list loaded (${models.size} ${if (models.size == 1) "model" else "models"} from ${enabledRepos.size} ${if (enabledRepos.size == 1) "repo" else "repos"})",
          level = LogLevel.DEBUG,
          category = EventCategory.MODEL,
        )
      }

      return AllowlistLoadResult(
        models = models,
        allReposDisabled = sourceVisibility.allReposDisabled,
        errorMessage = discoveredError ?: errorMessage,
        emptyReason = emptyReason,
        requiredVersion = loadResult.lowestRequiredVersion,
        droppedByVersionFilter = loadResult.droppedByVersionFilter,
        totalBeforeFilters = loadResult.totalBeforeVersionFilter,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Failed to load model allowlist", e)
      val detail = e.message?.take(LOG_ERROR_PREVIEW_SHORT_CHARS) ?: context.getString(R.string.error_unknown)
      return AllowlistLoadResult(
        errorMessage = context.getString(R.string.error_model_list_load_failed_detail, detail),
      )
    }
  }

  fun loadFromRawAllowlist(allowlist: ModelAllowlist): AllowlistLoadResult {
    val appVersion = SemVer.parse(BuildConfig.VERSION_NAME)
    val models = allowlist.models
      .filter { it.hasValidArtifactPaths() && isModelSupportedOnDevice(it) }
      .withUsableAccelerator()
      .map {
        it.copy(localModelFilePathOverride = null)
          .toModel(appVersion = appVersion)
          .copy(unsupportedVariants = unsupportedVariantsOf(it, allowlist.models))
      }
    val (discovered, discoveredError) = readDiscoveredModels(appVersion)
    return AllowlistLoadResult(models = models + discovered, errorMessage = discoveredError.orEmpty(), isRawAllowlist = true)
  }

  /**
   * Disabled sources stop advertising models that are not installed, but they do not revoke
   * ownership of model files already on the device. Re-read disabled caches only to recover
   * metadata for those local files; imported models are merged later by createUiState.
   */
  internal suspend fun retainDownloadedModelsFromDisabledSources(
    loadResult: LoadResult,
    appVersion: SemVer?,
  ): SourceVisibilityResult {
    val disabledRepoIds = loadResult.repositories
      .filterNot { it.enabled }
      .mapTo(mutableSetOf()) { it.id }
    val allDisabled = loadResult.repositories.isNotEmpty() &&
      disabledRepoIds.size == loadResult.repositories.size
    if (disabledRepoIds.isEmpty()) {
      return SourceVisibilityResult(loadResult.models, allReposDisabled = false)
    }

    val allModelsResult = repositoryManager.loadAll(
      appVersion, modelStorageRepository, ignoreDisabled = true, modelFilter = ::isModelSupportedOnDevice,
    )
    val downloadedFromDisabledSources = allModelsResult.models.filter { model ->
      model.sourceRepositoryId in disabledRepoIds &&
        modelStorageRepository.getModelDownloadStatus(model).status == ModelDownloadStatusType.SUCCEEDED
    }
    val visibleNames = loadResult.models.mapTo(mutableSetOf()) { it.name.lowercase() }
    val retainedModels = downloadedFromDisabledSources.filter { visibleNames.add(it.name.lowercase()) }
    return SourceVisibilityResult(
      models = loadResult.models + retainedModels,
      allReposDisabled = allDisabled,
    )
  }

  fun computeRefreshErrorMessage(
    refreshResult: RefreshResult,
    enabledRepos: List<Repository>,
  ): String {
    val failedWithNoCache = enabledRepos.filter {
      it.id in refreshResult.failedRepoIds && it.modelCount == null
    }
    val failedWithCache = enabledRepos.filter {
      it.id in refreshResult.failedRepoIds && it.modelCount != null && it.modelCount > 0
    }
    return when {
      refreshResult.failedRepoIds.isEmpty() -> ""
      failedWithNoCache.size == enabledRepos.size ->
        context.getString(R.string.error_all_repos_offline)
      failedWithNoCache.isNotEmpty() ->
        context.getString(R.string.error_some_repos_unavailable, failedWithNoCache.size, enabledRepos.size)
      failedWithCache.isNotEmpty() ->
        context.getString(R.string.error_showing_cached_list)
      else -> ""
    }
  }

  fun logRepoRefreshFailures(enabledRepos: List<Repository>, refreshResult: RefreshResult) {
    if (!preferencesRepository.isVerboseDebugEnabled()) return
    for (repo in enabledRepos) {
      if (repo.id in refreshResult.failedRepoIds) {
        val name = repo.name.ifEmpty { repo.id }
        val detail = repo.lastError.ifEmpty { "unreachable" }
        RequestLogStore.addEvent(
          "Model source refresh failed: $name ($detail)",
          level = LogLevel.DEBUG,
          category = EventCategory.UPDATE,
        )
      }
    }
  }

  suspend fun syncOfficialRepoUrl() {
    try {
      val repos = protoDataStoreRepository.readRepositories()
      val official = repos.find { it.isBuiltIn }
      if (official != null && official.url != GitHubConfig.ALLOWLIST_URL) {
        protoDataStoreRepository.changeRepository(official.id) { it.copy(url = GitHubConfig.ALLOWLIST_URL) }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.w(TAG, "Failed to sync Official repo URL", e)
    }
  }
}
