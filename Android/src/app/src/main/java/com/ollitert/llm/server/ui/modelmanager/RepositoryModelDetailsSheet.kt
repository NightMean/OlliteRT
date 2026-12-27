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

import android.app.ActivityManager
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SOC
import com.ollitert.llm.server.common.copyToClipboard
import com.ollitert.llm.server.common.humanReadableSize
import com.ollitert.llm.server.common.repositoryDeviceHint
import com.ollitert.llm.server.ui.common.PlainTooltipIconButton
import com.ollitert.llm.server.ui.common.SHEET_MAX_WIDTH
import com.ollitert.llm.server.ui.common.TooltipIconButton
import com.ollitert.llm.server.ui.common.npuLabelResId
import com.ollitert.llm.server.ui.common.npuNameResId
import com.ollitert.llm.server.ui.modelmanager.components.UnsupportedVariantsToggle
import com.ollitert.llm.server.ui.modelmanager.components.VariantRow
import com.ollitert.llm.server.ui.common.buildTrackableUrlAnnotatedString
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.allowlist.displayName
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.data.storage.canInspectDiscoveredRemoval
import com.ollitert.llm.server.ui.theme.OlliteRTDeleteRed
import kotlinx.coroutines.delay

/** After this time, a slow server no longer holds back the files that are already checked. */
private const val MAX_WAIT_FOR_ALL_CHECKS_MS = 5_000L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RepositoryModelDetailsSheet(
  model: RepositoryModelSummary,
  files: List<RepositoryFileVariant>,
  managementOnly: Boolean,
  chosenPath: String?,
  loading: Boolean,
  error: Boolean,
  alreadyAdded: Boolean,
  onSelect: (String) -> Unit,
  onDismiss: () -> Unit,
  onContinue: (String) -> Unit,
  unsupportedToggle: Boolean?,
  onShowUnsupportedChange: (Boolean) -> Unit,
  imports: List<RepositoryImport> = emptyList(),
  importsReady: Boolean = true,
  importsError: Boolean = false,
  onRetryImports: () -> Unit = {},
  onDelete: (RepositoryImport) -> Unit = {},
  repositoryUrl: String,
  fileUrl: (String) -> String?,
) {
  var showCompatibilityInfo by remember { mutableStateOf(false) }
  val currentLoading by rememberUpdatedState(loading)
  val sheetState = rememberModalBottomSheetState(
    skipPartiallyExpanded = true,
    confirmValueChange = { !currentLoading || it != SheetValue.Hidden },
  )
  val context = LocalContext.current
  val totalMemory = remember(context) {
    context.getSystemService(ActivityManager::class.java)?.let { manager ->
      ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }.totalMem
    }
  }
  val device = repositoryDeviceHint
  var waitForAllChecks by remember(repositoryUrl) { mutableStateOf(true) }
  LaunchedEffect(repositoryUrl) {
    delay(MAX_WAIT_FOR_ALL_CHECKS_MS)
    waitForAllChecks = false
  }
  val readyFiles = remember(files, imports, managementOnly, waitForAllChecks) {
    if (managementOnly) files else listableFiles(files, imports.mapTo(mutableSetOf()) { it.record.path }, waitForAllChecks)
  }
  val checking = readyFiles.size < files.size
  val reasons = remember(readyFiles, totalMemory, device) {
    readyFiles.associate { it.path to unsupportedReason(it, totalMemory, device, SOC) }
  }
  // An imported file stays in the main list, so that it can always be found and deleted.
  val (listedFiles, unsupportedFiles) = readyFiles.partition { file ->
    reasons[file.path] == null || imports.any { it.record.path == file.path }
  }
  // Recalculated until the user makes a choice, because a file check can rule out the first pick.
  val selectedPath = chosenPath ?: if (managementOnly || !importsReady) null else {
    val supported = listedFiles.filter { reasons[it.path] == null }
    selectRepositoryPath(null, supported.sortedBy { it.needsNpu }.map { it.path }, imports)
  }
  val showUnsupported = unsupportedToggle ?: ((listedFiles.isEmpty() && !checking) || unsupportedFiles.any { it.path == selectedPath })
  val selected = readyFiles.firstOrNull { it.path == selectedPath }
  val validRevision = selected?.path?.let(fileUrl) != null
  ModalBottomSheet(
    onDismissRequest = { if (!loading) onDismiss() },
    // Reserve the top inset before Material measures the drag anchors. Padding that
    // depends on the drag offset can move the expanded anchor during nested scroll.
    modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
    sheetState = sheetState,
    sheetMaxWidth = SHEET_MAX_WIDTH,
  ) {
    Column(Modifier.fillMaxWidth()) {
      Column(
        Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          Text(
            buildTrackableUrlAnnotatedString(repositoryUrl, model.id.substringAfter('/')),
            modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.titleLarge,
          )
          Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        }
        Text(model.id.substringBefore('/'), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
        if (model.downloads >= 0) RepositoryModelStats(model)
        if (managementOnly) Text(stringResource(R.string.repository_offline_details))
        if (importsError) {
          Text(stringResource(R.string.repository_imports_error), color = MaterialTheme.colorScheme.error)
          TextButton(onClick = onRetryImports) { Text(stringResource(R.string.retry)) }
        }
        if (files.isNotEmpty()) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.hf_files_title), style = MaterialTheme.typography.titleMedium)
            PlainTooltipIconButton(
              icon = Icons.Outlined.Info,
              tooltip = stringResource(R.string.hf_compatibility_info_tooltip),
              onClick = { showCompatibilityInfo = true },
              modifier = Modifier.size(32.dp),
              iconSize = 20.dp,
            )
          }
        }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          @Composable
          fun FileRow(file: RepositoryFileVariant) = RepositoryFileRow(
            file = file,
            reason = reasons[file.path],
            selected = selectedPath == file.path,
            loading = loading || !importsReady,
            managementOnly = managementOnly,
            url = fileUrl(file.path),
            imported = imports.firstOrNull { it.record.path == file.path },
            onDelete = onDelete,
            onSelect = {
              // Keep an automatically opened list open when the selection moves out of it.
              if (showUnsupported) onShowUnsupportedChange(true)
              onSelect(file.path)
            },
          )
          listedFiles.forEach { file -> key(file.path) { FileRow(file) } }
          // The selected file stays visible, because Import acts on it.
          unsupportedFiles.filter { showUnsupported || it.path == selectedPath }
            .forEach { file -> key(file.path) { FileRow(file) } }
          val hideableCount = unsupportedFiles.count { it.path != selectedPath }
          if (checking) {
            Row(
              Modifier.padding(vertical = 12.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
              Text(stringResource(R.string.hf_file_checking), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
          }
          // Also shown during a slow check, so that the files that are already checked can be found.
          if (hideableCount > 0) {
            UnsupportedVariantsToggle(hideableCount, showUnsupported, onToggle = { onShowUnsupportedChange(!showUnsupported) })
          }
        }
        if (files.isEmpty() && importsReady && !managementOnly) {
          Text(stringResource(R.string.hf_sheet_no_files), color = MaterialTheme.colorScheme.error)
        } else if (!managementOnly && selected != null && (selected.sizeBytes == null || !validRevision)) {
          Text(stringResource(R.string.hf_explore_metadata_unavailable))
        }
        if (error) Text(stringResource(R.string.hf_explore_save_error), color = MaterialTheme.colorScheme.error)
        if (alreadyAdded) Text(stringResource(R.string.hf_explore_already_added))
      }
      if (!managementOnly) {
        HorizontalDivider(Modifier.padding(top = 12.dp))
        Button(
          enabled = !loading && importsReady && selected?.sizeBytes != null && validRevision && imports.none { it.record.path == selected.path },
          onClick = { selected?.let { onContinue(it.path) } },
          modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 16.dp),
        ) { Text(stringResource(R.string.hf_sheet_import)) }
      }
    }
  }
  if (showCompatibilityInfo) {
    AlertDialog(
      onDismissRequest = { showCompatibilityInfo = false },
      title = { Text(stringResource(R.string.hf_compatibility_info_title)) },
      text = { Text(stringResource(R.string.hf_compatibility_info_body)) },
      confirmButton = { TextButton(onClick = { showCompatibilityInfo = false }) { Text(stringResource(R.string.ok)) } },
    )
  }
}

