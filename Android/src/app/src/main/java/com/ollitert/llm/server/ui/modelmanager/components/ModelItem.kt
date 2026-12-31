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

package com.ollitert.llm.server.ui.modelmanager.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ollitert.llm.server.data.model.isChat
import com.ollitert.llm.server.ui.modelmanager.RunningModels
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.allowlist.isDiscoveredSource
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.ui.common.KeepInList
import com.ollitert.llm.server.ui.common.MarkdownText
import com.ollitert.llm.server.ui.common.TooltipIconButton
import com.ollitert.llm.server.ui.modelmanager.ModelManagerViewModel
import com.ollitert.llm.server.ui.theme.OlliteRTDeleteRed
import com.ollitert.llm.server.ui.theme.customColors

/**
 * Composable function to display a model item in the model manager list.
 *
 * This function renders a card representing a model, displaying its name, download
 * status, and providing action buttons including download/try and settings (for active models).
 */
@Composable
fun ModelItem(
  model: Model,
  modelManagerViewModel: ModelManagerViewModel,
  onModelClicked: (Model) -> Unit,
  onBenchmarkClicked: (Model) -> Unit,
  onOpenSettings: (Model) -> Unit,
  modifier: Modifier = Modifier,
  showDeleteButton: Boolean = true,
  showBenchmarkButton: Boolean = false,
  running: RunningModels = RunningModels(),
  runActions: ModelRunActions? = null,
  onNavigateToProviderTokens: () -> Unit = {},
  searchQuery: String = "",
  showRecommendations: Boolean = true,
) {
  val modelManagerUiState by modelManagerViewModel.uiState.collectAsStateWithLifecycle()
  val downloadStatus by remember {
    derivedStateOf { modelManagerUiState.modelDownloadStatus[model.name] }
  }

  val isInUse = running.isInUse(model)
  // A model that is already on the device does not need its download link. This includes an older
  // version during its update, and a model in use, which must keep its Stop button.
  val isDownloadRefused = model.downloadRefused && downloadStatus?.status != ModelDownloadStatusType.SUCCEEDED &&
    !model.updatable && !isInUse
  val isUnavailable = model.incompatibilityReason != null || isDownloadRefused

  val isDiscovered = isDiscoveredSource(model.sourceRepositoryId)
  val showRemove = !isUnavailable && isDiscovered &&
    downloadStatus?.status == ModelDownloadStatusType.NOT_DOWNLOADED && !isInUse
  val showDelete = !isUnavailable && model.localFileRelativeDirPathOverride.isEmpty() &&
    downloadStatus?.status == ModelDownloadStatusType.SUCCEEDED && showDeleteButton
  val showSettings = !isUnavailable && (isInUse ||
    downloadStatus?.status == ModelDownloadStatusType.SUCCEEDED || model.imported)
  val actionCount = 1 + listOf(showRemove, showDelete, showSettings).count { it }
  val actionInset = (actionCount * 40 + (actionCount - 1) * 8 + 12).dp

  var showRemoveDiscovered by remember { mutableStateOf(false) }

  var boxModifier =
    modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(size = 12.dp))
      .background(color = MaterialTheme.customColors.modelCardBgColor)

  // Imported models are clickable to select them. A tap on a model that cannot chat could mean "switch" or "add".
  if (model.imported && !showBenchmarkButton && !isUnavailable && model.isChat) {
    boxModifier = boxModifier.clickable { onModelClicked(model) }
  }

  // Not on the whole card, because the reason for a refused download must stay easy to read.
  val dimmed = Modifier.graphicsLayer { alpha = if (isUnavailable) 0.45f else 1f }
  Box(modifier = boxModifier) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      // Model name and status
      ModelNameAndStatus(
        model = model,
        downloadStatus = downloadStatus,
        searchQuery = searchQuery,
        showRecommendations = showRecommendations,
        actionInset = actionInset,
        modifier = dimmed.fillMaxWidth(),
      )

      val description = modelCardDescription(model)
      if (description.isNotEmpty()) {
        MarkdownText(
          description,
          smallFontSize = true,
          textColor = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = dimmed.padding(top = 4.dp),
          searchQuery = searchQuery,
        )
      }

      SupportedLanguages(model.languages, dimmed.padding(top = 4.dp))

      // Download / action panel (hidden for models that cannot be used)
      if (model.incompatibilityReason != null) {
        Text(
          model.incompatibilityReason,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = dimmed.padding(top = 4.dp),
        )
      } else if (isDownloadRefused) {
        RefusedDownloadReason(Modifier.padding(top = 4.dp))
      }
      // The user must still be able to stop and remove a download from before the link was refused.
      if (model.incompatibilityReason == null && (!isDownloadRefused || downloadStatus.hasUnfinishedFile(model))) DownloadModelPanel(
        model = model,
        downloadStatus = downloadStatus,
        modifier = Modifier.padding(top = 4.dp),
        modelManagerViewModel = modelManagerViewModel,
        onTryItClicked = { onModelClicked(model) },
        onBenchmarkClicked = { onBenchmarkClicked(model) },
        onNavigateToProviderTokens = onNavigateToProviderTokens,
        showBenchmarkButton = showBenchmarkButton,
        running = running,
        runActions = runActions,
      )

      ModelRunStatusText(
        model = model,
        running = running,
        isDownloaded = !isUnavailable && downloadStatus?.status == ModelDownloadStatusType.SUCCEEDED,
        shownName = modelManagerUiState.models::shownName,
      )
    }

    // Action icons overlaid at top-right of card (hidden for models that cannot be used)
    Row(
      modifier = Modifier
        .align(Alignment.TopEnd)
        .then(dimmed)
        .padding(12.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      if (showRemove) {
        TooltipIconButton(
          icon = Icons.Outlined.Delete,
          tooltip = stringResource(R.string.hf_remove_model),
          onClick = { showRemoveDiscovered = true },
          tint = OlliteRTDeleteRed,
          backgroundColor = OlliteRTDeleteRed.copy(alpha = 0.12f),
        )
      }
      if (!isUnavailable && model.localFileRelativeDirPathOverride.isEmpty()) {
        DeleteModelButton(
          model = model,
          modelManagerViewModel = modelManagerViewModel,
          downloadStatus = downloadStatus,
          showDeleteButton = showDeleteButton,
          isModelInUse = isInUse,
        )
      }
      FavoriteButton(listOf(model), modelManagerViewModel)
      // Settings cog - available for any downloaded model (not just running)
      if (showSettings) {
        TooltipIconButton(
          icon = Icons.Outlined.Settings,
          tooltip = stringResource(R.string.model_tooltip_inference_settings),
          onClick = { onOpenSettings(model) },
        )
      }
    }
  }

  if (showRemoveDiscovered) {
    KeepInList()
    DiscoveredModelRemovalDialog(model, modelManagerViewModel, onDismiss = { showRemoveDiscovered = false })
  }
}

/** Star of a card. It stars the first of [models], and removes the stars of all of them. */
@Composable
internal fun FavoriteButton(models: List<Model>, modelManagerViewModel: ModelManagerViewModel) {
  val favorites by modelManagerViewModel.favoriteModels.collectAsStateWithLifecycle()
  val renaming by modelManagerViewModel.renamingFavoriteIds.collectAsStateWithLifecycle()
  val starred = models.filter { it.name in favorites }
  val isFavorite = starred.isNotEmpty()
  val canToggle = models.none { it.name in renaming }
  TooltipIconButton(
    icon = if (isFavorite) Icons.Filled.Star else Icons.Outlined.StarOutline,
    tooltip = stringResource(if (isFavorite) R.string.model_remove_favorite else R.string.model_add_favorite),
    onClick = { starred.ifEmpty { models.take(1) }.forEach(modelManagerViewModel::toggleFavorite) },
    enabled = canToggle,
    tint = (if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
      .copy(alpha = if (canToggle) 1f else 0.38f),
  )
}
