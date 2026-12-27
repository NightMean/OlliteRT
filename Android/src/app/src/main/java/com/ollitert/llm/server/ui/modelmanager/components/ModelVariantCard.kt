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

package com.ollitert.llm.server.ui.modelmanager.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SOC
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.humanReadableSize
import com.ollitert.llm.server.common.isPixelDevice
import com.ollitert.llm.server.data.allowlist.chipDisplayName
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelDownloadStatus
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.data.model.RuntimeType
import com.ollitert.llm.server.data.model.UnsupportedModelVariant
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.NumberSliderConfig
import com.ollitert.llm.server.ui.common.KeepInList
import com.ollitert.llm.server.ui.common.MarkdownText
import com.ollitert.llm.server.ui.common.SHEET_MAX_WIDTH
import com.ollitert.llm.server.ui.common.TooltipIconButton
import com.ollitert.llm.server.ui.common.npuLabelResId
import com.ollitert.llm.server.ui.modelmanager.ModelGroup
import com.ollitert.llm.server.ui.modelmanager.ModelManagerViewModel
import com.ollitert.llm.server.ui.modelmanager.isOfferedForDownload
import com.ollitert.llm.server.ui.modelmanager.npuSamplingLimitation
import com.ollitert.llm.server.ui.theme.customColors

/**
 * Card of a model with more than one variant for this phone. Each downloaded variant has its own
 * row, because it is a separate model for the server and its API.
 */
@Composable
internal fun ModelVariantCard(
  group: ModelGroup,
  modelManagerViewModel: ModelManagerViewModel,
  onModelClicked: (Model) -> Unit,
  onBenchmarkClicked: (Model) -> Unit,
  onOpenSettings: (Model) -> Unit,
  serverStatus: ServerStatus,
  activeModelName: String?,
  lastError: String?,
  onStopServer: () -> Unit,
  onNavigateToProviderTokens: () -> Unit,
  searchQuery: String,
  showRecommendations: Boolean,
) {
  val uiState by modelManagerViewModel.uiState.collectAsStateWithLifecycle()
  val isServerActive = serverStatus == ServerStatus.RUNNING || serverStatus == ServerStatus.LOADING
  val (offered, started) = group.variants.partition {
    // A model in use keeps its row, and with it the Stop button, even if its file is gone.
    isOfferedForDownload(uiState.modelDownloadStatus[it.name]) && !(isServerActive && it.name == activeModelName)
  }
  // Saved, because the sheet must be there to receive the result of a licence page or permission
  // request when Android has recreated the activity in the meantime.
  var showPicker by rememberSaveable { mutableStateOf(false) }
  var pickedName by rememberSaveable { mutableStateOf("") }
  val isPickerDone = offered.isEmpty() || started.any { it.name == pickedName }
  LaunchedEffect(isPickerDone) { if (isPickerDone) showPicker = false }

  Box(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.customColors.modelCardBgColor)
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      ModelNameAndStatus(
        model = group.primary,
        downloadStatus = null,
        modifier = Modifier.fillMaxWidth(),
        searchQuery = searchQuery,
        showRecommendations = showRecommendations,
        actionInset = 52.dp,
        showStatus = false,
        capabilities = group.capabilities,
      )
      if (group.primary.info.isNotEmpty()) {
        MarkdownText(
          group.primary.info,
          smallFontSize = true,
          textColor = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(top = 4.dp),
          searchQuery = searchQuery,
        )
      }
      started.forEach { variant ->
        key(variant.name) {
          HorizontalDivider(Modifier.padding(top = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
          StartedVariant(
            model = variant,
            downloadStatus = uiState.modelDownloadStatus[variant.name],
            modelManagerViewModel = modelManagerViewModel,
            onModelClicked = onModelClicked,
            onBenchmarkClicked = onBenchmarkClicked,
            onOpenSettings = onOpenSettings,
            serverStatus = serverStatus,
            activeModelName = activeModelName,
            lastError = lastError,
            onStopServer = onStopServer,
            onNavigateToProviderTokens = onNavigateToProviderTokens,
          )
        }
      }
      if (offered.isNotEmpty()) {
        Button(
          onClick = {
            pickedName = offered.minBy { it.isNpuOnly }.name
            showPicker = true
          },
          colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
          ),
          contentPadding = PaddingValues(horizontal = 12.dp),
          modifier = Modifier.fillMaxWidth().padding(top = 4.dp).defaultMinSize(minHeight = 42.dp),
        ) {
          Icon(Icons.Outlined.FileDownload, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
          Text(
            stringResource(if (started.isEmpty()) R.string.download else R.string.variant_download_another),
            style = MaterialTheme.typography.titleMedium,
          )
        }
      }
    }
    Box(Modifier.align(Alignment.TopEnd).padding(12.dp)) {
      FavoriteButton(group.variants, modelManagerViewModel)
    }
  }

  if (showPicker && offered.isNotEmpty()) {
    KeepInList()
    VariantPickerSheet(
      title = group.primary.displayName.ifEmpty { group.primary.name },
      variants = offered.sortedBy { it.isNpuOnly },
      pickedName = pickedName,
      onPick = { pickedName = it },
      unsupported = group.primary.unsupportedVariants,
      downloadStatus = uiState.modelDownloadStatus,
      modelManagerViewModel = modelManagerViewModel,
      onNavigateToProviderTokens = {
        showPicker = false
        onNavigateToProviderTokens()
      },
      onDismiss = { showPicker = false },
    )
  }
}

