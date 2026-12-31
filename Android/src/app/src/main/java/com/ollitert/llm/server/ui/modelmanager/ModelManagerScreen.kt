/*
 * Copyright 2026 Google LLC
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

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ollitert.llm.server.ui.modelmanager.components.shownName
import com.ollitert.llm.server.ui.modelmanager.components.ModelRunActions
import com.ollitert.llm.server.data.model.canBenchmark
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.data.allowlist.OFFICIAL_REPO_ID
import com.ollitert.llm.server.data.allowlist.UNKNOWN_REPO_LABEL
import com.ollitert.llm.server.common.isPixelDevice
import com.ollitert.llm.server.data.model.llmSupportsNpu
import com.ollitert.llm.server.ui.common.OlliteSearchBar
import com.ollitert.llm.server.ui.common.SCREEN_CONTENT_MAX_WIDTH
import com.ollitert.llm.server.ui.common.ShimmerModelCard
import com.ollitert.llm.server.ui.common.matchesSearchQuery
import com.ollitert.llm.server.data.model.ModelDownloadStatus
import com.ollitert.llm.server.data.allowlist.ModelScopeSite
import com.ollitert.llm.server.ui.modelmanager.components.ModelScopeAccessDialog
import com.ollitert.llm.server.ui.modelmanager.components.ModelSettings
import com.ollitert.llm.server.ui.modelmanager.components.ModelItem
import com.ollitert.llm.server.ui.modelmanager.components.ModelVariantCard
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import kotlinx.coroutines.delay
import java.util.Locale


@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelManagerScreen(
  viewModel: ModelManagerViewModel,
  navigateUp: () -> Unit,
  onModelSelected: (Model) -> Unit,
  onBenchmarkClicked: (Model) -> Unit,
  modifier: Modifier = Modifier,
  onNavigateToProviderTokens: () -> Unit = {},
  onNavigateToRepositories: () -> Unit = {},
  onExploreHuggingFace: () -> Unit = {},
  onExploreModelScope: () -> Unit = {},
  running: RunningModels,
  runActions: ModelRunActions,
  onSwitchModel: (Model) -> Unit,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val showRecommendations by viewModel.showModelRecommendations.collectAsStateWithLifecycle()
  val favoriteModels by viewModel.favoriteModels.collectAsStateWithLifecycle()
  val dialogState = rememberModelManagerDialogState()
  val context = LocalContext.current
  val snackbarHostState = remember { SnackbarHostState() }

  // Show a toast when a manual retry fails to reach the model server
  LaunchedEffect(viewModel) {
    viewModel.toastErrorEvents.collect { message ->
      Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
  }

  // Pull-to-refresh: separate from initial load so the indicator only appears on swipe,
  // with a minimum visible duration so the spinner doesn't flash and vanish.
  var isManualRefreshing by remember { mutableStateOf(false) }
  LaunchedEffect(uiState.loadingModelAllowlist, isManualRefreshing) {
    if (isManualRefreshing && !uiState.loadingModelAllowlist) {
      delay(500)
      isManualRefreshing = false
    }
  }

  // Permission state — re-evaluated on every resume so the banner disappears
  // after the user grants permissions in system settings and returns to the app.
  val permissionState = rememberModelManagerPermissionState(context)

  // Search, filter, and sort state — rememberSaveable so the user's filters
  // survive rotation and process death (they represent explicit intent).
  var searchQuery by rememberSaveable { mutableStateOf("") }
  var activeFilter by rememberSaveable { mutableStateOf(ModelFilter.ALL) }
  var activeCapabilities by rememberSaveable(stateSaver = capabilitySetSaver) {
    mutableStateOf(emptySet<CapabilityFilter>())
  }
  var showMoreFilters by rememberSaveable { mutableStateOf(false) }
  var activeSort by rememberSaveable { mutableStateOf(ModelSort.DEFAULT) }
  var sortAscending by rememberSaveable { mutableStateOf(true) }
  var showSortDropdown by rememberSaveable { mutableStateOf(false) }
  val focusManager = LocalFocusManager.current

  // Derive model lists reactively from uiState — any change to the flat model list or download
  // status automatically propagates.
  val sortedAllModels by remember {
    derivedStateOf {
      val downloadStatus = uiState.modelDownloadStatus
      groupModelVariants(
        models = uiState.models,
        isDownloaded = { downloadStatus[it.name]?.status == ModelDownloadStatusType.SUCCEEDED },
      ).sortedWith(
        compareBy<ModelGroup> { group ->
          val isDownloaded = group.variants.any { downloadStatus[it.name]?.status == ModelDownloadStatusType.SUCCEEDED }
          when {
            isDownloaded -> 0
            group.primary.pinned && showRecommendations && group.primary.incompatibilityReason == null &&
              !group.primary.downloadRefused -> 1
            else -> 2
          }
        }.thenBy { it.primary.displayName.ifEmpty { it.primary.name } }
      )
    }
  }
  val builtInModels by remember { derivedStateOf { sortedAllModels.filter { !it.primary.imported } } }
  val importedModels by remember { derivedStateOf { sortedAllModels.filter { it.primary.imported } } }
  val availableCapabilityFilters by remember {
    derivedStateOf {
      val allCaps = sortedAllModels.flatMap { it.variants }.flatMapTo(mutableSetOf()) { it.capabilities }
      CapabilityFilter.entries.filter { it.capability in allCaps }
    }
  }

  // Reset to ALL if the Imported filter is active but all imported models have been deleted.
  // During the load the list is also empty, for example after Android ended the process.
  LaunchedEffect(importedModels.size, uiState.loadingModelAllowlist) {
    if (activeFilter == ModelFilter.IMPORTED && importedModels.isEmpty() && !uiState.loadingModelAllowlist) {
      activeFilter = ModelFilter.ALL
    }
  }

  // A capability without models has no chip, so the user could not turn its filter off.
  LaunchedEffect(availableCapabilityFilters, uiState.loadingModelAllowlist) {
    if (!uiState.loadingModelAllowlist) activeCapabilities = activeCapabilities.intersect(availableCapabilityFilters.toSet())
  }

  LaunchedEffect(favoriteModels) {
    if (activeFilter == ModelFilter.FAVORITES && favoriteModels.isEmpty()) activeFilter = ModelFilter.ALL
  }

  // Filtered and sorted models
  val favoriteSectionTitle = stringResource(R.string.filter_favorites)
  val importedSectionTitle = stringResource(R.string.model_list_imported_models_title)
  val matchingBuiltInModels by remember(searchQuery, activeFilter, activeCapabilities, activeSort, sortAscending, builtInModels, favoriteModels, favoriteSectionTitle) {
    derivedStateOf {
      filterAndSortModels(
        models = builtInModels,
        searchQuery = searchQuery,
        sectionName = { it.sourceRepository.ifEmpty { UNKNOWN_REPO_LABEL } + if (it.name in favoriteModels) " $favoriteSectionTitle" else "" },
        matchesFilter = { group ->
          // Built-in models are hidden when Imported filter is active
          when (activeFilter) {
            ModelFilter.ALL -> true
            ModelFilter.DOWNLOADED -> group.variants.any { uiState.modelDownloadStatus[it.name]?.status == ModelDownloadStatusType.SUCCEEDED }
            ModelFilter.AVAILABLE -> group.variants.any { uiState.modelDownloadStatus[it.name]?.status != ModelDownloadStatusType.SUCCEEDED }
            ModelFilter.IMPORTED -> false
            ModelFilter.FAVORITES -> group.isFavorite(favoriteModels)
          }
        },
        activeCapabilities = activeCapabilities,
        activeSort = activeSort,
        sortAscending = sortAscending,
      )
    }
  }

  val matchingImportedModels by remember(searchQuery, activeFilter, activeCapabilities, activeSort, sortAscending, importedModels, importedSectionTitle, favoriteModels, favoriteSectionTitle) {
    derivedStateOf {
      filterAndSortModels(
        models = importedModels,
        searchQuery = searchQuery,
        sectionName = { importedSectionTitle + if (it.name in favoriteModels) " $favoriteSectionTitle" else "" },
        matchesFilter = { group ->
          activeFilter != ModelFilter.AVAILABLE &&
            (activeFilter != ModelFilter.FAVORITES || group.isFavorite(favoriteModels))
        },
        activeCapabilities = activeCapabilities,
        activeSort = activeSort,
        sortAscending = sortAscending,
      )
    }
  }

  val matchingNames = (matchingImportedModels + matchingBuiltInModels).mapTo(mutableSetOf()) { it.primary.name }
  val filteredFavoriteModels = filterAndSortModels(
    models = sortedAllModels,
    searchQuery = "",
    sectionName = { "" },
    matchesFilter = { it.isFavorite(favoriteModels) && it.primary.name in matchingNames },
    activeCapabilities = emptySet(),
    activeSort = activeSort,
    sortAscending = sortAscending,
  )
  val filteredImportedModels = matchingImportedModels.filterNot { it.isFavorite(favoriteModels) }
  val filteredBuiltInModels = matchingBuiltInModels.filterNot { it.isFavorite(favoriteModels) }

  val pleaseWaitModelLoadingText = stringResource(R.string.label_please_wait_model_loading)
  val handleClickModel: (Model) -> Unit = { model ->
    if (running.isLoading) {
      // Block model selection while a model is loading to prevent OOM from concurrent warmups
      Toast.makeText(
        context,
        pleaseWaitModelLoadingText,
        Toast.LENGTH_SHORT,
      ).show()
    } else {
      val replacesModel = running.mainName != null && !running.isMain(model)
      if (running.status == ServerStatus.RUNNING && replacesModel) {
        // Ask user to confirm switching models
        dialogState.pendingSwitchModel = model
        dialogState.showSwitchModelDialog = true
      } else {
        onModelSelected(model)
      }
    }
  }

  val cardActions = runActions.copy(
    add = { model ->
      if (running.isLoading) Toast.makeText(context, pleaseWaitModelLoadingText, Toast.LENGTH_SHORT).show()
      else runActions.add(model)
    },
  )

  // Not inside the card, because a card that leaves the visible part of the list closes its dialogs.
  // A larger font or a smaller window moves cards.
  var settingsModelKey by rememberSaveable { mutableStateOf<String?>(null) }
  val settingsModel = uiState.models.find { it.listKey() == settingsModelKey }
  LaunchedEffect(settingsModel == null, uiState.loadingModelAllowlist) {
    if (settingsModel == null && !uiState.loadingModelAllowlist) settingsModelKey = null
  }
  if (settingsModel != null) {
    // The key keeps restored values with their model.
    key(settingsModelKey) {
      ModelSettings(
        model = settingsModel,
        modelManagerViewModel = viewModel,
        running = running,
        onAdd = cardActions.add,
        onSwitch = onSwitchModel,
        onDismiss = { settingsModelKey = null },
      )
    }
  }

  val modelKey: (ModelGroup) -> String = { (variants) -> variants.first().listKey() }
  val modelCard: @Composable LazyItemScope.(ModelGroup) -> Unit = { group ->
    val model = group.primary
    if (group.variants.size > 1) ModelVariantCard(
      group = group,
      modelManagerViewModel = viewModel,
      onModelClicked = handleClickModel,
      onBenchmarkClicked = onBenchmarkClicked,
      onOpenSettings = { settingsModelKey = it.listKey() },
      running = running,
      runActions = cardActions,
      onNavigateToProviderTokens = onNavigateToProviderTokens,
      searchQuery = searchQuery,
      showRecommendations = showRecommendations,
    ) else ModelItem(
      model = model,
      modelManagerViewModel = viewModel,
      onModelClicked = handleClickModel,
      onBenchmarkClicked = onBenchmarkClicked,
      onOpenSettings = { settingsModelKey = it.listKey() },
      showBenchmarkButton = model.canBenchmark,
      running = running,
      runActions = cardActions,
      onNavigateToProviderTokens = onNavigateToProviderTokens,
      searchQuery = searchQuery,
      showRecommendations = showRecommendations,
    )
  }

  PullToRefreshBox(
    isRefreshing = isManualRefreshing,
    onRefresh = {
      isManualRefreshing = true
      viewModel.loadModelAllowlist(isManualRetry = true)
    },
    modifier = modifier
      .fillMaxSize()
      .pointerInput(Unit) {
        detectTapGestures { focusManager.clearFocus() }
      },
  ) {
    LazyColumn(
      modifier = Modifier
        .background(MaterialTheme.colorScheme.surface)
        .widthIn(max = SCREEN_CONTENT_MAX_WIDTH)
        .fillMaxWidth()
        .align(Alignment.TopCenter)
        .padding(horizontal = 16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      // Lets the user scroll the last card above the import button (56 dp high, 16 dp from the bottom).
      contentPadding = PaddingValues(top = 8.dp, bottom = 88.dp),
    ) {
      // Search bar
      item(key = "search_bar") {
        OlliteSearchBar(
          query = searchQuery,
          onQueryChange = { searchQuery = it },
          placeholderRes = R.string.search_models,
          clearContentDescriptionRes = R.string.models_clear_search,
        )
      }

      // Filter chips + sort button
      item(key = "filter_chips") {
        ModelFilterSection(
          activeFilter = activeFilter,
          onFilterSelected = { activeFilter = it },
          hasImportedModels = importedModels.isNotEmpty(),
          hasFavorites = favoriteModels.isNotEmpty(),
          showMoreFilters = showMoreFilters,
          onToggleMoreFilters = { showMoreFilters = !showMoreFilters },
          activeCapabilities = activeCapabilities,
          onToggleCapability = { cap ->
            activeCapabilities = if (cap in activeCapabilities) activeCapabilities - cap else activeCapabilities + cap
          },
          availableCapabilityFilters = availableCapabilityFilters,
          activeSort = activeSort,
          sortAscending = sortAscending,
          showSortDropdown = showSortDropdown,
          onToggleSortDropdown = { showSortDropdown = !showSortDropdown },
          onDismissSortDropdown = { showSortDropdown = false },
          onSortSelected = { sort ->
            if (sort == ModelSort.DEFAULT) {
              activeSort = sort
            } else if (activeSort == sort) {
              sortAscending = !sortAscending
            } else {
              activeSort = sort
              sortAscending = true
            }
            showSortDropdown = false
          },
        )
      }

      // All repos disabled — no downloaded models: centered empty state
      if (uiState.allReposDisabled && uiState.models.isEmpty()) {
        item(key = "all_repos_disabled") {
          Box(
            modifier = Modifier
              .fillParentMaxHeight(0.7f)
              .fillMaxWidth(),
            contentAlignment = Alignment.Center,
          ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
              Text(
                text = stringResource(R.string.no_repos_enabled),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
              )
              Spacer(modifier = Modifier.height(16.dp))
              Button(onClick = onNavigateToRepositories) {
                Text(stringResource(R.string.button_go_to_model_sources))
              }
            }
          }
        }
      }

      // Shimmer loading placeholders
      if (uiState.loadingModelAllowlist && builtInModels.isEmpty()) {
        items(3, key = { "shimmer_$it" }) {
          ShimmerModelCard()
        }
      }

      // Permission warning banner — shown when notification or battery optimization
      // permissions are missing, which can cause the OS to kill the server in the background.
      if (permissionState.hasMissingPermissions && !uiState.loadingModelAllowlist) {
        item(key = "permission_warning_banner") {
          PermissionWarningBanner(permissionState = permissionState, context = context)
        }
      }

      // Info banner when some/all repos are offline — the app works fully offline,
      // this just lets the user know the list may not include newer models.
      if (uiState.loadingModelAllowlistError.isNotEmpty() && uiState.models.isNotEmpty() && !uiState.loadingModelAllowlist) {
        item(key = "offline_info_banner") {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 16.dp)
              .padding(bottom = 12.dp)
              .clip(RoundedCornerShape(12.dp))
              .background(MaterialTheme.colorScheme.surfaceContainerHigh)
              .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.CloudOff,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text = uiState.loadingModelAllowlistError,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.weight(1f),
            )
            Text(
              text = stringResource(R.string.retry),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.primary,
              modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable { viewModel.loadModelAllowlist(isManualRetry = true) }
                .padding(horizontal = 8.dp, vertical = 4.dp),
            )
          }
        }
      }

      if (filteredFavoriteModels.isNotEmpty()) {
        item(key = "favorite_models_label") {
          ModelSectionHeader(
            title = favoriteSectionTitle,
            count = filteredFavoriteModels.size,
            modifier = Modifier.padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 8.dp),
          )
        }
      }
      items(filteredFavoriteModels, key = modelKey, itemContent = modelCard)

      // Imported models section — shown first so user's own models are immediately visible
      if (filteredImportedModels.isNotEmpty()) {
        item(key = "imported_models_label") {
          ModelSectionHeader(
            title = importedSectionTitle,
            count = filteredImportedModels.size,
            modifier = Modifier
              .padding(horizontal = 16.dp)
              .padding(top = 8.dp, bottom = 8.dp),
          )
        }
      }
      items(filteredImportedModels, key = modelKey, itemContent = modelCard)

      // Built-in models grouped by source repository (built-in repo always first)
      val groupedByRepoId = filteredBuiltInModels.groupBy { it.primary.sourceRepositoryId.ifEmpty { "unknown" } }
      val sortedRepoIds = groupedByRepoId.keys.sortedWith(
        compareByDescending<String> { it == OFFICIAL_REPO_ID }.thenBy { it }
      )
      for ((index, repoId) in sortedRepoIds.withIndex()) {
        val repoModels = groupedByRepoId[repoId] ?: continue
        if (repoId != "unknown" || sortedRepoIds.size > 1 || filteredImportedModels.isNotEmpty() || filteredFavoriteModels.isNotEmpty()) {
          val repoDisplayName = repoModels.first().primary.sourceRepository.ifEmpty { UNKNOWN_REPO_LABEL }
          val isFirst = index == 0 && filteredImportedModels.isEmpty() && filteredFavoriteModels.isEmpty()
          item(key = "repo_header_$repoId") {
            ModelSectionHeader(
              title = repoDisplayName,
              count = repoModels.size,
              modifier = Modifier
                .padding(horizontal = 16.dp)
                .padding(top = if (isFirst) 8.dp else 24.dp, bottom = 8.dp),
            )
          }
        }
        items(repoModels, key = modelKey, itemContent = modelCard)
      }

      // All repos disabled banner — shown below downloaded models
      if (uiState.allReposDisabled && uiState.models.isNotEmpty()) {
        item(key = "all_repos_disabled_banner") {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 16.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            Text(
              text = stringResource(R.string.no_repos_enabled),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Button(onClick = onNavigateToRepositories) {
              Text(stringResource(R.string.button_go_to_model_sources))
            }
          }
        }
      }

      // Footer: some models hidden by version compatibility
      val hasVisibleModels = filteredBuiltInModels.isNotEmpty() || filteredImportedModels.isNotEmpty() || filteredFavoriteModels.isNotEmpty()
      if (hasVisibleModels && uiState.droppedByVersionFilter > 0 && !uiState.loadingModelAllowlist) {
        item(key = "version_filter_footer") {
          val count = uiState.droppedByVersionFilter
          val resources = LocalResources.current
          val modelsText = resources.getQuantityString(R.plurals.models_count, count, count)
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .padding(vertical = 16.dp, horizontal = 16.dp),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = stringResource(R.string.models_hidden_by_version, modelsText),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
              textAlign = TextAlign.Center,
            )
          }
        }
      }

      // Empty state — distinguish between filter mismatch and allowlist load failure
      if (filteredBuiltInModels.isEmpty() && filteredImportedModels.isEmpty() && filteredFavoriteModels.isEmpty() &&
        !uiState.loadingModelAllowlist && (!uiState.allReposDisabled || uiState.loadingModelAllowlistError.isNotEmpty())
      ) {
        item(key = "empty_state") {
          if (uiState.loadingModelAllowlistError.isNotEmpty()) {
            // Allowlist failed to load — show error with retry
            ModelListError(
              title = stringResource(R.string.models_failed_to_load),
              message = uiState.loadingModelAllowlistError,
              onRetry = {
                viewModel.clearLoadModelAllowlistError()
                viewModel.loadModelAllowlist()
              },
            )
          } else {
            val requiredVersion = uiState.requiredVersion
            val emptyText = when {
              searchQuery.isNotBlank() -> stringResource(R.string.no_models_match_search)
              activeFilter == ModelFilter.DOWNLOADED && activeCapabilities.isEmpty() ->
                stringResource(R.string.no_downloaded_models)
              activeFilter != ModelFilter.ALL || activeCapabilities.isNotEmpty() ->
                stringResource(R.string.no_models_match_filters)
              uiState.emptyReason == ModelEmptyReason.VERSION_TOO_OLD ->
                stringResource(R.string.no_models_version_too_old, requiredVersion ?: "?")
              uiState.totalBeforeFilters == 0 ->
                stringResource(R.string.no_models_empty_source)
              else -> stringResource(R.string.no_models_not_compatible)
            }
            ModelListEmpty(emptyText)
          }
        }
      }
    }

    // Import FAB
    val cdImportModelFab = stringResource(R.string.cd_import_model_button)
    Box(
      modifier = Modifier
        .align(Alignment.BottomEnd)
        .padding(end = 16.dp, bottom = 16.dp),
    ) {
      TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(stringResource(R.string.label_import_model)) } },
        state = rememberTooltipState(),
      ) {
        FloatingActionButton(
          onClick = { dialogState.showImportModelSheet = true },
          containerColor = OlliteRTPrimary,
          contentColor = MaterialTheme.colorScheme.onPrimary,
          modifier = Modifier
            .semantics { contentDescription = cdImportModelFab },
        ) {
          Icon(Icons.Filled.Add, contentDescription = null)
        }
      }
    }

    // Snackbar
    SnackbarHost(
      hostState = snackbarHostState,
      modifier = Modifier
        .align(alignment = Alignment.BottomCenter)
        .padding(bottom = 32.dp),
    )
  }

  // Name lookups for dialog validation — derived once per model-list change
  // instead of rebuilding sets on every recomposition.
  val importedModelNames = remember(importedModels) { importedModels.map { it.primary.storageFileName }.toSet() }
  val allowlistModelNames =
    remember(uiState.models) { uiState.models.filter { !it.imported }.map { it.name }.toSet() }

  ModelManagerDialogs(
    state = dialogState,
    viewModel = viewModel,
    importedModelNames = importedModelNames,
    allowlistModelNames = allowlistModelNames,
    modelNamesKnown = uiState.modelNamesKnown,
    importedModelsUnreadable = uiState.importedModelsUnreadable,
    snackbarHostState = snackbarHostState,
    running = running,
    shownName = uiState.models::shownName,
    onSwitchModel = onSwitchModel,
    onReplaceSecondaryModel = cardActions.add,
    onExploreHuggingFace = onExploreHuggingFace,
    onExploreModelScope = onExploreModelScope,
  )
  val acknowledgedAccessFailures by viewModel.acknowledgedModelScopeFailures.collectAsStateWithLifecycle()
  val pendingAccess = nextModelScopeAccessFailure(uiState.modelDownloadStatus.values, acknowledgedAccessFailures)
  pendingAccess?.let { failure ->
    val site = ModelScopeSite.entries.first { it.name == failure.modelScopeAccessDeniedSite }
    ModelScopeAccessDialog(
      site = site,
      tokenMissing = !viewModel.hasModelScopeToken(site == ModelScopeSite.INTERNATIONAL),
      onNavigateToProviderTokens = onNavigateToProviderTokens,
      onDismiss = {
        viewModel.acknowledgeModelScopeFailure(failure.failureId)
      },
    )
  }

}

/** An imported model and models of other lists can have the same name. */
private fun Model.listKey(): String = "model:$sourceRepositoryId:$name:$downloadFileName"

