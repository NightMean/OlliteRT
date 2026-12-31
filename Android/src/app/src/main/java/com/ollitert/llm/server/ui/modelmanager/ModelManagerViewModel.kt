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

package com.ollitert.llm.server.ui.modelmanager

import com.ollitert.llm.server.data.allowlist.ModelDefaults
import com.ollitert.llm.server.data.allowlist.correctedBy
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.diagnostics.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Operation
import androidx.work.await
import com.ollitert.llm.server.OlliteRTLifecycleProvider
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.GitHubConfig
import com.ollitert.llm.server.common.SemVer
import com.ollitert.llm.server.common.humanReadableSize
import com.ollitert.llm.server.data.allowlist.AllowedModel
import com.ollitert.llm.server.data.allowlist.DiscoveredModelEntry
import com.ollitert.llm.server.data.allowlist.DiscoveredProvider
import com.ollitert.llm.server.data.allowlist.isDiscoveredSource
import com.ollitert.llm.server.data.repository.DefaultDiscoveredModelsRepository
import com.ollitert.llm.server.data.repository.DiscoveredModelsRepository
import com.ollitert.llm.server.data.storage.ModelDownloadLocks
import com.ollitert.llm.server.data.storage.canInspectDiscoveredRemoval
import com.ollitert.llm.server.data.prefs.DefaultModelGuard
import com.ollitert.llm.server.data.prefs.DOWNLOAD_READ_TIMEOUT_MS
import com.ollitert.llm.server.data.storage.canRemoveModelFiles
import com.ollitert.llm.server.data.repository.ImportedModelRecoveryException
import com.ollitert.llm.server.data.repository.UnregisteredImportFileException
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository
import com.ollitert.llm.server.data.repository.DownloadRepository
import com.ollitert.llm.server.data.repository.ModelDownloadWork
import com.ollitert.llm.server.data.storage.HuggingFaceDownloadAccess
import com.ollitert.llm.server.data.storage.modelUpdateStagingDirectory
import com.ollitert.llm.server.data.model.EMPTY_MODEL
import com.ollitert.llm.server.data.allowlist.ModelUrlResult
import com.ollitert.llm.server.data.allowlist.probeModelUrl
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_SHORT_CHARS
import com.ollitert.llm.server.data.allowlist.LoadResult
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.model.pendingUpdateFile
import com.ollitert.llm.server.data.allowlist.ModelAllowlist
import com.ollitert.llm.server.data.allowlist.ModelAllowlistJson
import com.ollitert.llm.server.data.model.ModelDownloadStatus
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.data.model.ModelFile
import com.ollitert.llm.server.data.allowlist.ModelListImportManager
import com.ollitert.llm.server.data.allowlist.RefreshResult
import com.ollitert.llm.server.data.model.Repository
import com.ollitert.llm.server.data.allowlist.RepositoryManager
import com.ollitert.llm.server.data.prefs.SOC
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.allowlist.ModelFactory
import com.ollitert.llm.server.data.repository.DefaultModelStorageRepository
import com.ollitert.llm.server.data.repository.ModelStorageRepository
import com.ollitert.llm.server.data.repository.DefaultPreferencesRepository
import com.ollitert.llm.server.data.repository.PreferencesRepository
import com.ollitert.llm.server.proto.ImportedModel
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.repository.DefaultServerStateRepository
import com.ollitert.llm.server.data.repository.ServerStateRepository
import com.ollitert.llm.server.worker.AllowlistRefreshWorker
import com.ollitert.llm.server.di.DefaultDispatcher
import com.ollitert.llm.server.di.IoDispatcher
import com.ollitert.llm.server.di.MainDispatcher
import com.ollitert.llm.server.runtime.GpuAvailability
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import java.util.UUID
import java.io.File
import java.io.IOException

private const val TAG = "OlliteRT.ModelVM"
data class ModelInitializationStatus(
  val status: ModelInitializationStatusType,
  val error: String = "",
  val initializedBackends: Set<String> = setOf(),
)

enum class ModelInitializationStatusType {
  NOT_INITIALIZED,
  INITIALIZING,
  INITIALIZED,
  ERROR,
}

enum class ModelEmptyReason {
  NONE,
  VERSION_TOO_OLD,
  UNKNOWN,
}

data class ModelManagerUiState(
  val models: List<Model> = listOf(),
  val modelDownloadStatus: Map<String, ModelDownloadStatus> = mapOf(),
  val modelInitializationStatus: Map<String, ModelInitializationStatus> = mapOf(),
  val loadingModelAllowlist: Boolean = true,
  val loadingModelAllowlistError: String = "",
  val allReposDisabled: Boolean = false,
  val selectedModel: Model = EMPTY_MODEL,
  val configValuesUpdateTrigger: Long = 0L,
  val storageUpdateTrigger: Long = 0L,
  val emptyReason: ModelEmptyReason = ModelEmptyReason.NONE,
  val requiredVersion: String? = null,
  val droppedByVersionFilter: Int = 0,
  val totalBeforeFilters: Int = 0,
  /** False until the imported models are read. A failed read or rename leaves some out of [models]. */
  val importedModelsKnown: Boolean = false,
) {
  /** Without all names, an import could replace a model without a question. */
  val modelNamesKnown: Boolean get() = importedModelsKnown && (models.isNotEmpty() || !loadingModelAllowlist)
  val importedModelsUnreadable: Boolean get() = !importedModelsKnown && !loadingModelAllowlist
}

internal fun preserveActiveDownloadStatuses(
  loaded: Map<String, ModelDownloadStatus>,
  previous: Map<String, ModelDownloadStatus>,
  revisionsAtLoadStart: Map<String, Long>,
  currentRevisions: Map<String, Long>,
  inspectedActiveNames: Set<String>?,
  recoveredFailures: Map<String, ModelDownloadStatus> = emptyMap(),
  pendingUpdates: Map<String, ModelFile> = emptyMap(),
): Map<String, ModelDownloadStatus> = loaded.mapValues { (name, diskStatus) ->
  val recent = previous[name]?.takeIf {
    val active = it.status == ModelDownloadStatusType.IN_PROGRESS || it.status == ModelDownloadStatusType.UNZIPPING
    (active && (inspectedActiveNames == null || name in inspectedActiveNames)) ||
      (!active && (currentRevisions[name] ?: 0L) != (revisionsAtLoadStart[name] ?: 0L))
  }
  val failure = recoveredFailures[name]
  recent ?: when {
    inspectedActiveNames?.contains(name) == true -> diskStatus
    diskStatus.status == ModelDownloadStatusType.SUCCEEDED -> {
      if (failure?.updateTarget != null && pendingUpdates[name] == failure.updateTarget) {
        diskStatus.copy(modelScopeAccessDeniedSite = failure.modelScopeAccessDeniedSite, failureId = failure.failureId,
          updateTarget = failure.updateTarget)
      } else diskStatus
    }
    // WorkManager does not retain progress after failure. Use the actual bytes on disk for Retry.
    else -> failure?.copy(receivedBytes = diskStatus.receivedBytes, totalBytes = diskStatus.totalBytes)
      ?: previous[name]?.takeIf {
        inspectedActiveNames == null && it.status == ModelDownloadStatusType.FAILED && it.modelScopeAccessDeniedSite.isNotEmpty()
      } ?: diskStatus
  }
}

/**
 * ViewModel responsible for managing models, their download status, and initialization.
 */