@Composable
private fun RepositoryFileRow(
  file: RepositoryFileVariant,
  reason: UnsupportedReason?,
  selected: Boolean,
  loading: Boolean,
  managementOnly: Boolean,
  url: String?,
  imported: RepositoryImport?,
  onDelete: (RepositoryImport) -> Unit,
  onSelect: () -> Unit,
) {
  val context = LocalContext.current
  val target = file.target
  val compatibility = when {
    reason is UnsupportedReason.OtherChip ->
      stringResource(R.string.hf_file_needs_chip, reason.target.displayName, stringResource(reason.target.npuNameResId))
    reason == UnsupportedReason.TooLarge -> stringResource(R.string.hf_file_too_large)
    reason == UnsupportedReason.OtherHardware -> stringResource(R.string.hf_file_other_hardware)
    target is ModelFileTarget.NpuOnly -> stringResource(npuLabelResId)
    target is ModelFileTarget.Portable -> stringResource(R.string.variant_gpu_cpu)
    target == ModelFileTarget.Unknown -> stringResource(R.string.hf_file_unknown)
    else -> null
  }
  VariantRow(
    title = file.path,
    details = listOfNotNull(
      compatibility,
      // Nothing in the file confirms the chip, also when the name fits this phone.
      stringResource(R.string.hf_file_unknown).takeIf { target is ModelFileTarget.UnnamedChip && reason == null },
      file.sizeBytes?.humanReadableSize() ?: stringResource(R.string.hf_explore_unknown_size),
      target.suggestedContextTokens?.takeIf { reason == null }?.let { stringResource(R.string.variant_suggested_context, it) },
    ),
    note = imported?.let {
      stringResource(if (it.status == ModelDownloadStatusType.SUCCEEDED) R.string.repository_already_downloaded else R.string.repository_already_imported)
    },
    fixedContextTokens = target.fixedContextTokens.takeIf { reason == null },
    selected = selected,
    enabled = !loading && !managementOnly && imported == null,
    onSelect = onSelect,
    dimmed = imported != null,
  ) {
    if (imported != null) {
      TooltipIconButton(icon = Icons.Outlined.Delete, tooltip = stringResource(R.string.model_tooltip_delete),
        modifier = Modifier.padding(end = 8.dp),
        tint = OlliteRTDeleteRed, backgroundColor = OlliteRTDeleteRed.copy(alpha = 0.12f),
        enabled = !loading && imported.model != null && canInspectDiscoveredRemoval(imported.status),
        onClick = { onDelete(imported) })
    }
    TooltipIconButton(
      icon = Icons.Outlined.ContentCopy,
      tooltip = stringResource(R.string.hf_sheet_copy_link),
      enabled = !loading && url != null,
      onClick = { if (url != null) copyToClipboard(context, "OlliteRT Model URL", url) },
    )
  }
}