internal fun nextModelScopeAccessFailure(
  statuses: Collection<ModelDownloadStatus>,
  acknowledgedIds: Collection<String>,
): ModelDownloadStatus? = statuses.firstOrNull {
  (it.status == ModelDownloadStatusType.FAILED || it.status == ModelDownloadStatusType.SUCCEEDED) &&
    it.failureId.isNotEmpty() && it.failureId !in acknowledgedIds &&
    ModelScopeSite.entries.any { site -> site.name == it.modelScopeAccessDeniedSite }
}

@Composable
internal fun ModelSectionHeader(title: String, count: Int, modifier: Modifier = Modifier, complete: Boolean = true) {
  val description = if (complete) stringResource(R.string.model_section_with_count, title, count) else "$title, ${stringResource(R.string.repository_count_incomplete, count)}"
  Row(
    modifier = modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = description },
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(title, Modifier.weight(1f).padding(end = 12.dp), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.labelLarge)
    Text(if (complete) count.toString() else stringResource(R.string.repository_count_incomplete, count), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.labelLarge)
  }
}

/** Builds a combined searchable string from section, model name, description, and capabilities. */
internal fun buildModelSearchableText(model: Model, sectionName: String): String = buildString {
  append(sectionName)
  append(' ')
  append(model.displayName)
  append(' ')
  append(model.name)
  if (model.info.isNotEmpty()) {
    append(' ')
    append(model.info)
  }
  if (model.isLlm) append(" text")
  for (cap in model.capabilities) {
    append(" ")
    append(
      when (cap) {
        ModelCapability.SPEECH_TO_TEXT -> "speech-to-text stt asr speech recognition"
        ModelCapability.TEXT_TO_SPEECH -> "text-to-speech tts"
        else -> cap.name.lowercase()
      },
    )
  }
  for (tag in model.languages) {
    val language = Locale.forLanguageTag(tag)
    append(" ${language.displayLanguage} ${language.getDisplayLanguage(Locale.ENGLISH)}")
  }
  // The name that the card shows on these phones.
  if (model.llmSupportsNpu && isPixelDevice()) append(" tpu")
}