@Composable
private fun StartedVariant(
  model: Model,
  downloadStatus: ModelDownloadStatus?,
  modelManagerViewModel: ModelManagerViewModel,
  onModelClicked: (Model) -> Unit,
  onBenchmarkClicked: (Model) -> Unit,
  onOpenSettings: (Model) -> Unit,
  serverStatus: ServerStatus,
  activeModelName: String?,
  lastError: String?,
  onStopServer: () -> Unit,
  onNavigateToProviderTokens: () -> Unit,
) {
  val isInUse = activeModelName == model.name && (serverStatus == ServerStatus.RUNNING || serverStatus == ServerStatus.LOADING)
  // Download progress and errors are too long to share a line with the buttons.
  val isDownloaded = downloadStatus?.status == ModelDownloadStatusType.SUCCEEDED
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      FlowRow(
        Modifier.weight(1f),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
      ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          Icon(Icons.Outlined.Memory, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
          Text(variantLabel(model), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
        }
        // The button takes no extra space, so that the gaps on this line look equal. Android still accepts taps around it.
        if (model.isNpuOnly) VariantInfoButton(variantLabel(model), variantInfo(model), Modifier.size(24.dp))
        if (isDownloaded) ModelSizeAndProgress(model, downloadStatus)
      }
      DeleteModelButton(
        model = model,
        modelManagerViewModel = modelManagerViewModel,
        downloadStatus = downloadStatus,
        isModelInUse = isInUse,
      )
      if (isInUse || isDownloaded) {
        TooltipIconButton(
          icon = Icons.Outlined.Settings,
          tooltip = stringResource(R.string.model_tooltip_inference_settings),
          onClick = { onOpenSettings(model) },
        )
      }
    }
    ModelUpdateLabel(model)
    if (isDownloaded) ModelContextNote(model) else ModelStatusLine(model, downloadStatus)
    DownloadModelPanel(
      model = model,
      downloadStatus = downloadStatus,
      modelManagerViewModel = modelManagerViewModel,
      onTryItClicked = { onModelClicked(model) },
      onBenchmarkClicked = { onBenchmarkClicked(model) },
      onNavigateToProviderTokens = onNavigateToProviderTokens,
      showBenchmarkButton = model.runtimeType == RuntimeType.LITERT_LM,
      serverStatus = serverStatus,
      activeModelName = activeModelName,
      onStopServer = onStopServer,
    )
    ModelRunStatusText(model, serverStatus, activeModelName, lastError)
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VariantPickerSheet(
  title: String,
  variants: List<Model>,
  pickedName: String,
  onPick: (String) -> Unit,
  unsupported: List<UnsupportedModelVariant>,
  downloadStatus: Map<String, ModelDownloadStatus>,
  modelManagerViewModel: ModelManagerViewModel,
  onNavigateToProviderTokens: () -> Unit,
  onDismiss: () -> Unit,
) {
  var checkingAccess by remember { mutableStateOf(false) }
  var dismissAfterCheck by remember { mutableStateOf(false) }
  var showUnsupported by remember { mutableStateOf(false) }
  val selected = variants.firstOrNull { it.name == pickedName } ?: variants.first()
  // The list can lose the picked variant while the sheet is open.
  LaunchedEffect(selected.name) { onPick(selected.name) }
  // The sheet can already be on its way out when Download is tapped.
  LaunchedEffect(checkingAccess) { if (!checkingAccess && dismissAfterCheck) onDismiss() }
  // The access check belongs to the button in this sheet. Closing the sheet, or picking another
  // variant, would cancel the download without a message.
  val canHide by rememberUpdatedState(!checkingAccess)
  ModalBottomSheet(
    onDismissRequest = { if (checkingAccess) dismissAfterCheck = true else onDismiss() },
    sheetState = rememberModalBottomSheetState(
      skipPartiallyExpanded = true,
      confirmValueChange = { it != SheetValue.Hidden || canHide },
    ),
    properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !checkingAccess),
    sheetMaxWidth = SHEET_MAX_WIDTH,
  ) {
    Column(
      Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(title, style = MaterialTheme.typography.titleLarge)
      Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        variants.forEach { variant ->
          VariantRow(
            title = variantLabel(variant),
            details = listOfNotNull(
              variant.totalBytes.humanReadableSize(),
              if (variant.isNpuOnly) stringResource(R.string.variant_for_chip, chipDisplayName(SOC)) else null,
              variant.maxContextChoice?.let { stringResource(R.string.variant_context_up_to, it) },
            ),
            fixedContextTokens = variant.fixedContextTokens,
            selected = variant.name == selected.name,
            enabled = !checkingAccess,
            onSelect = { onPick(variant.name) },
          ) { VariantInfoButton(variantLabel(variant), variantInfo(variant)) }
        }
        if (showUnsupported) unsupported.forEach { variant ->
          VariantRow(
            title = stringResource(npuLabelResId),
            details = listOf(
              stringResource(R.string.variant_needs_chip, chipDisplayName(variant.chip)),
              variant.sizeInBytes.humanReadableSize(),
            ),
            selected = false,
            enabled = false,
            onSelect = {},
            dimmed = true,
          )
        }
        if (unsupported.isNotEmpty()) {
          UnsupportedVariantsToggle(unsupported.size, showUnsupported, onToggle = { showUnsupported = !showUnsupported })
        }
      }
    }
    // Each variant needs its own button state, such as the result of its access check.
    key(selected.name) {
      Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 16.dp)) {
        DownloadAndTryButton(
          model = selected,
          enabled = downloadStatus[selected.name] != null,
          downloadStatus = downloadStatus[selected.name],
          modelManagerViewModel = modelManagerViewModel,
          onClicked = {},
          modifierWhenExpanded = Modifier.weight(1f),
          onNavigateToProviderTokens = onNavigateToProviderTokens,
          onCheckingAccessChange = { checkingAccess = it },
        )
      }
    }
  }
}

