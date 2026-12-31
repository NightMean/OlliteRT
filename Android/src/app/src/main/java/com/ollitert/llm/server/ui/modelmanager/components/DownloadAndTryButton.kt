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

import android.content.Intent
import android.os.Environment
import android.os.StatFs
import com.ollitert.llm.server.diagnostics.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.allowlist.isHuggingFaceUrl
import com.ollitert.llm.server.common.SharedRamRequest
import com.ollitert.llm.server.common.isWifiConnected
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelDownloadStatus
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.data.model.isChat
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.npu.usesNpu
import com.ollitert.llm.server.ui.common.ErrorAlertDialog
import com.ollitert.llm.server.ui.common.LoadingBlockingOverlay
import com.ollitert.llm.server.ui.common.MemoryWarningAlert
import com.ollitert.llm.server.ui.common.WifiWarningAlert
import com.ollitert.llm.server.ui.common.checkNotificationPermissionAndStartDownload
import com.ollitert.llm.server.ui.common.isMemoryLow
import com.ollitert.llm.server.ui.common.isMemoryWarningSuppressed
import com.ollitert.llm.server.ui.common.rememberNpuSetup
import com.ollitert.llm.server.ui.common.rememberSharedRamCheck
import com.ollitert.llm.server.ui.common.suppressMemoryWarning
import com.ollitert.llm.server.ui.modelmanager.DownloadGateCoordinator
import com.ollitert.llm.server.ui.modelmanager.DownloadGateOutcome
import com.ollitert.llm.server.ui.modelmanager.ModelCardState
import com.ollitert.llm.server.ui.modelmanager.ModelManagerViewModel
import com.ollitert.llm.server.ui.modelmanager.RunningModels
import com.ollitert.llm.server.ui.modelmanager.modelCardState
import com.ollitert.llm.server.ui.modelmanager.neighborsAfterStart
import com.ollitert.llm.server.data.allowlist.ModelUrlResult
import com.ollitert.llm.server.data.allowlist.configuredHfTokenOrNull
import com.ollitert.llm.server.ui.common.KeepInList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection

private const val TAG = "OlliteRT.DownloadBtn"

internal enum class HfTokenDialogReason { MISSING, INVALID }

/**
 * 3 GB reserved for system stability. Downloads are blocked unless
 * availableBytes > modelSize + this reserve, preventing the device from
 * running out of space for OS operations after a large model download.
 * The storage bar on the Models screen subtracts this from the displayed
 * "available" space so the user sees what's actually usable for models.
 */
internal const val SYSTEM_RESERVED_STORAGE_IN_BYTES = 3 * (1L shl 30)

/** True while a download runs, and when it left a part of the file. The button then shows its progress and a way to remove it. */
internal fun ModelDownloadStatus?.hasUnfinishedFile(model: Model): Boolean = when (this?.status) {
  ModelDownloadStatusType.IN_PROGRESS,
  ModelDownloadStatusType.UNZIPPING,
  ModelDownloadStatusType.PARTIALLY_DOWNLOADED -> true
  // A refused link fails before the first byte, so the status does not show an earlier partial file.
  ModelDownloadStatusType.FAILED -> model.downloadRefused || (receivedBytes > 0L && totalBytes > 0L)
  else -> false
}

