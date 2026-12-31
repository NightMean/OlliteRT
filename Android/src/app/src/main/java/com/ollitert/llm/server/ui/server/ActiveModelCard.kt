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

package com.ollitert.llm.server.ui.server

import com.ollitert.llm.server.service.thermal.ThermalSnapshot
import com.ollitert.llm.server.service.thermal.ThermalPause

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FindInPage
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.ErrorSuggestions
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.activeName
import com.ollitert.llm.server.common.humanReadableSize
import com.ollitert.llm.server.ui.common.TooltipIconButton
import com.ollitert.llm.server.ui.common.formatModelError
import com.ollitert.llm.server.ui.common.npuDownloadStatus
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import com.ollitert.llm.server.ui.theme.OlliteRTWarningYellow
import java.util.Locale

@Composable
internal fun ActiveModelCard(
  thermal: ThermalSnapshot?,
  status: ServerStatus,
  modelName: String?,
  modelSizeBytes: Long,
  activeAccelerator: String?,
  thinkingEnabled: Boolean,
  speculativeDecodingEnabled: Boolean,
  modelLoadTimeMs: Long,
  isIdleUnloaded: Boolean,
  loadingElapsedSeconds: Long,
  lastError: String?,
  onReloadClick: () -> Unit,
  isEmbedding: Boolean,
  second: SecondaryModelState,
  secondLoadingElapsedSeconds: Long,
  onReloadSecondaryClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val isStopped = status == ServerStatus.STOPPED
  val isLoading = status == ServerStatus.LOADING
  val hasNoActiveModel = isStopped || (status == ServerStatus.ERROR && modelName == null)
  val context = LocalContext.current

  // One chat model needs no label.
  val role = when {
    hasNoActiveModel -> null
    isEmbedding -> stringResource(R.string.capability_embedding)
    second != SecondaryModelState.None -> stringResource(R.string.model_type_chat)
    else -> null
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(24.dp))
      .background(MaterialTheme.colorScheme.surfaceContainerLow)
      .padding(20.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    ModelRow(
      icon = if (isEmbedding) Icons.Outlined.FindInPage else Icons.Outlined.ViewInAr,
      name = if (hasNoActiveModel) stringResource(R.string.status_no_model_loaded) else (modelName ?: stringResource(R.string.status_model_loading)),
      isActive = !isStopped,
      isLoading = isLoading,
      reloadTooltip = stringResource(R.string.status_reload_model_tooltip),
      onReloadClick = onReloadClick.takeUnless { hasNoActiveModel },
      chips = {
        if (!hasNoActiveModel && !isLoading) {
          StatusCapabilityChips(
            accelerator = activeAccelerator,
            thinkingEnabled = thinkingEnabled,
            mtpEnabled = speculativeDecodingEnabled,
          )
        }
      },
    ) {
      if (status == ServerStatus.ERROR) {
        val errorText = if (hasNoActiveModel) {
          when {
            lastError.isNullOrBlank() -> stringResource(R.string.error_unknown)
            lastError.length > 80 -> stringResource(R.string.error_server_check_logs)
            else -> lastError
          }
        } else formatModelError(context, lastError)
        ErrorLines(role, errorText, lastError)
      } else if (isLoading) {
        LoadingLine(role, modelSizeBytes, loadingElapsedSeconds)
      } else if (!isStopped && isIdleUnloaded) {
        IdleLine(role)
      } else if (!isStopped && modelLoadTimeMs > 0) {
        LoadedLine(role, modelSizeBytes, modelLoadTimeMs)
      } else if (isStopped) {
        Text(
          text = stringResource(R.string.status_start_model_hint),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
      }
      if (thermal != null && status == ServerStatus.RUNNING) {
        val battery = thermal.batteryTenthsC
        Text(
          text = when (thermal.pause) {
            ThermalPause.ANDROID -> stringResource(R.string.thermal_android_paused)
            ThermalPause.BATTERY -> if (battery == null) stringResource(R.string.thermal_missing)
              else stringResource(R.string.thermal_battery_paused, battery / 10.0, thermal.resumeBelowC)
            ThermalPause.UNAVAILABLE -> stringResource(R.string.thermal_missing)
            null -> if (battery == null) stringResource(R.string.thermal_android_only)
              else stringResource(R.string.thermal_battery, battery / 10.0)
          },
          style = MaterialTheme.typography.labelSmall,
          color = if (thermal.pause == null) MaterialTheme.colorScheme.onSurfaceVariant else OlliteRTWarningYellow,
        )
      }
    }
    if (second != SecondaryModelState.None) {
      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
      SecondaryModelRow(
        second = second,
        loadingElapsedSeconds = secondLoadingElapsedSeconds,
        // The server loads it only next to a main model.
        onReloadClick = onReloadSecondaryClick.takeUnless { isStopped || status == ServerStatus.ERROR },
      )
    }
  }
}

@Composable
private fun SecondaryModelRow(second: SecondaryModelState, loadingElapsedSeconds: Long, onReloadClick: (() -> Unit)?) {
  val role = stringResource(R.string.capability_embedding)
  ModelRow(
    icon = Icons.Outlined.FindInPage,
    name = (second as? SecondaryModelState.Failed)?.modelName ?: second.activeName ?: return,
    isActive = true,
    isLoading = second is SecondaryModelState.Loading || second is SecondaryModelState.Waiting,
    reloadTooltip = stringResource(R.string.status_reload_embedding_tooltip),
    onReloadClick = onReloadClick,
    chips = {
      if (second is SecondaryModelState.Running) {
        StatusCapabilityChips(accelerator = second.accelerator, thinkingEnabled = false, mtpEnabled = false)
      }
    },
  ) {
    when (second) {
      is SecondaryModelState.Waiting ->
        StatusLine(role, stringResource(R.string.status_loads_after_chat_model), OlliteRTPrimary.copy(alpha = 0.7f))
      is SecondaryModelState.Loading -> LoadingLine(role, second.sizeBytes, loadingElapsedSeconds)
      is SecondaryModelState.Running ->
        if (second.isIdleUnloaded) IdleLine(role)
        else if (second.loadTimeMs > 0) LoadedLine(role, second.sizeBytes, second.loadTimeMs)
      is SecondaryModelState.Failed -> ErrorLines(
        role = role,
        text = if (second.message.length > 80) stringResource(R.string.error_model_load_failed_short) else second.message,
        error = second.message,
      )
      SecondaryModelState.None -> Unit
    }
  }
}

/** @param onReloadClick Null if the model cannot load again now. */
@Composable
private fun ModelRow(
  icon: ImageVector,
  name: String,
  isActive: Boolean,
  isLoading: Boolean,
  reloadTooltip: String,
  onReloadClick: (() -> Unit)?,
  chips: @Composable () -> Unit,
  statusLines: @Composable ColumnScope.() -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      modifier = Modifier
        .size(48.dp)
        .clip(RoundedCornerShape(14.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = if (isActive) OlliteRTPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(26.dp),
      )
    }
    Spacer(modifier = Modifier.width(14.dp))
    Column(modifier = Modifier.weight(1f)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          text = name,
          style = MaterialTheme.typography.titleMedium,
          color = if (isActive) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.weight(1f, fill = false),
        )
        chips()
      }
      Spacer(modifier = Modifier.height(2.dp))
      statusLines()
    }
    if (onReloadClick != null) {
      if (isLoading) {
        Box(
          modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
          contentAlignment = Alignment.Center,
        ) {
          CircularProgressIndicator(
            modifier = Modifier.size(22.dp),
            color = OlliteRTPrimary,
            strokeWidth = 2.dp,
          )
        }
      } else {
        TooltipIconButton(
          icon = Icons.Outlined.Refresh,
          tooltip = reloadTooltip,
          onClick = onReloadClick,
          tint = OlliteRTPrimary,
        )
      }
    }
  }
}

