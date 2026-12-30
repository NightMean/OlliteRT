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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.ModelDownloadStatus
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.ui.common.ClickableLink
import com.ollitert.llm.server.ui.common.highlightSearchMatches
import com.ollitert.llm.server.common.humanReadableSize
import com.ollitert.llm.server.ui.common.KeepInList
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import com.ollitert.llm.server.ui.theme.customColors
import com.ollitert.llm.server.ui.theme.labelSmallNarrow

/**
 * Composable function to display the model name and its download status information.
 *
 * This function renders the model's name and its current download status, including:
 * - Model name.
 * - Failure message (if download failed).
 * - "Unzipping..." status for unzipping processes.
 * - Model size for successful downloads.
 */
@Composable
fun ModelNameAndStatus(
  model: Model,
  downloadStatus: ModelDownloadStatus?,
  modifier: Modifier = Modifier,
  searchQuery: String = "",
  showRecommendations: Boolean = true,
  actionInset: Dp = 100.dp,
  showStatus: Boolean = true,
  capabilities: Set<ModelCapability> = model.capabilities,
) {
  Column(modifier = modifier) {
    // Model name — end padding reserves space for the overlaid action icons
    // Reserve room for the action buttons actually shown on this card.
    Text(
      text = highlightSearchMatches(
        model.displayName.ifEmpty { model.name },
        searchQuery,
        OlliteRTPrimary,
      ),
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
      style = MaterialTheme.typography.titleLarge,
      modifier = Modifier.padding(end = actionInset),
    )

    // Data-driven badge (e.g. "Best overall", "New") — hidden when recommendations are off
    if (model.badge != null && showRecommendations && model.incompatibilityReason == null && !model.downloadRefused) {
      ModelBadgeChip(badge = model.badge)
    }

    if (showStatus) ModelUpdateLabel(model)

    // Capability chips (Text, Vision, Audio, Thinking)
    if (model.isLlm || model.isEmbedding) {
      CapabilityChips(
        capabilities = capabilities,
        modifier = Modifier.padding(top = 2.dp),
        searchQuery = searchQuery,
      )
    }

    if (showStatus) ModelStatusLine(model, downloadStatus)

    // Learn more url.
    if (!model.imported && model.learnMoreUrl.isNotEmpty()) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
          Icons.AutoMirrored.Outlined.OpenInNew,
          tint = MaterialTheme.customColors.modelInfoIconColor,
          contentDescription = null,
          modifier = Modifier.size(MODEL_INFO_ICON_SIZE).offset(y = 1.dp),
        )
        ClickableLink(
          model.learnMoreUrl,
          linkText = stringResource(R.string.learn_more),
          textAlign = TextAlign.Left,
        )
      }
    }
  }
}

@Composable
internal fun ModelUpdateLabel(model: Model) {
  var showUpdateDialog by remember { mutableStateOf(false) }

  // "Update available" info label — tappable to show update details when updateInfo is set.
  if (model.updatable) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier
        // The text for a refused link is long enough to reach the action icons of the card.
        .padding(top = if (model.downloadRefused) 8.dp else 0.dp, bottom = 2.dp)
        .then(
          if (model.updateInfo.isNotEmpty()) Modifier.clickable { showUpdateDialog = true }
          else Modifier
        ),
    ) {
      Icon(
        Icons.Filled.Info,
        tint = MaterialTheme.colorScheme.primary,
        contentDescription = null,
        modifier = Modifier.size(18.dp),
      )
      Text(
        // With a refused link there is no Update button, so the label says why.
        stringResource(if (model.downloadRefused) R.string.model_update_http_refused else R.string.update_available),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }

  if (showUpdateDialog) {
    KeepInList()
    AlertDialog(
      onDismissRequest = { showUpdateDialog = false },
      title = { Text(stringResource(R.string.about_this_update)) },
      text = { Text(model.updateInfo) },
      confirmButton = {
        TextButton(onClick = { showUpdateDialog = false }) {
          Text(stringResource(android.R.string.ok))
        }
      },
    )
  }
}

@Composable
internal fun ModelStatusLine(model: Model, downloadStatus: ModelDownloadStatus?) {
  ModelSizeAndProgress(model, downloadStatus, Modifier.padding(top = 4.dp))
  ModelContextNote(model)
}

@Composable
internal fun ModelContextNote(model: Model) {
  // The user cannot use an unsupported model, so its context size does not matter.
  if (model.incompatibilityReason == null) model.fixedContextTokens?.let { FixedContextNote(it) }
}

@Composable
internal fun ModelSizeAndProgress(model: Model, downloadStatus: ModelDownloadStatus?, modifier: Modifier = Modifier) {
  val inProgress = downloadStatus?.status == ModelDownloadStatusType.IN_PROGRESS
  val isPartiallyDownloaded = downloadStatus?.status == ModelDownloadStatusType.PARTIALLY_DOWNLOADED

  // Status icon + size + download progress details.
  Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
      // Status icon.
      StatusIcon(
        model = model,
        downloadStatus = downloadStatus,
        modifier = Modifier.padding(end = 4.dp),
      )

      // Failure message.
      if (downloadStatus != null && downloadStatus.status == ModelDownloadStatusType.FAILED) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            downloadStatus.errorMessage,
            color = MaterialTheme.colorScheme.error,
            style = labelSmallNarrow,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      // Status label
      else {
        var sizeLabel = model.totalBytes.humanReadableSize()
        if (model.localFileRelativeDirPathOverride.isNotEmpty()) {
          sizeLabel = "{ext_files_dir}/${model.localFileRelativeDirPathOverride}"
        }

        // Populate the status label.
        if (downloadStatus != null) {
          // For in-progress model, show {receivedSize} / {totalSize} - {rate} - {remainingTime}
          if (inProgress || isPartiallyDownloaded) {
            var totalSize = downloadStatus.totalBytes
            if (totalSize == 0L) {
              totalSize = model.totalBytes
            }
            sizeLabel =
              stringResource(
                R.string.model_download_progress,
                downloadStatus.receivedBytes.humanReadableSize(extraDecimalForGbAndAbove = true),
                totalSize.humanReadableSize(),
              )
            if (downloadStatus.bytesPerSecond > 0) {
              sizeLabel = "$sizeLabel · ${stringResource(R.string.model_download_speed_suffix, downloadStatus.bytesPerSecond.humanReadableSize())}"
            }
            if (isPartiallyDownloaded && !model.downloadRefused) {
              sizeLabel = "$sizeLabel${stringResource(R.string.model_status_resuming_suffix)}"
            }
          }
          // Status for unzipping.
          else if (downloadStatus.status == ModelDownloadStatusType.UNZIPPING) {
            sizeLabel = stringResource(R.string.model_status_unzipping)
          }
        }

        Column(
          horizontalAlignment = Alignment.Start
        ) {
          for ((index, line) in sizeLabel.split("\n").withIndex()) {
            Text(
              line,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              style =
                MaterialTheme.typography.bodyMedium.copy(
                  // This stops numbers from "jumping around" when being updated.
                  fontFeatureSettings = "tnum"
                ),
              overflow = TextOverflow.Visible,
              modifier = Modifier.offset(y = if (index == 0) 0.dp else (-1).dp),
            )
          }
        }
      }
    }
}