/** Returns true if the model has all of the selected capability filters. */
private fun modelMatchesCapabilityFilters(model: Model, caps: Set<CapabilityFilter>): Boolean {
  if (caps.isEmpty()) return true
  return caps.all { it.capability in model.capabilities }
}

/** Persists capability-filter selections across rotation and process death. */
private val capabilitySetSaver =
  listSaver<Set<CapabilityFilter>, String>(
    save = { set -> set.map { filter -> filter.name } },
    restore = { saved ->
      saved.mapNotNull { name -> CapabilityFilter.entries.firstOrNull { it.name == name } }.toSet()
    },
  )

/**
 * Shared search + capability-filter + sort pipeline for built-in and imported model lists. A card
 * matches when one of its variants does.
 */
internal fun filterAndSortModels(
  models: List<ModelGroup>,
  searchQuery: String,
  sectionName: (Model) -> String,
  matchesFilter: (ModelGroup) -> Boolean,
  activeCapabilities: Set<CapabilityFilter>,
  activeSort: ModelSort,
  sortAscending: Boolean,
): List<ModelGroup> =
  models
    .filter { group ->
      matchesFilter(group) && group.variants.any {
        matchesSearchQuery(buildModelSearchableText(it, sectionName(group.primary)), searchQuery) &&
          modelMatchesCapabilityFilters(it, activeCapabilities)
      }
    }
    .let { filtered ->
      when (activeSort) {
        ModelSort.DEFAULT -> filtered // preserve original order
        ModelSort.ALPHABETICAL ->
          if (sortAscending) filtered.sortedBy { it.primary.displayName.ifEmpty { it.primary.name }.lowercase() }
          else filtered.sortedByDescending { it.primary.displayName.ifEmpty { it.primary.name }.lowercase() }
        ModelSort.SIZE ->
          if (sortAscending) filtered.sortedBy { it.primary.totalBytes }
          else filtered.sortedByDescending { it.primary.totalBytes }
      }
    }