@Composable
private fun StatusLine(role: String?, text: String, color: Color, maxLines: Int = Int.MAX_VALUE) = Text(
  text = if (role == null) text else stringResource(R.string.status_model_role, role, text),
  style = MaterialTheme.typography.labelSmall,
  color = color,
  maxLines = maxLines,
)

@Composable
private fun LoadingLine(role: String?, sizeBytes: Long, elapsedSeconds: Long) = StatusLine(
  role = role,
  text = npuDownloadStatus() ?: if (sizeBytes > 0) {
    stringResource(R.string.status_loading_elapsed_with_size, sizeBytes.humanReadableSize(), elapsedSeconds)
  } else {
    stringResource(R.string.status_loading_elapsed, elapsedSeconds)
  },
  color = OlliteRTPrimary.copy(alpha = 0.7f),
)

@Composable
private fun LoadedLine(role: String?, sizeBytes: Long, loadTimeMs: Long) = StatusLine(
  role = role,
  text = if (sizeBytes > 0) {
    stringResource(R.string.status_loaded_in_with_size, sizeBytes.humanReadableSize(), formatLoadTime(loadTimeMs))
  } else {
    stringResource(R.string.status_loaded_in, formatLoadTime(loadTimeMs))
  },
  color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
)

@Composable
private fun IdleLine(role: String?) =
  StatusLine(role, stringResource(R.string.status_idle_unloaded), OlliteRTWarningYellow.copy(alpha = 0.8f))

/** @param error The complete error, which decides the suggestion. */
@Composable
private fun ErrorLines(role: String?, text: String, error: String?) {
  StatusLine(role, text, MaterialTheme.colorScheme.error, maxLines = 2)
  if (error.isNullOrBlank()) return
  val context = LocalContext.current
  val suggestion = remember(error) { ErrorSuggestions.suggest(ErrorSuggestions.classifyFromString(error), context) }
  if (suggestion != null) StatusLine(null, suggestion, MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3)
}

@Composable
internal fun ReloadModelConfirmDialog(
  text: String,
  onConfirm: () -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(
        text = stringResource(R.string.status_dialog_reload_title),
        style = MaterialTheme.typography.titleMedium,
      )
    },
    text = {
      Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
      )
    },
    confirmButton = {
      Button(onClick = onConfirm) {
        Text(stringResource(R.string.status_dialog_reload_confirm))
      }
    },
    dismissButton = {
      Button(
        onClick = onDismiss,
        colors = ButtonDefaults.buttonColors(
          containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
          contentColor = MaterialTheme.colorScheme.onSurface,
        ),
      ) {
        Text(stringResource(R.string.cancel))
      }
    },
  )
}

internal fun formatLoadTime(ms: Long): String {
  return when {
    ms < 1000 -> "${ms}ms"
    ms < 60_000 -> String.format(Locale.US, "%.1fs", ms / 1000.0)
    else -> String.format(Locale.US, "%dm %ds", ms / 60_000, (ms % 60_000) / 1000)
  }
}