/**
 * Handles the "Download & Try it" button click, managing the model download process.
 *
 * For HuggingFace URLs that require authentication, uses the stored HF token from Settings.
 * If the token is missing, prompts the user to set one; if invalid, shows an error dialog.
 * For gated repositories, shows how to request access on Hugging Face.
 *
 * For non-HuggingFace URLs, the download starts directly. If the model is already downloaded,
 * the [onClicked] callback is executed instead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadAndTryButton(
  model: Model,
  enabled: Boolean,
  downloadStatus: ModelDownloadStatus?,
  modelManagerViewModel: ModelManagerViewModel,
  onClicked: () -> Unit,
  modifier: Modifier = Modifier,
  onNavigateToProviderTokens: () -> Unit = {},
  modifierWhenExpanded: Modifier = Modifier,
  compact: Boolean = false,
  canShowTryIt: Boolean = true,
  running: RunningModels = RunningModels(),
  runActions: ModelRunActions? = null,
  onCheckingAccessChange: (Boolean) -> Unit = {},
) {
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  var checkingToken by remember { mutableStateOf(false) }
  var showAgreementAckSheet by remember { mutableStateOf(false) }
  var showErrorDialog by remember { mutableStateOf(false) }
  var showAccessErrorDialog by remember { mutableStateOf(false) }
  var showModelNotFoundDialog by remember { mutableStateOf(false) }
  var showStopActiveDialog by remember { mutableStateOf(false) }
  var hfTokenDialogReason by remember { mutableStateOf<HfTokenDialogReason?>(null) }
  var showMemoryWarning by remember { mutableStateOf(false) }
  var showStorageWarning by remember { mutableStateOf(false) }
  var showWifiWarning by remember { mutableStateOf(false) }
  var startAdds by remember { mutableStateOf(false) }
  var useHuggingFaceToken by rememberSaveable(model.name) { mutableStateOf(false) }
  val sheetState = rememberModalBottomSheetState()
  val downloadGate = remember { DownloadGateCoordinator.forViewModel(modelManagerViewModel) }

  val isFailed = downloadStatus?.status == ModelDownloadStatusType.FAILED
  val needToDownloadFirst =
    (downloadStatus?.status == ModelDownloadStatusType.NOT_DOWNLOADED || isFailed) &&
      model.localFileRelativeDirPathOverride.isEmpty()
  val downloadSucceeded = downloadStatus?.status == ModelDownloadStatusType.SUCCEEDED
  val failedWithProgress = isFailed && downloadStatus.hasUnfinishedFile(model)
  val showDownloadProgress = !downloadSucceeded && (checkingToken || downloadStatus.hasUnfinishedFile(model))
  var curDownloadProgress: Float

  val permissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      modelManagerViewModel.downloadModel(model, useHuggingFaceToken)
    }

  val startDownload: (Boolean) -> Unit = { requiresToken ->
    useHuggingFaceToken = requiresToken
    checkNotificationPermissionAndStartDownload(
      context = context,
      launcher = permissionLauncher,
      startDownload = { modelManagerViewModel.downloadModel(model, requiresToken) },
    )
    checkingToken = false
  }

  val currentOnCheckingAccessChange by rememberUpdatedState(onCheckingAccessChange)
  LaunchedEffect(checkingToken) { currentOnCheckingAccessChange(checkingToken) }

  // Starring the card can move it outside the viewport before its access check returns.
  if (
    checkingToken || showAgreementAckSheet || showErrorDialog || showAccessErrorDialog || showModelNotFoundDialog ||
    showStopActiveDialog || hfTokenDialogReason != null || showMemoryWarning || showStorageWarning || showWifiWarning
  ) KeepInList()

  val agreementAckLauncher: ActivityResultLauncher<Intent> =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.StartActivityForResult()
    ) {
      Log.d(TAG, "User closes the browser tab. Verifying access before downloading.")
      checkingToken = true
      scope.launch(Dispatchers.IO) {
        val token = configuredHfTokenOrNull(modelManagerViewModel.getHfToken())
        val urlResult = modelManagerViewModel.getModelUrlResponse(model = model, accessToken = token)
        withContext(Dispatchers.Main) {
          if (urlResult is ModelUrlResult.Success && urlResult.code == HttpURLConnection.HTTP_OK) {
            Log.d(TAG, "Agreement accepted. Starting download.")
            startDownload(token != null)
          } else {
            Log.d(TAG, "Agreement not accepted. Resetting.")
            checkingToken = false
          }
        }
      }
    }

  val withNpuReady = rememberNpuSetup()
  val downloadOrStart = {
    scope.launch {
      if (needToDownloadFirst) {
        checkingToken = isHuggingFaceUrl(model.url)
        val outcome = withContext(Dispatchers.IO) { downloadGate.resolveDownloadAccess(model) }
        when (outcome) {
          is DownloadGateOutcome.StartDownload -> startDownload(outcome.useHuggingFaceToken)
          is DownloadGateOutcome.NetworkError -> {
            Log.e(TAG, "Network error while checking access: ${outcome.message}")
            checkingToken = false
            showErrorDialog = true
          }
          DownloadGateOutcome.AccessError -> {
            checkingToken = false
            showAccessErrorDialog = true
          }
          DownloadGateOutcome.ModelNotFound -> {
            checkingToken = false
            showModelNotFoundDialog = true
          }
          DownloadGateOutcome.NeedsAgreement -> {
            checkingToken = false
            showAgreementAckSheet = true
          }
          is DownloadGateOutcome.NeedsHfToken -> {
            checkingToken = false
            hfTokenDialogReason = outcome.reason
          }
        }
      } else {
        withContext(Dispatchers.Main) {
          if (startAdds) {
            runActions?.add?.invoke(model)
          } else if (!isWifiConnected(context)) {
            showWifiWarning = true
          } else {
            onClicked()
          }
        }
      }
    }
  }

  // Starting a model asks too, because an imported file or a changed licence comes without a download.
  val handleClickButton = { withNpuReady(needToDownloadFirst && model.usesNpu) { downloadOrStart() } }

  val checkPhoneRamAndStart = {
    if (isMemoryLow(context = context, model = model) && !isMemoryWarningSuppressed(context, model.name)) showMemoryWarning = true
    else handleClickButton()
  }

  val withEnoughSharedRam = rememberSharedRamCheck()
  val checkMemoryAndClickDownloadButton = {
    val request = if (needToDownloadFirst) null else neighborsAfterStart(model, running, startAdds)?.let { neighbors ->
      neighbors.kept.mapNotNull(modelManagerViewModel::getModelByName).takeIf { it.isNotEmpty() }?.let { kept ->
        SharedRamRequest(added = model, kept = kept, freed = neighbors.freed?.let(modelManagerViewModel::getModelByName))
      }
    }
    if (request != null) {
      // One question about RAM is enough.
      withEnoughSharedRam(request) { wasAsked -> if (wasAsked) handleClickButton() else checkPhoneRamAndStart() }
    } else if (needToDownloadFirst && isStorageLow(model)) {
      showStorageWarning = true
    } else {
      checkPhoneRamAndStart()
    }
  }

  fun start(add: Boolean) {
    if (checkingToken) return
    startAdds = add
    checkMemoryAndClickDownloadButton()
  }

  if (!showDownloadProgress) {
    var buttonModifier: Modifier = modifier.defaultMinSize(minHeight = 42.dp)
    if (!compact) {
      buttonModifier = buttonModifier.then(modifierWhenExpanded)
    }

    val cardState = modelCardState(model, running)
    if (cardState == ModelCardState.Loading || cardState == ModelCardState.LoadingSecondary) {
      ModelLoadingButton(
        if (cardState == ModelCardState.Loading) R.string.label_loading_model else R.string.label_loading_secondary_model,
        buttonModifier,
        compact,
      )
    } else if (cardState is ModelCardState.StopServer || cardState is ModelCardState.StopSecondary) {
      val stopsServer = cardState is ModelCardState.StopServer
      ModelRunButton(
        textRes = if (stopsServer) R.string.button_stop_server else R.string.button_stop_secondary_model,
        icon = Icons.Outlined.StopCircle,
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.error,
        onClick = {
          if (!stopsServer) runActions?.stopSecondary?.invoke(model.type)
          else if (RequestLogStore.entries.value.any { it.isPending }) showStopActiveDialog = true
          else runActions?.stopServer?.invoke()
        },
        modifier = buttonModifier,
        compact = compact,
      )
    } else if (downloadSucceeded && (cardState is ModelCardState.SwitchOrAdd || cardState is ModelCardState.ReplaceSecond)) {
      Box(buttonModifier) {
        // The same size for both, because the longer text would shrink alone.
        val maxFontSize = if (cardState is ModelCardState.SwitchOrAdd) 14.sp else 16.sp
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          ModelRunButton(
            textRes = R.string.button_switch_model,
            icon = Icons.Rounded.SwapHoriz,
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            onClick = { start(add = false) },
            modifier = Modifier.weight(1f),
            enabled = !running.isLoading,
            compact = compact,
            maxFontSize = maxFontSize,
          )
          if (cardState is ModelCardState.SwitchOrAdd) ModelRunButton(
            textRes = if (model.isChat) R.string.button_add_chat_model else R.string.button_add_secondary_model,
            icon = Icons.Rounded.Add,
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            onClick = { start(add = true) },
            modifier = Modifier.weight(1f),
            enabled = !running.isLoading,
            compact = compact,
            maxFontSize = maxFontSize,
          )
        }
        if (running.isLoading) LoadingBlockingOverlay(stringResource(R.string.model_loading_hint_wait))
      }
    } else {
      val isStartDisabled = running.isLoading && downloadSucceeded
      val effectiveEnabled = enabled && !isStartDisabled
      Box(modifier = buttonModifier) {
        Button(
          modifier = Modifier.defaultMinSize(minHeight = 42.dp).fillMaxWidth(),
          enabled = effectiveEnabled,
          colors = ButtonDefaults.buttonColors(
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            containerColor = if ((!downloadSucceeded || !canShowTryIt) && model.localFileRelativeDirPathOverride.isEmpty()) {
              MaterialTheme.colorScheme.surfaceContainer
            } else {
              MaterialTheme.colorScheme.primary
            }
          ),
          contentPadding = PaddingValues(horizontal = 12.dp),
          onClick = { start(add = false) },
        ) {
          val textColor = if (!effectiveEnabled) {
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
          } else if (!downloadSucceeded && model.localFileRelativeDirPathOverride.isEmpty()) {
            MaterialTheme.colorScheme.onSurface
          } else {
            MaterialTheme.colorScheme.onPrimary
          }
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              if (needToDownloadFirst) Icons.Outlined.FileDownload else Icons.AutoMirrored.Rounded.ArrowForward,
              contentDescription = null,
              tint = textColor,
            )
            if (!compact) {
              if (needToDownloadFirst) {
                Text(
                  stringResource(R.string.download),
                  color = textColor,
                  style = MaterialTheme.typography.titleMedium,
                )
              } else if (canShowTryIt) {
                Text(
                  stringResource(R.string.try_it),
                  color = textColor,
                  style = MaterialTheme.typography.titleMedium,
                  maxLines = 1,
                  autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 16.sp, stepSize = 1.sp),
                )
              }
            }
          }
        }
        if (isStartDisabled) {
          LoadingBlockingOverlay(stringResource(R.string.model_loading_hint_wait))
        }
      }
    }
  } else {
    curDownloadProgress = if (downloadStatus != null && downloadStatus.totalBytes > 0) {
      downloadStatus.receivedBytes.toFloat() / downloadStatus.totalBytes.toFloat()
    } else 0f
    if (curDownloadProgress.isNaN()) {
      curDownloadProgress = 0f
    }
    val animatedProgress = remember { Animatable(curDownloadProgress) }

    var downloadProgressModifier: Modifier = modifier
    if (!compact) {
      downloadProgressModifier = downloadProgressModifier.fillMaxWidth()
    }
    downloadProgressModifier = downloadProgressModifier
      .clip(CircleShape)
      .background(MaterialTheme.colorScheme.surfaceContainer)
      .padding(horizontal = 8.dp)
      .height(42.dp)
    Row(modifier = downloadProgressModifier, verticalAlignment = Alignment.CenterVertically) {
      if (checkingToken) {
        Text(
          stringResource(R.string.checking_access),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurface,
          textAlign = TextAlign.Center,
          modifier = if (!compact) Modifier.fillMaxWidth() else Modifier.padding(horizontal = 4.dp),
        )
      } else {
        val percentColor = if (failedWithProgress) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        Text(
          "${(curDownloadProgress * 100).toInt()}%",
          style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
          color = percentColor,
          modifier = Modifier.padding(start = 12.dp).width(if (compact) 32.dp else 44.dp),
        )
        if (!compact) {
          val barColor = if (failedWithProgress) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
          LinearProgressIndicator(
            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
            progress = { animatedProgress.value },
            color = barColor,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
          )
        }
        // A retry starts a new download, which the app does not do with a refused link.
        if (failedWithProgress && !model.downloadRefused) {
          val cbRetry = stringResource(R.string.cd_retry_download_icon)
          IconButton(
            onClick = {
              modelManagerViewModel.retryDownloadModel(model = model)
            },
            colors = IconButtonDefaults.iconButtonColors(
              containerColor = MaterialTheme.colorScheme.surfaceContainer
            ),
            modifier = Modifier.semantics { contentDescription = cbRetry },
          ) {
            Icon(Icons.Outlined.Refresh, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface)
          }
        }
        val cbStop = stringResource(R.string.cd_stop_icon)
        IconButton(
          onClick = {
            modelManagerViewModel.cancelDownloadModel(model = model)
          },
          colors = IconButtonDefaults.iconButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
          ),
          modifier = Modifier.semantics { contentDescription = cbStop },
        ) {
          Icon(Icons.Outlined.Close, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface)
        }
      }
    }
    LaunchedEffect(curDownloadProgress) {
      animatedProgress.animateTo(curDownloadProgress, animationSpec = tween(150))
    }
  }

  if (showAgreementAckSheet) {
    GatedAgreementSheet(
      model = model,
      sheetState = sheetState,
      agreementAckLauncher = agreementAckLauncher,
      onDismiss = {
        showAgreementAckSheet = false
        checkingToken = false
      },
    )
  }

  if (showErrorDialog) {
    ErrorAlertDialog(
      title = stringResource(R.string.dialog_network_error_title),
      text = stringResource(R.string.dialog_network_error_body),
      onDismiss = { showErrorDialog = false },
      confirmLabel = stringResource(R.string.close),
    )
  }

  if (showAccessErrorDialog) {
    ErrorAlertDialog(
      title = stringResource(R.string.dialog_model_access_error_title),
      text = stringResource(R.string.dialog_model_access_error_body),
      onDismiss = { showAccessErrorDialog = false },
      confirmLabel = stringResource(R.string.close),
    )
  }

  if (showModelNotFoundDialog) {
    ErrorAlertDialog(
      title = stringResource(R.string.dialog_model_not_found_title),
      text = stringResource(R.string.dialog_model_not_found_body),
      onDismiss = { showModelNotFoundDialog = false },
      confirmLabel = stringResource(R.string.close),
    )
  }

  if (showStopActiveDialog) {
    StopActiveRequestsDialog(
      onConfirmStop = {
        showStopActiveDialog = false
        runActions?.stopServer?.invoke()
      },
      onDismiss = { showStopActiveDialog = false },
    )
  }

  hfTokenDialogReason?.let { reason ->
    HfTokenRequiredDialog(
      reason = reason,
      onNavigateToProviderTokens = onNavigateToProviderTokens,
      onDismiss = { hfTokenDialogReason = null },
    )
  }

  if (showMemoryWarning) {
    MemoryWarningAlert(
      model = model,
      onProceeded = { dontAskAgain ->
        if (dontAskAgain) {
          suppressMemoryWarning(context, model.name)
        }
        handleClickButton()
        showMemoryWarning = false
      },
      onDismissed = { showMemoryWarning = false },
    )
  }

  if (showStorageWarning) {
    StorageWarningDialog(
      model = model,
      onProceedAnyway = { handleClickButton() },
      onDismiss = { showStorageWarning = false },
    )
  }

  if (showWifiWarning) {
    WifiWarningAlert(
      port = modelManagerViewModel.getPort(),
      onStartAnyway = {
        showWifiWarning = false
        onClicked()
      },
      onDismissed = { showWifiWarning = false },
    )
  }
}

/** Returns true when available storage is less than the given size plus the system reserve. */
internal fun isStorageLow(sizeInBytes: Long): Boolean {
  if (sizeInBytes <= 0) return false
  return try {
    val stat = StatFs(Environment.getDataDirectory().path)
    val availableBytes = stat.availableBlocksLong * stat.blockSizeLong
    availableBytes < sizeInBytes + SYSTEM_RESERVED_STORAGE_IN_BYTES
  } catch (e: Exception) {
    Log.w(TAG, "Failed to check storage availability", e)
    false
  }
}

/** Returns true when available storage is less than the model's total download size. */
private fun isStorageLow(model: Model): Boolean = isStorageLow(model.totalBytes)