@HiltViewModel
open class ModelManagerViewModel
@Inject
internal constructor(
  private val downloadRepository: DownloadRepository,
  val protoDataStoreRepository: ProtoDataStoreRepository,
  private val lifecycleProvider: OlliteRTLifecycleProvider,
  private val repositoryManager: RepositoryManager,
  @param:ApplicationContext private val context: Context,
  private val preferencesRepository: PreferencesRepository = DefaultPreferencesRepository(context),
  private val serverStateRepository: ServerStateRepository = DefaultServerStateRepository(),
  private val modelStorageRepository: ModelStorageRepository = DefaultModelStorageRepository(context),
  @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  @param:MainDispatcher private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
  private val discoveredModelsRepository: DiscoveredModelsRepository =
    DefaultDiscoveredModelsRepository { context.getExternalFilesDir(null) },
) : ViewModel() {
  // Onboarding flag loads asynchronously — a runBlocking DataStore read here would
  // block ViewModel construction (main thread) on disk I/O. Null means "still
  // loading"; the nav graph waits for a concrete value before picking the
  // start destination so first-run users never skip onboarding.
  private val _onboardingCompleted = MutableStateFlow<Boolean?>(null)
  val onboardingCompleted: StateFlow<Boolean?> = _onboardingCompleted.asStateFlow()

  protected val _uiState = MutableStateFlow(createEmptyUiState())
  val uiState = _uiState.asStateFlow()

  private val repositoryImportRetries = DiscoveredProvider.entries.associateWith { MutableStateFlow(0L) }
  private val importedRepositoryState = DiscoveredProvider.entries.associateWith { provider ->
    val revisions = discoveredModelsRepository.revisions.map { it[provider] }.distinctUntilChanged()
    val snapshots = combine(revisions, repositoryImportRetries.getValue(provider)) { _, _ ->
      discoveredModelsRepository.load(provider).also { snapshot ->
        snapshot.failure?.let { Log.e(TAG, "Could not read ${provider.displayName} imports", it) }
      }
    }
    combine(snapshots, uiState, ::repositoryImportsState)
      .flowOn(ioDispatcher)
      .stateIn(viewModelScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), RepositoryImportsState())
  }

  internal fun repositoryImports(provider: DiscoveredProvider): StateFlow<RepositoryImportsState> =
    importedRepositoryState.getValue(provider)

  internal fun retryRepositoryImports(provider: DiscoveredProvider) {
    repositoryImportRetries.getValue(provider).update { it + 1 }
  }

  private val favoritesLock = Any()
  private val _renamingFavoriteIds = MutableStateFlow<Set<String>>(emptySet())
  val renamingFavoriteIds: StateFlow<Set<String>> = _renamingFavoriteIds.asStateFlow()
  private val _favoriteModels = MutableStateFlow(preferencesRepository.getFavoriteModels().toSet())
  val favoriteModels: StateFlow<Set<String>> = _favoriteModels.asStateFlow()

  fun toggleFavorite(model: Model) {
    val name = model.name
    if (name in _renamingFavoriteIds.value || name in removingModelNames) return
    val provider = DiscoveredProvider.entries.firstOrNull { it.sourceId == model.sourceRepositoryId }
    val toggle: () -> Unit = {
      synchronized(favoritesLock) {
        if (name !in _renamingFavoriteIds.value) {
          val isFavorite = name in preferencesRepository.getFavoriteModels()
          _favoriteModels.value = preferencesRepository.setModelFavorite(name, !isFavorite)
        }
      }
    }
    if (provider == null) {
      toggle()
    } else {
      viewModelScope.launch(ioDispatcher) {
        try {
          discoveredModelsRepository.runIfRegistered(provider, name, toggle)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w(TAG, "Could not update favorite for a discovered model", e)
          _toastErrorChannel.trySend(context.getString(R.string.repository_imports_error))
        }
      }
    }
  }

  private fun removeFavorite(name: String) = synchronized(favoritesLock) {
    _favoriteModels.value = preferencesRepository.setModelFavorite(name, false)
  }

  fun refreshFavoriteModels() = synchronized(favoritesLock) {
    _favoriteModels.value = preferencesRepository.getFavoriteModels().toSet()
  }

  private val _showModelRecommendations = MutableStateFlow(
    preferencesRepository.isShowModelRecommendations()
  )
  val showModelRecommendations: StateFlow<Boolean> = _showModelRecommendations.asStateFlow()

  fun refreshShowModelRecommendations() {
    _showModelRecommendations.value = preferencesRepository.isShowModelRecommendations()
  }

  private val _toastErrorChannel = Channel<String>(Channel.BUFFERED)
  val toastErrorEvents = _toastErrorChannel.receiveAsFlow()

  init {
    viewModelScope.launch(ioDispatcher) {
      _onboardingCompleted.value = try {
        protoDataStoreRepository.isOnboardingCompleted()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // Degrade to completed — failing closed would trap returning users in onboarding.
        Log.w(TAG, "Failed to read onboarding flag, defaulting to completed", e)
        true
      }
    }
  }

  private val importManager = ModelListImportManager(context, protoDataStoreRepository, modelStorageRepository)
  private val importedModelCoordinator = ImportedModelCoordinator(context, protoDataStoreRepository, preferencesRepository)

  fun completeOnboarding() {
    viewModelScope.launch(ioDispatcher) {
      try {
        protoDataStoreRepository.setOnboardingCompleted()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to save that onboarding is complete", e)
      }
    }
  }

  /**
   * True when onboarding should warn that GPU acceleration is unavailable.
   * The warning shows once per device unless the user re-enables it from Settings.
   */
  fun shouldShowGpuUnavailableDialog(): Boolean =
    !GpuAvailability.isOpenClAccessible && !preferencesRepository.isGpuUnavailableDialogShown()

  /** Persists the user's acknowledgment of the GPU-unavailable warning. */
  fun onGpuUnavailableDialogConfirmed() {
    preferencesRepository.setGpuUnavailableDialogShown(true)
  }

  fun getModelByName(name: String): Model? {
    return uiState.value.models.find { it.name == name }
  }

  private fun getAllModels(): List<Model> {
    return uiState.value.models.sortedBy { it.displayName.ifEmpty { it.name } }
  }

  fun getAllDownloadedModels(): List<Model> {
    return getAllModels().filter {
      uiState.value.modelDownloadStatus[it.name]?.status == ModelDownloadStatusType.SUCCEEDED
    }
  }

  fun processModels() = processModels(uiState.value.models)

  private fun processModels(models: List<Model>) {
    val nameToPrefsKey = models
      .filter { !it.imported && it.name != it.downloadFileName }
      .associate { it.name to it.downloadFileName }
    if (nameToPrefsKey.isNotEmpty()) {
      preferencesRepository.migratePerModelKeys(nameToPrefsKey)
    }

    // Imported models historically persisted their complete filename as the default model.
    // Resolve that legacy identity once and persist the new logical ID for future launches.
    val configuredDefault = preferencesRepository.getDefaultModelName()
    val migratedDefault = models.firstOrNull {
      it.imported && it.storageFileName.equals(configuredDefault, ignoreCase = true)
    }
    if (migratedDefault != null) {
      preferencesRepository.setDefaultModelName(migratedDefault.name)
    }

    for (model in models) {
      model.preProcess()
      ModelFactory.restoreInferenceConfig(preferencesRepository, model)
    }
  }

  fun updateConfigValuesUpdateTrigger() {
    _uiState.update { it.copy(configValuesUpdateTrigger = System.currentTimeMillis()) }
  }

  fun getSystemPrompt(prefsKey: String): String = preferencesRepository.getSystemPrompt(prefsKey)
  fun setSystemPrompt(prefsKey: String, prompt: String) = preferencesRepository.setSystemPrompt(prefsKey, prompt)
  fun isCustomPromptsEnabled(): Boolean = preferencesRepository.isCustomPromptsEnabled()
  fun setInferenceConfig(prefsKey: String, configValues: Map<String, Any>) = preferencesRepository.setInferenceConfig(prefsKey, configValues)
  fun getPort(): Int = preferencesRepository.getPort()
  fun getHfToken(): String = preferencesRepository.getHfToken()

  internal fun hasModelScopeToken(international: Boolean): Boolean =
    preferencesRepository.getModelScopeToken(international).isNotBlank()

  private val _acknowledgedModelScopeFailures = MutableStateFlow(preferencesRepository.getAcknowledgedModelScopeFailures())
  internal val acknowledgedModelScopeFailures = _acknowledgedModelScopeFailures.asStateFlow()

  internal fun acknowledgeModelScopeFailure(id: String) {
    _acknowledgedModelScopeFailures.value = preferencesRepository.acknowledgeModelScopeFailure(id)
  }

  private fun notifyStorageChanged() {
    _uiState.update { it.copy(storageUpdateTrigger = System.currentTimeMillis()) }
  }

  fun selectModel(model: Model) {
    if (_uiState.value.selectedModel.name != model.name) {
      _uiState.update { it.copy(selectedModel = model) }
    }
  }

  /** Shared by initial and retry commands until WorkManager reports a terminal state. */
  private val downloadStartGate = DownloadStartGate()
  private val downloadCallbackGate = DownloadCallbackGate()
  private val downloadObservers = mutableMapOf<String, Job>()
  private val downloadStatusRevisions = mutableMapOf<String, Long>()
  private fun markDownloadStatusChanged(name: String) = synchronized(downloadStatusRevisions) {
    downloadStatusRevisions[name] = (downloadStatusRevisions[name] ?: 0L) + 1L
  }
  private fun downloadStatusRevisionSnapshot(): Map<String, Long> = synchronized(downloadStatusRevisions) {
    downloadStatusRevisions.toMap()
  }
  private val removingModelNames = mutableSetOf<String>()
  private val cancelingDownloadNames = mutableSetOf<String>()
  private val downloadPreparations = mutableMapOf<String, Job>()
  private var recoveringDownloads = false
  private var recoveringModelNames: Set<String> = emptySet()
  private var downloadInspectionAvailable = false

  private fun enqueueModelDownload(model: Model, huggingFaceAccess: HuggingFaceDownloadAccess) {
    val generation = invalidateDownloadObservation(model.name)
    val request = downloadRepository.downloadModel(model, huggingFaceAccess)
    observeDownload(model, request.id, generation, request.enqueue)
  }

  private fun invalidateDownloadObservation(name: String): Long {
    val generation = downloadCallbackGate.next(name)
    downloadObservers.remove(name)?.cancel()
    return generation
  }

  private fun observeDownload(model: Model, workerId: UUID, generation: Long, enqueue: Operation? = null) {
    val name = model.name
    val observer = viewModelScope.launch(mainDispatcher, start = CoroutineStart.LAZY) {
      var workerCanceled = false
      try {
        enqueue?.await()
        downloadRepository.observeWorkerProgress(workerId, model.totalBytes).collect { status ->
          if (downloadCallbackGate.isCurrent(name, generation)) {
            // Cancellation describes work, not the state of its files.
            if (status.status == ModelDownloadStatusType.NOT_DOWNLOADED) workerCanceled = true
            else publishWorkerDownloadStatus(model, status, generation)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Could not observe download for '$name'", e)
        if (downloadCallbackGate.isCurrent(name, generation)) {
          // A failed status read cannot tell us whether WorkManager is still writing the file.
          downloadInspectionAvailable = false
          downloadStartGate.release(name)
          val message = context.getString(R.string.model_download_inspection_failed)
          _uiState.update { it.copy(loadingModelAllowlistError = message) }
          if (model.updatable && enqueue != null) loadModelAllowlist()
        }
      } finally {
        if (downloadObservers[name] === currentCoroutineContext()[Job]) {
          downloadObservers.remove(name)
          // Explicit cancellation owns cleanup. A delayed terminal event must still
          // use disk reconciliation if that cleanup no longer owns this model.
          if (workerCanceled && name !in cancelingDownloadNames) {
            downloadStartGate.release(name)
            loadModelAllowlist()
          }
        }
      }
    }
    downloadObservers.put(name, observer)?.cancel()
    observer.start()
  }

  private suspend fun publishWorkerDownloadStatus(model: Model, status: ModelDownloadStatus, generation: Long) {
    if (status.status == ModelDownloadStatusType.SUCCEEDED && isDiscoveredSource(model.sourceRepositoryId) &&
      correctDiscoveredModel(model)
    ) startModelAllowlistLoad(isManualRetry = false)
    val catalogModel = uiState.value.models.firstOrNull { it.name == model.name } ?: model
    val latest = catalogModel.latestModelFile
    if ((!model.updatable && !catalogModel.updatable) || latest == null ||
      (status.status != ModelDownloadStatusType.SUCCEEDED && status.status != ModelDownloadStatusType.FAILED)
    ) {
      setDownloadStatus(model, status)
      return
    }
    val resolved = catalogModel.copy(version = latest.commitHash, downloadFileName = latest.fileName, configs = emptyList())
    val onDisk = withContext(ioDispatcher) { modelStorageRepository.getModelDownloadStatus(resolved) }
    if (!downloadCallbackGate.isCurrent(model.name, generation)) return

    if (onDisk.status == ModelDownloadStatusType.SUCCEEDED) {
      // A catalog refresh may have changed the target version while this worker was active.
      val shown = uiState.value.models.firstOrNull { it.name == model.name && it.latestModelFile == latest }
      if (model.latestModelFile == latest) applyInstalledVersion(model, resolved)
      if (shown != null && shown !== model) applyInstalledVersion(shown, resolved)
      if (status.status == ModelDownloadStatusType.FAILED) {
        _toastErrorChannel.trySend(context.getString(R.string.model_update_kept_installed, status.errorMessage))
        val stillPending = status.updateTarget != null && status.updateTarget == resolved.pendingUpdateFile()
        setDownloadStatus(model, if (stillPending) onDisk.copy(
          modelScopeAccessDeniedSite = status.modelScopeAccessDeniedSite,
          failureId = status.failureId,
          updateTarget = status.updateTarget,
        ) else onDisk)
        return
      }
    }
    if (status.status == ModelDownloadStatusType.SUCCEEDED && onDisk.status != ModelDownloadStatusType.SUCCEEDED) {
      val message = context.getString(R.string.download_error_finalize)
      setDownloadStatus(model, onDisk.copy(status = ModelDownloadStatusType.FAILED, errorMessage = message))
    } else {
      setDownloadStatus(model, if (status.status == ModelDownloadStatusType.SUCCEEDED) onDisk else status)
      if (status.status == ModelDownloadStatusType.SUCCEEDED) startModelAllowlistLoad(isManualRetry = false)
    }
  }

  private fun applyInstalledVersion(target: Model, resolved: Model) {
    target.version = resolved.version
    target.downloadFileName = resolved.downloadFileName
    target.updatable = resolved.updatable
    if (resolved.updatable) target.applyUpdateHints(context.getString(R.string.config_hint_requires_model_update))
    else clearUpdateHints(target)
  }

  // The caller holds the same lock used by the download worker and server startup.
  private fun removableDiskStatus(model: Model, expected: ModelDownloadStatusType? = null): ModelDownloadStatusType? {
    // Catalog names can normalize to the same folder. Never delete a shared folder from one row.
    if (!model.imported && uiState.value.models.any {
        !it.imported && it.name != model.name && it.normalizedName.equals(model.normalizedName, ignoreCase = true)
      }
    ) return null
    if (serverStateRepository.secondaryModels.value.activeNames.any { it.equals(model.name, ignoreCase = true) }) return null
    val unfinished = downloadRepository.hasUnfinishedDownload(model.name)
    // The status probe can select an older version. Keep that change off the UI's model instance.
    val status = modelStorageRepository.getModelDownloadStatus(model.copy(configs = emptyList())).status
    return status.takeIf {
      canRemoveModelFiles(model.name, status, serverStateRepository.activeModelName.value,
        serverStateRepository.status.value, ModelDownloadLocks.isCleanupPending(), unfinished, expected ?: status)
    }
  }

  internal suspend fun inspectDiscoveredModelRemoval(model: Model): ModelDownloadStatusType? {
    if (!downloadInspectionAvailable || !isDiscoveredSource(model.sourceRepositoryId) ||
      !canInspectDiscoveredRemoval(uiState.value.modelDownloadStatus[model.name]?.status)
    ) {
      return null
    }
    return try {
      withContext(ioDispatcher) {
        ModelDownloadLocks.tryWithModel(model.name) {
          val provider = DiscoveredProvider.entries.first { it.sourceId == model.sourceRepositoryId }
          val exists = discoveredModelsRepository.read(provider).any { it.allowed.name == model.name }
          if (exists) removableDiskStatus(model) else null
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.w(TAG, "Could not inspect discovered model removal", e)
      null
    }
  }

  internal fun removeDiscoveredModel(model: Model, confirmedStatus: ModelDownloadStatusType,
    onResult: (Boolean) -> Unit) {
    if (!downloadInspectionAvailable || model.name in recoveringModelNames || model.name in cancelingDownloadNames ||
      !isDiscoveredSource(model.sourceRepositoryId) || !downloadStartGate.tryAcquire(model.name)
    ) {
      onResult(false)
      return
    }
    val status = _uiState.value.modelDownloadStatus[model.name]?.status
    if (!canInspectDiscoveredRemoval(status)) {
      downloadStartGate.release(model.name)
      onResult(false)
      return
    }
    removingModelNames.add(model.name)
    allowlistLoadJob?.cancel()
    var removalGeneration = allowlistLoadGenerationGate.beginLoad()
    viewModelScope.launch(mainDispatcher) {
      try {
        val removed = withContext(ioDispatcher) {
          ModelDownloadLocks.tryWithModel(model.name) {
            if (removableDiskStatus(model, confirmedStatus) == null) false
            else {
              DefaultModelGuard.beginRemoval(model.name)
              var removed = false
              val provider = DiscoveredProvider.entries.first { it.sourceId == model.sourceRepositoryId }
              try {
                removed = discoveredModelsRepository.remove(provider, model.name, model.normalizedName) {
                  preferencesRepository.clearDiscoveredModelReferences(model.name)
                }
                if (removed) {
                  try { preferencesRepository.clearInferenceConfig(model.prefsKey) }
                  catch (e: Exception) { Log.w(TAG, "Could not clear removed model settings", e) }
                }
                removed
              } finally {
                // Run cleanup verification under NonCancellable so cancelling the ViewModel scope
                // still restores or releases DefaultModelGuard cleanly.
                val usable = withContext(NonCancellable) {
                  if (removed) {
                    false
                  } else {
                    try {
                      discoveredModelsRepository.read(provider).any { it.allowed.name == model.name } &&
                        modelStorageRepository.getModelDownloadStatus(model.copy(configs = emptyList())).status == ModelDownloadStatusType.SUCCEEDED
                    } catch (e: CancellationException) {
                      throw e
                    } catch (e: Exception) {
                      Log.w(TAG, "Could not inspect removed model usability", e)
                      false
                    }
                  }
                }
                DefaultModelGuard.finishRemoval(model.name, usable)
              }
            }
          }
        }
        if (removed == true) {
          // This also removes models without a complete file.
          logModelDeleted(model, confirmedStatus)
          notifyStorageChanged()
          allowlistLoadJob?.cancel()
          removalGeneration = allowlistLoadGenerationGate.beginLoad()
          _uiState.update { current ->
            current.copy(
              models = current.models.filterNot { it.name == model.name },
              modelDownloadStatus = current.modelDownloadStatus - model.name,
            )
          }
          // The removal stopped a load that would have read the imported models.
          if (!_uiState.value.importedModelsKnown) loadModelAllowlist()
        } else {
          // File removal can fail partway; reload the authoritative disk status.
          notifyStorageChanged()
          loadModelAllowlist()
        }
        onResult(removed == true)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to remove discovered model", e)
        notifyStorageChanged()
        loadModelAllowlist()
        onResult(false)
      } finally {
        allowlistLoadGenerationGate.publishIfCurrent(removalGeneration) {
          _uiState.update { it.copy(loadingModelAllowlist = false) }
        }
        // The preference transaction can complete before the catalog write reports a failure.
        refreshFavoriteModels()
        removingModelNames.remove(model.name)
        downloadStartGate.release(model.name)
      }
    }
  }

  private fun reserveDownloadStart(model: Model): Boolean {
    if (!downloadInspectionAvailable) {
      _toastErrorChannel.trySend(context.getString(R.string.model_download_inspection_failed))
      return false
    }
    if (model.name in recoveringModelNames) {
      _toastErrorChannel.trySend(context.getString(R.string.model_download_recovering))
      return false
    }
    if (model.imported || model.name in removingModelNames || model.name in cancelingDownloadNames) return false
    if (isDiscoveredSource(model.sourceRepositoryId) && _uiState.value.models.none { it.name == model.name }) {
      return false
    }
    val reserved = downloadStartGate.tryAcquire(model.name)
    if (!reserved) Log.d(TAG, "Ignoring duplicate download start for '${model.name}'")
    return reserved
  }

  private fun startReservedDownload(model: Model, access: HuggingFaceDownloadAccess): Boolean {
    setDownloadStatus(model, ModelDownloadStatus(ModelDownloadStatusType.IN_PROGRESS))
    return try {
      enqueueModelDownload(model, access)
      true
    } catch (e: CancellationException) {
      downloadStartGate.release(model.name)
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Could not enqueue the model download", e)
      val message = context.getString(R.string.model_download_start_failed)
      if (model.pendingUpdateFile() != null) {
        setDownloadStatus(model, ModelDownloadStatus(ModelDownloadStatusType.SUCCEEDED))
        _toastErrorChannel.trySend(context.getString(R.string.model_update_kept_installed, message))
      } else {
        setDownloadStatus(model, ModelDownloadStatus(ModelDownloadStatusType.FAILED, errorMessage = message))
        _toastErrorChannel.trySend(message)
      }
      false
    }
  }

  fun downloadModel(model: Model, useHuggingFaceToken: Boolean? = null): Boolean {
    if (!reserveDownloadStart(model)) return false
    val update = model.pendingUpdateFile()
    if (model.updatable && update == null) {
      downloadStartGate.release(model.name)
      _toastErrorChannel.trySend(context.getString(R.string.model_download_start_failed))
      return false
    }
    val access = when (useHuggingFaceToken) {
      true -> HuggingFaceDownloadAccess.AUTHENTICATED
      false -> HuggingFaceDownloadAccess.ANONYMOUS
      // Update actions can start directly without a fresh access probe.
      null -> HuggingFaceDownloadAccess.IF_REQUIRED
    }
    val preparation = viewModelScope.launch(mainDispatcher, start = CoroutineStart.LAZY) {
      var enqueued = false
      try {
        val reset = withContext(ioDispatcher) {
          ModelDownloadLocks.tryWithModel(model.name) {
            val diskStatus = removableDiskStatus(model) ?: return@tryWithModel false
            if (update != null) {
              val latestModel = model.copy(
                version = update.commitHash,
                downloadFileName = update.fileName,
                updatableModelFiles = emptyList(),
                configs = emptyList(),
              )
              return@tryWithModel diskStatus == ModelDownloadStatusType.SUCCEEDED &&
                modelStorageRepository.getModelDownloadStatus(latestModel).status != ModelDownloadStatusType.SUCCEEDED
            }
            if (diskStatus == ModelDownloadStatusType.SUCCEEDED) return@tryWithModel false
            deleteDownloadFiles(model)
            true
          }
        }
        if (reset != true) {
          showDownloadDeletionUnavailable()
          return@launch
        }
        if (model.name in cancelingDownloadNames) return@launch
        if (update != null) {
          val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
          manager?.cancel(AllowlistRefreshWorker.modelUpdateNotificationId(model.name))
        } else {
          publishDownloadDeletion(model)
        }
        enqueued = startReservedDownload(model, access)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        reportDownloadDeletionFailed(e)
      } finally {
        if (downloadPreparations[model.name] === currentCoroutineContext()[Job]) {
          downloadPreparations.remove(model.name)
          if (!enqueued) downloadStartGate.release(model.name)
        }
      }
    }
    downloadPreparations[model.name] = preparation
    preparation.start()
    return true
  }

  fun cancelDownloadModel(model: Model) {
    if (model.imported || model.name in removingModelNames || !cancelingDownloadNames.add(model.name)) return
    downloadPreparations.remove(model.name)?.cancel()
    viewModelScope.launch(mainDispatcher) {
      try {
        val removed = withContext(ioDispatcher) {
          val canceledUpdates = downloadRepository.cancelUnfinishedModelDownload(model.name)
          // WorkManager can acknowledge cancellation while the worker still owns its files.
          withTimeoutOrNull(DOWNLOAD_READ_TIMEOUT_MS.toLong()) {
            ModelDownloadLocks.withModel(model.name) {
              val diskStatus = removableDiskStatus(model)
              if (canceledUpdates.isNotEmpty() && diskStatus != null) {
                for (version in canceledUpdates) {
                  val stage = File(model.normalizedName, modelUpdateStagingDirectory(version))
                  if (!modelStorageRepository.deleteDirFromExternalFilesDir(stage.path)) {
                    throw IOException("Could not remove the staged model update")
                  }
                }
                return@withModel false // Reconcile the version that is still installed.
              }
              when (diskStatus) {
                ModelDownloadStatusType.NOT_DOWNLOADED, ModelDownloadStatusType.PARTIALLY_DOWNLOADED -> {
                  deleteDownloadFiles(model)
                  true
                }
                else -> false
              }
            }
          }
        }
        when (removed) {
          true -> {
            invalidateDownloadObservation(model.name)
            publishDownloadDeletion(model)
            notifyStorageChanged()
          }
          false -> {
            loadModelAllowlist()
            return@launch
          }
          null -> {
            showDownloadDeletionUnavailable()
            loadModelAllowlist()
            return@launch
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Could not cancel the model download and clear its files", e)
        showDownloadDeletionUnavailable()
        loadModelAllowlist()
        return@launch
      } finally {
        cancelingDownloadNames.remove(model.name)
        downloadStartGate.release(model.name)
      }
      processPendingDownloads()
    }
  }

  fun retryDownloadModel(model: Model): Boolean {
    return reserveDownloadStart(model) && startReservedDownload(model, HuggingFaceDownloadAccess.IF_REQUIRED)
  }

  fun cancelModelDownloadByName(modelName: String) {
    val model = getAllModels().find { it.name == modelName } ?: return
    cancelDownloadModel(model)
  }

  private fun deleteDownloadFiles(model: Model) {
    if (!modelStorageRepository.deleteDirFromExternalFilesDir(model.normalizedName)) {
      throw IOException("Could not remove the model's download directory")
    }
  }

  private fun publishDownloadDeletion(model: Model) {
    serverStateRepository.clearErrorIfModel(model.name)
    if (model.updatable) {
      model.updatable = false
      model.latestModelFile?.let {
        model.version = it.commitHash
        model.downloadFileName = it.fileName
      }
      clearUpdateHints(model)
    }

    markDownloadStatusChanged(model.name)
    _uiState.update { current ->
      val models = if (current.allReposDisabled && !isDiscoveredSource(model.sourceRepositoryId)) {
        current.models.filter { it.name != model.name }
      } else {
        current.models
      }
      current.copy(
        models = models,
        modelDownloadStatus = current.modelDownloadStatus +
          (model.name to ModelDownloadStatus(ModelDownloadStatusType.NOT_DOWNLOADED)),
      )
    }
  }

  private fun logModelDeleted(model: Model, status: ModelDownloadStatusType = ModelDownloadStatusType.SUCCEEDED) {
    Log.note(TAG, "The user deleted the model ${model.name} ($status, ${model.sizeInBytes} bytes)")
    if (!preferencesRepository.isVerboseDebugEnabled()) return
    RequestLogStore.addEvent(
      "Model deleted: ${model.name} (${model.sizeInBytes.humanReadableSize()})",
      level = LogLevel.DEBUG,
      modelName = model.name,
      category = EventCategory.MODEL,
    )
  }

  private fun clearUpdateHints(model: Model) {
    for (config in model.configs) {
      if (config.requiresModelUpdate) config.subtitle = null
    }
  }

  private fun reportDownloadDeletionFailed(error: Exception) {
    Log.e(TAG, "Could not remove model files", error)
    _toastErrorChannel.trySend(context.getString(R.string.model_download_delete_failed))
    notifyStorageChanged()
    loadModelAllowlist()
  }

  private fun showDownloadDeletionUnavailable() {
    _toastErrorChannel.trySend(context.getString(R.string.model_download_delete_unavailable))
  }

  fun deleteModelAndRefreshStorage(model: Model) {
    if (!downloadInspectionAvailable || model.name in recoveringModelNames ||
      model.name in cancelingDownloadNames ||
      model.name in _renamingFavoriteIds.value || !downloadStartGate.tryAcquire(model.name)
    ) {
      showDownloadDeletionUnavailable()
      return
    }

    viewModelScope.launch(mainDispatcher) {
      try {
        val removed = withContext(ioDispatcher) {
          ModelDownloadLocks.tryWithModel(model.name) {
            if (removableDiskStatus(model, ModelDownloadStatusType.SUCCEEDED) == null) return@tryWithModel false
            if (model.imported) {
              importedModelCoordinator.deleteImportedModelRecord(model.storageFileName)
            } else {
              deleteDownloadFiles(model)
            }
            true
          }
        }
        if (removed != true) {
          showDownloadDeletionUnavailable()
          return@launch
        }

        logModelDeleted(model)
        // The default model has a fallback at the next start. The secondary model has none, so its start would fail.
        for (type in ModelType.entries - ModelType.CHAT) {
          if (preferencesRepository.getSecondaryModelName(type) == model.name) preferencesRepository.setSecondaryModelName(type, null)
        }
        invalidateDownloadObservation(model.name)
        if (model.imported) {
          allowlistLoadJob?.cancel()
          allowlistLoadGenerationGate.beginLoad()
          removeFavorite(model.name)
          serverStateRepository.clearErrorIfModel(model.name)
          markDownloadStatusChanged(model.name)
          _uiState.update { current ->
            current.copy(
              models = current.models.filterNot { it.name == model.name },
              modelDownloadStatus = current.modelDownloadStatus - model.name,
            )
          }
          loadModelAllowlist()
        } else {
          publishDownloadDeletion(model)
        }
        notifyStorageChanged()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        reportDownloadDeletionFailed(e)
      } finally {
        downloadStartGate.release(model.name)
      }
    }
  }

  private fun setDownloadStatus(curModel: Model, status: ModelDownloadStatus) {
    if (curModel.name in removingModelNames) return
    if (isDiscoveredSource(curModel.sourceRepositoryId) && _uiState.value.models.none { it.name == curModel.name }) return
    markDownloadStatusChanged(curModel.name)
    if (
      status.status == ModelDownloadStatusType.SUCCEEDED ||
        status.status == ModelDownloadStatusType.FAILED
    ) {
      downloadStartGate.release(curModel.name)
    }
    if (status.status == ModelDownloadStatusType.FAILED) {
      deleteFileFromExternalFilesDir(curModel.downloadFileName)
    }

    val now = if (status.status == ModelDownloadStatusType.SUCCEEDED) System.currentTimeMillis() else null
    _uiState.update { current ->
      val statusMap = current.modelDownloadStatus.toMutableMap()
      statusMap[curModel.name] = status
      var updated = current.copy(modelDownloadStatus = statusMap)
      if (now != null) {
        updated = updated.copy(storageUpdateTrigger = now)
      }
      updated
    }
    if (status.status == ModelDownloadStatusType.SUCCEEDED || status.status == ModelDownloadStatusType.FAILED) {
      processPendingDownloads()
    }
  }

  fun getModelUrlResponse(model: Model, accessToken: String? = null): ModelUrlResult {
    val result = probeModelUrl(model.url, accessToken)
    if (result is ModelUrlResult.Error) {
      Log.e(TAG, result.message)
    }
    return result
  }

  private val _localModelImport = MutableStateFlow<LocalModelImportState>(LocalModelImportState.Idle)
  internal val localModelImport = _localModelImport.asStateFlow()

  internal fun importLocalModel(uri: Uri, info: ImportedModel) {
    if (!_localModelImport.compareAndSet(LocalModelImportState.Idle, LocalModelImportState.Copying(info))) return
    viewModelScope.launch(mainDispatcher) {
      try {
        val imported = withContext(ioDispatcher) {
          importedModelCoordinator.importFile(uri, info) { progress ->
            _localModelImport.value = LocalModelImportState.Copying(info, progress)
          }
        }
        // A load started during the file copy may still contain the old registry snapshot.
        allowlistLoadJob?.cancel()
        allowlistLoadGenerationGate.beginLoad()
        addImportedLlmModel(imported)
        loadModelAllowlist()
        _localModelImport.value = LocalModelImportState.Complete
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to import local model", e)
        val message = when (e) {
          is UnregisteredImportFileException -> R.string.error_import_existing_file
          is ImportedModelRecoveryException -> R.string.imported_model_recovery_error
          else -> R.string.error_import_failed
        }
        _localModelImport.value = LocalModelImportState.Failed(context.getString(message))
        loadModelAllowlist()
      }
    }
  }

  internal fun dismissLocalModelImport() {
    _localModelImport.update { if (it is LocalModelImportState.Copying) it else LocalModelImportState.Idle }
  }

  private fun addImportedLlmModel(info: ImportedModel) {
    Log.note(TAG, "The user imported the model ${info.fileName} (${info.fileSize} bytes)")
    val model = importedModelCoordinator.buildAndRestoreImportedModel(info)
    if (preferencesRepository.isVerboseDebugEnabled()) {
      RequestLogStore.addEvent(
        "Model imported: ${info.fileName} (${info.fileSize.humanReadableSize()})",
        level = LogLevel.DEBUG,
        modelName = model.name,
        category = EventCategory.MODEL,
      )
    }

    val now = System.currentTimeMillis()
    _uiState.update { current ->
      val updatedModels = current.models
        .filter { !(it.imported && it.storageFileName == info.fileName) }
        .plus(model)
      val statusMap = current.modelDownloadStatus.toMutableMap()
      val initMap = current.modelInitializationStatus.toMutableMap()
      statusMap[model.name] = ModelDownloadStatus(
        status = ModelDownloadStatusType.SUCCEEDED,
        receivedBytes = info.fileSize,
        totalBytes = info.fileSize,
      )
      initMap[model.name] = ModelInitializationStatus(
        status = ModelInitializationStatusType.NOT_INITIALIZED,
      )
      current.copy(
        models = updatedModels,
        modelDownloadStatus = statusMap,
        modelInitializationStatus = initMap,
        storageUpdateTrigger = now,
      )
    }

  }

  /** The file cannot always be checked before its download. Returns true if its settings were wrong. */
  private suspend fun correctDiscoveredModel(model: Model): Boolean = try {
    withContext(ioDispatcher) {
      val target = checkLocalModelFile { File(model.getPath(context)).inputStream() }
      val provider = DiscoveredProvider.entries.first { it.sourceId == model.sourceRepositoryId }
      val entry = discoveredModelsRepository.read(provider).first { it.allowed.name == model.name }
      val saved = entry.record.toDefaults()
      val corrected = saved.correctedBy(target)
      if (corrected == saved) return@withContext false
      discoveredModelsRepository.updateDefaults(entry, entry.record.displayName ?: entry.allowed.name, corrected) {
        preferencesRepository.clearInferenceConfig(entry.allowed.modelFile)
      }
      true
    }
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    Log.w(TAG, "Could not correct the settings of a downloaded model", e)
    false
  }

  internal suspend fun readDiscoveredModelDefaults(model: Model): DiscoveredModelEntry? {
    return try {
      val provider = DiscoveredProvider.entries.first { it.sourceId == model.sourceRepositoryId }
      withContext(ioDispatcher) { discoveredModelsRepository.read(provider).first { it.allowed.name == model.name } }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "Could not read discovered model defaults", e)
      _toastErrorChannel.trySend(context.getString(R.string.models_failed_to_load))
      null
    }
  }

  internal fun updateDiscoveredModelDefaults(
    expected: DiscoveredModelEntry,
    name: String,
    defaults: ModelDefaults,
    onResult: (Boolean) -> Unit,
  ) {
    viewModelScope.launch(mainDispatcher) {
      try {
        withContext(ioDispatcher) {
          discoveredModelsRepository.updateDefaults(expected, name, defaults) {
            preferencesRepository.clearInferenceConfig(expected.allowed.modelFile)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Could not update discovered model defaults", e)
        startModelAllowlistLoad(isManualRetry = false)
        onResult(false)
        return@launch
      }
      startModelAllowlistLoad(isManualRetry = false)
      try {
        RequestLogStore.addEvent(
          "Model defaults updated",
          modelName = expected.allowed.name,
          category = EventCategory.MODEL,
        )
      } catch (e: Exception) {
        Log.w(TAG, "Could not log the saved model defaults", e)
      }
      onResult(true)
    }
  }

  fun updateImportedModelDefaults(expected: ImportedModel, updatedInfo: ImportedModel) {
    viewModelScope.launch(ioDispatcher) {
      try {
        val updatedModel = importedModelCoordinator.updateDefaults(expected, updatedInfo)
        _uiState.update { current ->
          val updatedModels = current.models.map { m ->
            if (m.imported && m.storageFileName == updatedInfo.fileName) updatedModel else m
          }
          current.copy(models = updatedModels)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Could not update imported model settings", e)
        _toastErrorChannel.trySend(context.getString(R.string.error_model_settings_update_failed))
        loadModelAllowlist()
      }
    }
  }

  fun renameImportedModel(
    oldFileName: String,
    newFileName: String,
    displayName: String,
    onResult: (Boolean) -> Unit,
  ) {
    val oldId = ModelFactory.importedModelId(oldFileName)
    val accepted = synchronized(favoritesLock) {
      if (oldId in _renamingFavoriteIds.value) false else {
        _renamingFavoriteIds.value = _renamingFavoriteIds.value + oldId
        true
      }
    }
    if (!accepted) { onResult(false); return }
    // Prevent a load started before the rename from publishing the old file name.
    allowlistLoadJob?.cancel()
    allowlistLoadGenerationGate.beginLoad()
    _uiState.update { it.copy(loadingModelAllowlist = false) }
    viewModelScope.launch(ioDispatcher) {
      try {
        var originalRecord: ImportedModel? = null
        val updatedModel = try {
          originalRecord = protoDataStoreRepository.readImportedModels().firstOrNull { it.fileName == oldFileName }
          if (oldFileName == newFileName) {
            importedModelCoordinator.renameOnlyDisplayName(oldFileName, displayName)
          } else {
            importedModelCoordinator.renameFileAndRecord(oldFileName, newFileName, displayName)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.e(TAG, "Imported model rename did not complete; checking recovery", e)
          // The file may already have moved, so do not leave the old card actionable.
          _uiState.update { state ->
            state.copy(models = state.models.filterNot { it.name == oldId }, importedModelsKnown = false)
          }
          try {
            val records = protoDataStoreRepository.readImportedModels()
            refreshFavoriteModels()
            loadModelAllowlist()
            val expected = originalRecord?.toBuilder()?.setFileName(newFileName)?.setDisplayName(displayName)?.build()
            records.firstOrNull { it == expected }?.let(importedModelCoordinator::buildAndRestoreImportedModel)
          } catch (recoveryError: CancellationException) {
            throw recoveryError
          } catch (recoveryError: Exception) {
            Log.e(TAG, "Imported model rename recovery failed", recoveryError)
            _uiState.update { state -> state.copy(
              models = state.models.filterNot { it.name == oldId },
              loadingModelAllowlist = false,
              loadingModelAllowlistError = context.getString(R.string.imported_model_recovery_error),
            ) }
            null
          }
        }
        if (updatedModel == null) {
          withContext(mainDispatcher) { onResult(false) }
          return@launch
        }

        if (oldFileName != newFileName) refreshFavoriteModels()
        _uiState.update { current ->
          val oldModel = current.models.firstOrNull { it.imported && it.storageFileName == oldFileName }
          val oldModelName = oldModel?.name
          val updatedModels = current.models.map { model ->
            if (model.imported && model.storageFileName == oldFileName) updatedModel else model
          }
          val downloadStatus = current.modelDownloadStatus.toMutableMap()
          val initializationStatus = current.modelInitializationStatus.toMutableMap()
          if (oldModelName != null) {
            downloadStatus.remove(oldModelName)?.let { downloadStatus[updatedModel.name] = it }
            initializationStatus.remove(oldModelName)?.let { initializationStatus[updatedModel.name] = it }
          }
          current.copy(
            models = updatedModels,
            modelDownloadStatus = downloadStatus,
            modelInitializationStatus = initializationStatus,
          )
        }
        loadModelAllowlist()
        withContext(mainDispatcher) { onResult(true) }
      } finally {
        synchronized(favoritesLock) { _renamingFavoriteIds.value = _renamingFavoriteIds.value - oldId }
      }
    }
  }

  /** Partial downloads that can continue. With a refused link they wait until the user removes them. */
  private fun resumableDownloads(): List<Model> {
    val statuses = uiState.value.modelDownloadStatus
    return uiState.value.models.filter {
      statuses[it.name]?.status == ModelDownloadStatusType.PARTIALLY_DOWNLOADED && !it.downloadRefused &&
        it.name !in removingModelNames && it.name !in cancelingDownloadNames
    }
  }

  private fun processPendingDownloads() {
    val statuses = uiState.value.modelDownloadStatus
    if (!downloadInspectionAvailable || recoveringDownloads || statuses.values.any {
        it.status == ModelDownloadStatusType.IN_PROGRESS || it.status == ModelDownloadStatusType.UNZIPPING
      }) return
    val pending = resumableDownloads()
    if (pending.isEmpty()) return
    recoveringDownloads = true
    recoveringModelNames = pending.mapTo(mutableSetOf()) { it.name }
    pending.forEach { invalidateDownloadObservation(it.name) }
    downloadRepository.cancelDownloads(pending.map { it.name }) { cancelled ->
      viewModelScope.launch(mainDispatcher) {
        try {
          if (!cancelled) {
            _toastErrorChannel.trySend(context.getString(R.string.model_download_recovery_failed))
            pending.forEach { model ->
              val previous = uiState.value.modelDownloadStatus[model.name]
              if (previous?.status == ModelDownloadStatusType.PARTIALLY_DOWNLOADED) {
                setDownloadStatus(model, previous.copy(status = ModelDownloadStatusType.FAILED))
              }
            }
            return@launch
          }
          for (model in pending) {
            val partialStatus = uiState.value.modelDownloadStatus[model.name]
            if (uiState.value.models.none { it.name == model.name } ||
              partialStatus?.status != ModelDownloadStatusType.PARTIALLY_DOWNLOADED ||
              model.name in removingModelNames || model.name in cancelingDownloadNames || !downloadStartGate.tryAcquire(model.name)) continue
            setDownloadStatus(model, ModelDownloadStatus(status = ModelDownloadStatusType.IN_PROGRESS))
            try {
              enqueueModelDownload(model, HuggingFaceDownloadAccess.IF_REQUIRED)
            } catch (e: Exception) {
              downloadStartGate.release(model.name)
              Log.e(TAG, "Could not resume model download", e)
              setDownloadStatus(model, partialStatus.copy(status = ModelDownloadStatusType.FAILED))
            }
          }
        } finally {
          recoveringDownloads = false
          recoveringModelNames = emptySet()
          if (cancelled && resumableDownloads().any { model -> pending.none { it.name == model.name } }) processPendingDownloads()
        }
      }
    }
  }

  private val allowlistLoadCoordinator = AllowlistLoadCoordinator(
    context = context,
    protoDataStoreRepository = protoDataStoreRepository,
    repositoryManager = repositoryManager,
    modelStorageRepository = modelStorageRepository,
    importManager = importManager,
    preferencesRepository = preferencesRepository,
    discoveredModelsRepository = discoveredModelsRepository,
  )

  fun isModelSupportedOnDevice(allowedModel: AllowedModel): Boolean {
    return allowlistLoadCoordinator.isModelSupportedOnDevice(allowedModel)
  }

  /**
   * Active allowlist load. Job ownership is changed only on [mainDispatcher],
   * while the generation gate makes the freshness check and publication one
   * indivisible operation.
   */
  private var allowlistLoadJob: Job? = null
  private val allowlistLoadGenerationGate = AllowlistLoadGenerationGate()

  private data class PreparedAllowlistLoad(
    val loadedUiState: ModelManagerUiState,
    val cachedCatalogStatuses: Map<String, ModelDownloadStatus>?,
    val toastError: String?,
    val downloadRevisionsAtStart: Map<String, Long>,
    val downloadWork: ModelDownloadWork?,
  )

  fun loadModelAllowlist(isManualRetry: Boolean = false) {
    viewModelScope.launch(mainDispatcher) {
      startModelAllowlistLoad(isManualRetry)
    }
  }

  private fun startModelAllowlistLoad(isManualRetry: Boolean) {
    _uiState.update {
      it.copy(loadingModelAllowlist = true, loadingModelAllowlistError = "", allReposDisabled = false)
    }

    allowlistLoadJob?.cancel()
    val generation = allowlistLoadGenerationGate.beginLoad()
    allowlistLoadJob = viewModelScope.launch(mainDispatcher) {
      val downloadRevisionsAtStart = downloadStatusRevisionSnapshot()
      val cachedCatalog = uiState.value.models.filterNot { it.imported }
      val displayedFailures = uiState.value.modelDownloadStatus.values.mapNotNullTo(mutableSetOf()) {
        it.failureId.takeIf { _ -> it.modelScopeAccessDeniedSite.isNotEmpty() }
      }
      val preparedLoad = try {
        withContext(ioDispatcher) {
          var toastError: String? = null
          val result = allowlistLoadCoordinator.loadAllowlist(
            isManualRetry = isManualRetry,
            onToastError = { message -> toastError = message },
          )
          val downloadWork = try {
            val acknowledgedBeforeInspection = preferencesRepository.getAcknowledgedModelScopeFailures()
            val work = downloadRepository.getModelDownloadWork()
            // Only prune IDs seen before a successful snapshot so a concurrent dismissal survives.
            val retainedIds = work.accessDenied.values.mapTo(mutableSetOf()) { it.failureId }
            preferencesRepository.forgetModelScopeFailureAcknowledgements(
              acknowledgedBeforeInspection.toSet() - retainedIds - displayedFailures,
            )
            work
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Log.e(TAG, "Could not inspect pending downloads", e)
            toastError = context.getString(R.string.model_download_inspection_failed)
            null
          }
          // Read files after the WorkManager snapshot: an unobserved worker may
          // finish between the two reads, and its final file must win over a stale partial.
          val loadedUiState = prepareLoadedUiState(result)
          val cachedCatalogStatuses = if (result.models.isEmpty() && result.errorMessage.isNotEmpty() && !result.isRawAllowlist) {
            // Keep cached rows, but inspect their files just as for a successful catalog refresh.
            // The probe may change a model's selected version and update hints.
            cachedCatalog.associate { model -> model.name to getModelDownloadStatus(model.copy(configs = emptyList())) }
          } else null
          PreparedAllowlistLoad(
            loadedUiState = loadedUiState,
            cachedCatalogStatuses = cachedCatalogStatuses,
            toastError = toastError,
            downloadRevisionsAtStart = downloadRevisionsAtStart,
            downloadWork = downloadWork,
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Could not load imported models", e)
        allowlistLoadGenerationGate.publishIfCurrent(generation) {
          val message = if (e is ImportedModelRecoveryException) R.string.imported_model_recovery_error
            else R.string.models_failed_to_load
          _uiState.update { it.copy(loadingModelAllowlist = false,
            loadingModelAllowlistError = context.getString(message)) }
        }
        return@launch
      }

      val wasPublished = allowlistLoadGenerationGate.publishIfCurrent(generation) {
        publishAllowlistLoad(preparedLoad)
      }
      if (!wasPublished) {
        Log.d(TAG, "Allowlist load superseded (gen $generation) — discarding result")
      }
    }
  }

  private suspend fun prepareLoadedUiState(result: AllowlistLoadResult): ModelManagerUiState {
    processModels(result.models)
    val loadedState = createUiState(result.models).let { state ->
      state.copy(
        loadingModelAllowlist = false,
        loadingModelAllowlistError = listOf(result.errorMessage, state.loadingModelAllowlistError)
          .filter(String::isNotEmpty).joinToString("\n"),
      )
    }
    return if (result.isRawAllowlist) {
      loadedState
    } else {
      loadedState.copy(
        allReposDisabled = result.allReposDisabled,
        emptyReason = result.emptyReason,
        requiredVersion = result.requiredVersion,
        droppedByVersionFilter = result.droppedByVersionFilter,
        totalBeforeFilters = result.totalBeforeFilters,
      )
    }
  }

  private fun publishAllowlistLoad(preparedLoad: PreparedAllowlistLoad) {
    preparedLoad.toastError?.let(_toastErrorChannel::trySend)
    val downloadWork = preparedLoad.downloadWork
    downloadInspectionAvailable = downloadWork != null
    if (downloadInspectionAvailable) {
      _acknowledgedModelScopeFailures.value = preferencesRepository.getAcknowledgedModelScopeFailures()
    }

    val previous = _uiState.value
    val freshlyLoaded = preparedLoad.loadedUiState
    val cachedCatalogStatuses = preparedLoad.cachedCatalogStatuses
    val loaded = if (cachedCatalogStatuses != null) {
      // A failed catalog refresh can keep its last known rows while local imports refresh independently.
      val cachedCatalog = previous.models.filterNot { it.imported }
      val cachedNames = cachedCatalog.mapTo(mutableSetOf()) { it.name }
      previous.copy(
        models = cachedCatalog + freshlyLoaded.models,
        modelDownloadStatus = cachedCatalogStatuses.filterKeys(cachedNames::contains) + freshlyLoaded.modelDownloadStatus,
        modelInitializationStatus = previous.modelInitializationStatus.filterKeys(cachedNames::contains) + freshlyLoaded.modelInitializationStatus,
        loadingModelAllowlist = false,
        loadingModelAllowlistError = freshlyLoaded.loadingModelAllowlistError,
        importedModelsKnown = freshlyLoaded.importedModelsKnown,
      )
    } else freshlyLoaded
    val inspectedActiveNames = downloadWork?.let { work ->
      work.activeWorkers.keys + downloadObservers.filterValues { it.isActive }.keys
    }
    val canceledModels = downloadWork?.canceledModels.orEmpty()
    val diskStatuses = loaded.modelDownloadStatus.mapValues { (name, diskStatus) ->
      if (name in canceledModels && diskStatus.status == ModelDownloadStatusType.PARTIALLY_DOWNLOADED) {
        diskStatus.copy(status = ModelDownloadStatusType.FAILED,
          errorMessage = context.getString(R.string.model_download_partial_cleanup_needed))
      } else diskStatus
    }
    _uiState.value = loaded.copy(
      loadingModelAllowlistError = if (downloadInspectionAvailable) loaded.loadingModelAllowlistError
        else listOf(loaded.loadingModelAllowlistError, context.getString(R.string.model_download_inspection_failed))
          .filter(String::isNotEmpty).joinToString("\n"),
      modelDownloadStatus = preserveActiveDownloadStatuses(
        diskStatuses, previous.modelDownloadStatus,
        preparedLoad.downloadRevisionsAtStart, downloadStatusRevisionSnapshot(),
        inspectedActiveNames,
        downloadWork?.accessDenied.orEmpty(),
        loaded.models.mapNotNull { model -> model.pendingUpdateFile()?.let { model.name to it } }.toMap(),
      ),
    )
    val currentRevisions = downloadStatusRevisionSnapshot()
    for ((name, workerId) in downloadWork?.activeWorkers.orEmpty()) {
      if ((currentRevisions[name] ?: 0L) != (preparedLoad.downloadRevisionsAtStart[name] ?: 0L)) continue
      val model = _uiState.value.models.firstOrNull { it.name == name } ?: continue
      if (name in removingModelNames || name in cancelingDownloadNames || !downloadStartGate.tryAcquire(name)) continue
      val generation = invalidateDownloadObservation(name)
      setDownloadStatus(model, ModelDownloadStatus(status = ModelDownloadStatusType.IN_PROGRESS))
      observeDownload(model, workerId, generation)
    }
    notifyStorageChanged()
    if (downloadWork != null) processPendingDownloads()
  }

  fun clearLoadModelAllowlistError() {
    viewModelScope.launch(mainDispatcher) {
      _uiState.update {
        it.copy(loadingModelAllowlistError = "")
      }
    }
  }

  fun setAppInForeground(foreground: Boolean) {
    lifecycleProvider.isAppInForeground = foreground
  }

  // Kept here, because Android can recreate the activity during the import. A second import would add the list twice.
  private val _modelListUrlImport = MutableStateFlow<ModelListUrlImportState>(ModelListUrlImportState.Idle)
  internal val modelListUrlImport = _modelListUrlImport.asStateFlow()

  internal fun importModelListFromUrl(url: String) {
    if (_modelListUrlImport.getAndUpdate { ModelListUrlImportState.Loading } == ModelListUrlImportState.Loading) return
    viewModelScope.launch(ioDispatcher) {
      val error = importManager.importFromUrl(url)
      if (error == null) loadModelAllowlist()
      _modelListUrlImport.value = error?.let(ModelListUrlImportState::Failed) ?: ModelListUrlImportState.Complete
    }
  }

  internal fun dismissModelListUrlImport() {
    _modelListUrlImport.update { if (it is ModelListUrlImportState.Loading) it else ModelListUrlImportState.Idle }
  }

  fun importModelList(uri: Uri, onResult: (String?) -> Unit) {
    viewModelScope.launch(ioDispatcher) {
      val error = importManager.importFromUri(uri)
      if (error == null) loadModelAllowlist()
      withContext(mainDispatcher) { onResult(error) }
    }
  }

  private fun createEmptyUiState(): ModelManagerUiState {
    return ModelManagerUiState()
  }

  private suspend fun createUiState(models: List<Model>): ModelManagerUiState {
    val modelDownloadStatus: MutableMap<String, ModelDownloadStatus> = mutableMapOf()
    val modelInstances: MutableMap<String, ModelInitializationStatus> = mutableMapOf()
    for (model in models) {
      modelDownloadStatus[model.name] = getModelDownloadStatus(model = model)
      modelInstances[model.name] =
        ModelInitializationStatus(status = ModelInitializationStatusType.NOT_INITIALIZED)
    }

    val importedModels = mutableListOf<Model>()
    var importedModelsError = ""
    val importedRecords = try {
      protoDataStoreRepository.readExistingImportedModels()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // The catalog has its own storage and remains usable while the local registry recovers.
      Log.e(TAG, "Could not recover local model imports", e)
      importedModelsError = context.getString(R.string.imported_model_recovery_error)
      emptyList()
    }
    refreshFavoriteModels()
    for (importedModel in importedRecords) {
      Log.d(TAG, "stored imported model: $importedModel")
      val model = importedModelCoordinator.buildAndRestoreImportedModel(importedModel)
      importedModels.add(model)

      modelDownloadStatus[model.name] =
        ModelDownloadStatus(
          status = ModelDownloadStatusType.SUCCEEDED,
          receivedBytes = importedModel.fileSize,
          totalBytes = importedModel.fileSize,
        )
    }

    Log.d(TAG, "model download status: $modelDownloadStatus")
    return ModelManagerUiState(
      models = models + importedModels,
      modelDownloadStatus = modelDownloadStatus,
      modelInitializationStatus = modelInstances,
      loadingModelAllowlistError = importedModelsError,
      importedModelsKnown = importedModelsError.isEmpty(),
    )
  }

  private fun getModelDownloadStatus(model: Model) = modelStorageRepository.getModelDownloadStatus(model)

  private fun deleteFileFromExternalFilesDir(fileName: String) = modelStorageRepository.deleteFileFromExternalFilesDir(fileName)
}
