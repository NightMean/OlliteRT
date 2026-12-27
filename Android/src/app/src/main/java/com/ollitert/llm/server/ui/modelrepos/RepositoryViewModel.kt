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

package com.ollitert.llm.server.ui.modelrepos

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SemVer
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository
import com.ollitert.llm.server.data.allowlist.FetchResult
import com.ollitert.llm.server.data.allowlist.downloadUrls
import com.ollitert.llm.server.data.allowlist.fetchBoundedResult
import com.ollitert.llm.server.data.allowlist.findPublicHttpUrls
import com.ollitert.llm.server.data.allowlist.hasOnlyRefusedDownloads
import com.ollitert.llm.server.data.allowlist.withUsableAccelerator
import com.ollitert.llm.server.data.allowlist.ModelAllowlist
import com.ollitert.llm.server.data.allowlist.ModelAllowlistJson
import com.ollitert.llm.server.data.allowlist.REPO_LIMIT_WARNING_THRESHOLD
import com.ollitert.llm.server.data.model.Repository
import com.ollitert.llm.server.data.model.repoCacheFilename
import com.ollitert.llm.server.data.allowlist.deriveRepositoryName
import com.ollitert.llm.server.data.repository.DefaultModelStorageRepository
import com.ollitert.llm.server.data.repository.ModelStorageRepository
import com.ollitert.llm.server.data.allowlist.ModelListImportManager
import com.ollitert.llm.server.di.IoDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL
import java.util.UUID
import javax.inject.Inject

private const val TAG = "OlliteRT.RepoVM"

data class RepoDetailModel(
  val name: String,
  val description: String,
  val sizeInBytes: Long,
  val isIncompatible: Boolean = false,
  val incompatibilityReason: String = "",
  val downloadRefused: Boolean = false,
)

data class RepositoryUiState(
  val repositories: List<Repository> = emptyList(),
  val isLoading: Boolean = false,
  val addDialogError: AddRepoResult.Error? = null,
  val isAdding: Boolean = false,
  val repoCountWarning: Boolean = false,
  val selectedRepo: Repository? = null,
  val detailModels: List<RepoDetailModel> = emptyList(),
)

sealed class AddRepoResult {
  data object Success : AddRepoResult()
  data class Error(val message: String, val canRetry: Boolean = true) : AddRepoResult()
}