/** The largest context size that the user can choose, or null if it is fixed or not known. */
private val Model.maxContextChoice: Int?
  get() = if (fixedContextTokens != null) null
    else (configs.firstOrNull { it.key == ConfigKeys.MAX_TOKENS } as? NumberSliderConfig)?.sliderMax?.toInt()

@Composable
private fun variantInfo(model: Model): VariantInfo {
  if (model.isNpuOnly) {
    return VariantInfo(
      title = stringResource(R.string.variant_info_title, stringResource(npuLabelResId)),
      paragraphs = listOfNotNull(
        AnnotatedString(stringResource(if (isPixelDevice()) R.string.variant_info_tpu_what else R.string.variant_info_npu_what)),
        AnnotatedString.fromHtml(stringResource(R.string.variant_info_npu_chip, chipDisplayName(SOC))),
        model.fixedContextTokens?.let { AnnotatedString.fromHtml(stringResource(R.string.variant_info_npu_context, it)) },
        npuSamplingLimitation(),
        AnnotatedString(stringResource(R.string.variant_info_npu_problems)),
      ),
    )
  }
  val gpu = model.accelerators.isEmpty() || Accelerator.GPU in model.accelerators
  val cpu = model.accelerators.isEmpty() || Accelerator.CPU in model.accelerators
  return VariantInfo(
    title = if (gpu && cpu) stringResource(R.string.variant_info_gpu_cpu_title)
      else stringResource(R.string.variant_info_title, variantLabel(model)),
    paragraphs = listOfNotNull(
      stringResource(
        when {
          gpu && cpu -> R.string.variant_info_gpu_cpu_what
          gpu -> R.string.variant_info_gpu_what
          else -> R.string.variant_info_cpu_what
        },
      ),
      stringResource(R.string.variant_info_standard_phones),
      model.maxContextChoice?.let { stringResource(R.string.variant_info_context_up_to, it) },
    ).map(::AnnotatedString),
  )
}

@Composable
private fun variantLabel(model: Model): String = when {
  model.isNpuOnly -> stringResource(npuLabelResId)
  model.accelerators.isEmpty() -> stringResource(R.string.variant_gpu_cpu)
  // A phone can lack one of them, so name only the accelerators that this model can use here.
  else -> model.accelerators.sortedByDescending { it == Accelerator.GPU }.joinToString(" / ") { it.label }
}
