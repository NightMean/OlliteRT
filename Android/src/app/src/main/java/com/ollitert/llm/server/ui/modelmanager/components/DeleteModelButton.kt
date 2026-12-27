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

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelDownloadStatus
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.ui.common.KeepInList
import com.ollitert.llm.server.ui.common.TooltipIconButton
import com.ollitert.llm.server.ui.modelmanager.ModelManagerViewModel
import com.ollitert.llm.server.ui.theme.OlliteRTDeleteRed

/** Composable function to display a button for deleting the downloaded model. */
@Composable
fun DeleteModelButton(
  model: Model,
  modelManagerViewModel: ModelManagerViewModel,
  downloadStatus: ModelDownloadStatus?,
  modifier: Modifier = Modifier,
  showDeleteButton: Boolean = true,
  isModelInUse: Boolean = false,
) {
  var showConfirmDeleteDialog by remember { mutableStateOf(false) }

  if (downloadStatus?.status == ModelDownloadStatusType.SUCCEEDED && showDeleteButton) {
    val tint = if (isModelInUse) OlliteRTDeleteRed.copy(alpha = 0.3f) else OlliteRTDeleteRed
    TooltipIconButton(
      icon = Icons.Outlined.Delete,
      tooltip = stringResource(R.string.model_tooltip_delete),
      onClick = { showConfirmDeleteDialog = true },
      modifier = modifier,
      tint = tint,
      backgroundColor = tint.copy(alpha = 0.12f),
      enabled = !isModelInUse,
    )
  }

  if (showConfirmDeleteDialog) {
    KeepInList()
    ConfirmDeleteModelDialog(
      model = model,
      onConfirm = {
        modelManagerViewModel.deleteModelAndRefreshStorage(model = model)
        showConfirmDeleteDialog = false
      },
      onDismiss = { showConfirmDeleteDialog = false },
    )
  }
}