@HiltViewModel
class RepositoryViewModel @Inject constructor(
  private val protoDataStoreRepository: ProtoDataStoreRepository,
  @param:ApplicationContext private val context: Context,
  private val modelStorageRepository: ModelStorageRepository = DefaultModelStorageRepository(context),
  @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

  private val importManager = ModelListImportManager(context, protoDataStoreRepository, modelStorageRepository)
  private val _uiState = MutableStateFlow(RepositoryUiState())
  val uiState: StateFlow<RepositoryUiState> = _uiState.asStateFlow()

  fun loadRepositories() {
    viewModelScope.launch(ioDispatcher) {
      _uiState.update { it.copy(isLoading = true) }
      try {
        val repos = protoDataStoreRepository.readRepositories()
        val enriched = repos.map { repo -> enrichRepo(repo) }
        val userRepoCount = enriched.count { !it.isBuiltIn }
        _uiState.update { it.copy(
          repositories = enriched,
          isLoading = false,
          repoCountWarning = userRepoCount >= REPO_LIMIT_WARNING_THRESHOLD,
        ) }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to load repositories", e)
        _uiState.update { it.copy(isLoading = false) }
      }
    }
  }

  private fun enrichRepo(repo: Repository): Repository {
    val allowlist = readAllowlistForRepo(repo)
    val needsName = repo.name.isEmpty()
    val name = if (needsName) {
      allowlist?.sourceName?.ifEmpty { null } ?: deriveRepositoryName(repo.url)
    } else repo.name
    val count = allowlist?.models?.size ?: repo.modelCount
    val version = if (allowlist != null) maxOf(repo.contentVersion, allowlist.contentVersion) else repo.contentVersion
    val hidden = if (allowlist != null) {
      val appVersion = SemVer.parse(BuildConfig.VERSION_NAME) ?: return repo.copy(name = name, modelCount = count, contentVersion = version)
      allowlist.models.count { !it.isCompatibleWith(appVersion) }
    } else 0
    return repo.copy(name = name, modelCount = count, contentVersion = version, hiddenModelCount = hidden)
  }

  private fun readAllowlistForRepo(repo: Repository): ModelAllowlist? {
    var allowlist = modelStorageRepository.readFromDiskCache(repo.cacheFilename)
      ?: if (repo.isBuiltIn) modelStorageRepository.readFromAssets() else null
    if (repo.isBuiltIn && allowlist != null) {
      val bundled = modelStorageRepository.readFromAssets()
      if (bundled != null && bundled.contentVersion > allowlist.contentVersion) {
        allowlist = bundled
      }
    }
    return allowlist
  }

  fun toggleRepo(id: String, enabled: Boolean) {
    _uiState.update { state ->
      state.copy(
        selectedRepo = state.selectedRepo?.let { if (it.id == id) it.copy(enabled = enabled) else it },
      )
    }
    viewModelScope.launch(ioDispatcher) {
      // An uncaught storage error here would end the process, and the server with it.
      try {
        protoDataStoreRepository.toggleRepositoryEnabled(id, enabled)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to change repository '$id'", e)
        _uiState.update { state ->
          state.copy(selectedRepo = state.selectedRepo?.let { if (it.id == id) it.copy(enabled = !enabled) else it })
        }
      }
      loadRepositories()
    }
  }

  fun getDownloadedModelCountForRepo(repoId: String, downloadedModelRepoIds: Map<String, String>): Int {
    return downloadedModelRepoIds.count { (_, ownerRepoId) -> ownerRepoId == repoId }
  }

  fun getDownloadingModelNamesForRepo(repoId: String, downloadingModelRepoIds: Map<String, String>): List<String> {
    return downloadingModelRepoIds.filter { (_, ownerRepoId) -> ownerRepoId == repoId }.keys.toList()
  }

  /**
   * Calls [onDone] when the source is removed. A caller that leaves its screen earlier shows a
   * list that still has the source, and ends this view model before the change is stored.
   */
  fun deleteRepo(id: String, onDone: () -> Unit) {
    viewModelScope.launch {
      withContext(ioDispatcher) {
        try {
          protoDataStoreRepository.removeRepository(id)
          val dir = context.getExternalFilesDir(null)
          if (dir != null) {
            java.io.File(dir, repoCacheFilename(id)).delete()
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.e(TAG, "Failed to delete repository '$id'", e)
        }
      }
      onDone()
    }
  }

  fun loadRepoDetail(repoId: String) {
    viewModelScope.launch(ioDispatcher) {
      _uiState.update { it.copy(isLoading = true) }
      val repos = try {
        protoDataStoreRepository.readRepositories()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to read repositories for detail", e)
        _uiState.update { it.copy(isLoading = false) }
        return@launch
      }
      val repo = repos.find { it.id == repoId }
      if (repo == null) {
        _uiState.update { it.copy(isLoading = false, selectedRepo = null, detailModels = emptyList()) }
        return@launch
      }

      val (enrichedRepo, models) = try {
        val allowlist = readAllowlistForRepo(repo)
        if (allowlist != null) {
          val appVersion = SemVer.parse(BuildConfig.VERSION_NAME) ?: SemVer(0, 0, 0)
          val enriched = repo.copy(
            name = allowlist.sourceName.ifEmpty { repo.name },
            description = allowlist.sourceDescription.ifEmpty { repo.description },
            iconUrl = allowlist.sourceIconUrl.ifEmpty { repo.iconUrl },
            contentVersion = maxOf(repo.contentVersion, allowlist.contentVersion),
            modelCount = allowlist.models.size,
          )
          val usableEntries = allowlist.models.mapNotNull { m ->
            m.withUsableAccelerator()?.let { m to it.toModel() }
          }
          val refusedUrls = findPublicHttpUrls(
            usableEntries.flatMap { (_, model) -> model.downloadUrls() },
            dispatcher = ioDispatcher,
          )
          val detailModels = usableEntries.map { (m, model) ->
            val compatible = m.isCompatibleWith(appVersion)
            RepoDetailModel(
              name = m.name,
              description = m.description,
              sizeInBytes = m.sizeInBytes,
              isIncompatible = !compatible,
              incompatibilityReason = when {
                !compatible && m.minAppVersion != null -> "Requires v${m.minAppVersion}"
                !compatible && m.maxAppVersion != null -> "Not available after v${m.maxAppVersion}"
                else -> ""
              },
              downloadRefused = model.downloadUrls().any { it in refusedUrls },
            )
          }.sortedBy { it.isIncompatible || it.downloadRefused }
          enriched to detailModels
        } else {
          repo to emptyList()
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.w(TAG, "Failed to read disk cache for repo '$repoId'", e)
        repo to emptyList()
      }

      _uiState.update { it.copy(isLoading = false, selectedRepo = enrichedRepo, detailModels = models) }
    }
  }

  fun clearAddError() {
    _uiState.update { it.copy(addDialogError = null) }
  }

  fun addRepository(url: String, onResult: (AddRepoResult) -> Unit) {
    viewModelScope.launch {
      _uiState.update { it.copy(isAdding = true, addDialogError = null) }
      val result = try {
        withContext(ioDispatcher) { addRepositoryInternal(url) }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to add repository", e)
        AddRepoResult.Error(context.getString(R.string.repo_error_save_failed))
      }
      _uiState.update {
        it.copy(
          isAdding = false,
          addDialogError = result as? AddRepoResult.Error,
        )
      }
      onResult(result)
    }
  }

  private suspend fun addRepositoryInternal(url: String): AddRepoResult {
    val existingRepos = protoDataStoreRepository.readRepositories()

    val normalizedUrl = url.trim().trimEnd('/')

    val parsed = try { URL(normalizedUrl) } catch (_: Exception) {
      return AddRepoResult.Error(context.getString(R.string.repo_error_invalid_url))
    }
    if (parsed.protocol != "https" && parsed.protocol != "http") {
      return AddRepoResult.Error(context.getString(R.string.repo_error_unsupported_protocol))
    }

    if (existingRepos.any { it.url.trimEnd('/') == normalizedUrl }) {
      return AddRepoResult.Error(context.getString(R.string.repo_error_already_added))
    }

    val body = when (val result = fetchBoundedResult(normalizedUrl, "OlliteRT-AddRepo")) {
      is FetchResult.Success -> result.body
      is FetchResult.HttpError -> return AddRepoResult.Error(when (result.code) {
        401, 403 -> context.getString(R.string.repo_error_access_denied)
        404 -> context.getString(R.string.repo_error_not_found)
        else -> context.getString(R.string.repo_error_http, result.code)
      })
      is FetchResult.NetworkError -> return AddRepoResult.Error(result.message)
      FetchResult.PublicHttpRefused ->
        return AddRepoResult.Error(context.getString(R.string.http_only_in_own_network), canRetry = false)
    }

    val allowlist: ModelAllowlist
    try {
      allowlist = ModelAllowlistJson.decode(body)
    } catch (e: Exception) {
      return AddRepoResult.Error(context.getString(R.string.repo_error_invalid_model_list))
    }

    if (allowlist.models.isEmpty()) {
      return AddRepoResult.Error(context.getString(R.string.repo_error_empty_model_list))
    }

    if (allowlist.schemaVersion > ModelAllowlist.SUPPORTED_SCHEMA_VERSION) {
      return AddRepoResult.Error(context.getString(R.string.repo_error_newer_version))
    }

    if (allowlist.hasOnlyRefusedDownloads()) {
      return AddRepoResult.Error(context.getString(R.string.model_list_http_refused))
    }

    val repoId = UUID.randomUUID().toString()
    modelStorageRepository.saveToDisk(body, repoCacheFilename(repoId))
    if (modelStorageRepository.readFromDiskCache(repoCacheFilename(repoId)) == null) {
      return AddRepoResult.Error(context.getString(R.string.repo_error_save_failed))
    }

    val repoName = allowlist.sourceName.ifEmpty { deriveRepositoryName(normalizedUrl) }
    val newRepo = Repository(
      id = repoId,
      url = normalizedUrl,
      enabled = true,
      isBuiltIn = false,
      contentVersion = allowlist.contentVersion,
      lastRefreshMs = System.currentTimeMillis(),
      lastError = "",
      name = repoName,
      description = allowlist.sourceDescription,
      iconUrl = allowlist.sourceIconUrl,
      modelCount = allowlist.models.size,
    )
    protoDataStoreRepository.addRepository(newRepo)
    loadRepositories()
    return AddRepoResult.Success
  }

  fun addRepositoryFromFile(uri: Uri, onResult: (AddRepoResult) -> Unit) {
    viewModelScope.launch {
      _uiState.update { it.copy(isAdding = true, addDialogError = null) }
      val error = withContext(ioDispatcher) { importManager.importFromUri(uri) }
      _uiState.update { it.copy(isAdding = false) }
      if (error != null) {
        onResult(AddRepoResult.Error(error))
      } else {
        loadRepositories()
        onResult(AddRepoResult.Success)
      }
    }
  }
}
