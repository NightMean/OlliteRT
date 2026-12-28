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
package com.ollitert.llm.server.ui.common

import android.content.Context
import android.content.Intent
import com.ollitert.llm.server.diagnostics.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SOC
import com.ollitert.llm.server.data.allowlist.chipDisplayName
import com.ollitert.llm.server.runtime.npu.NpuRuntime
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Returns a function that runs an action. When the action uses the NPU and this device has no
 * libraries for it, it first asks the user to accept Qualcomm's licence and downloads them. The
 * action does not run when the user declines or stops the download.
 */
@Composable
internal fun rememberNpuSetup(): (usesNpu: Boolean, action: () -> Unit) -> Unit {
  val context = LocalContext.current
  var waitingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
  waitingAction?.let { action ->
    KeepInList()
    NpuSetupDialog(
      onReady = {
        waitingAction = null
        action()
      },
      onDismiss = { waitingAction = null },
    )
  }
  return remember(context) {
    { usesNpu, action -> if (usesNpu && !NpuRuntime.isReady(context)) waitingAction = action else action() }
  }
}

@Composable
private fun NpuSetupDialog(onReady: () -> Unit, onDismiss: () -> Unit) {
  val context = LocalContext.current
  // Accepted already when only the download is missing, for example after an app update.
  var isAccepted by remember { mutableStateOf(!NpuRuntime.needsLicense(context)) }
  if (isAccepted) {
    NpuDownloadDialog(onReady = onReady, onDismiss = onDismiss)
  } else {
    NpuLicenseDialog(
      onAccept = {
        NpuRuntime.acceptLicense(context)
        isAccepted = true
      },
      onDismiss = onDismiss,
    )
  }
}

@Composable
private fun NpuDownloadDialog(onReady: () -> Unit, onDismiss: () -> Unit) {
  val context = LocalContext.current
  val currentOnReady by rememberUpdatedState(onReady)
  var attempt by remember { mutableIntStateOf(0) }
  var error by remember { mutableStateOf<String?>(null) }
  // Closing the dialog cancels this effect, and that stops the download.
  LaunchedEffect(attempt) {
    error = null
    error = downloadError(context)
    if (error == null) currentOnReady()
  }
  AlertDialog(
    onDismissRequest = onDismiss,
    // A tap beside the dialog must not stop the download.
    properties = DialogProperties(dismissOnClickOutside = false),
    title = { Text(stringResource(if (error == null) R.string.npu_download_title else R.string.npu_download_failed_title)) },
    text = {
      error?.let { Text(it, style = MaterialTheme.typography.bodyMedium) } ?: NpuDownloadProgress()
    },
    confirmButton = {
      if (error != null) Button(onClick = { attempt++ }) { Text(stringResource(R.string.retry)) }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )
}

/** Downloads the libraries when they are missing. Returns the text for the user when that fails. */
private suspend fun downloadError(context: Context): String? = withContext(Dispatchers.IO) {
  try {
    NpuRuntime.libraryDir(context, NpuRuntime.INTERACTIVE_RETRY_DELAYS_MS) { !isActive }
    null
  } catch (e: IOException) {
    e.message ?: e.javaClass.simpleName
  }
}

@Composable
private fun NpuDownloadProgress() {
  val downloaded by NpuRuntime.downloadedBytes.collectAsStateWithLifecycle()
  val bytes = downloaded ?: 0
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    LinearProgressIndicator(
      progress = { bytes.toFloat() / NpuRuntime.downloadBytes },
      modifier = Modifier.fillMaxWidth(),
    )
    Text(
      stringResource(R.string.npu_download_size, bytes / 1_000_000.0, NpuRuntime.downloadBytes / 1_000_000.0),
      style = MaterialTheme.typography.bodyMedium,
    )
  }
}

/** Text for a model that waits for its NPU libraries, or null while no download runs. */
@Composable
internal fun npuDownloadStatus(): String? {
  val downloaded by NpuRuntime.downloadedBytes.collectAsStateWithLifecycle()
  return downloaded?.let {
    stringResource(R.string.npu_download_status, it / 1_000_000.0, NpuRuntime.downloadBytes / 1_000_000.0)
  }
}

@Composable
private fun NpuLicenseDialog(onAccept: () -> Unit, onDismiss: () -> Unit) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.npu_license_title)) },
    text = {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          AnnotatedString.fromHtml(
            stringResource(R.string.npu_license_body, chipDisplayName(SOC), NpuRuntime.downloadBytes / 1_000_000.0),
          ),
          style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(
          onClick = { scope.launch { context.openNpuLicense() } },
          // Aligns the label with the text above it.
          contentPadding = PaddingValues(0.dp),
        ) {
          Text(stringResource(R.string.npu_license_read))
        }
      }
    },
    confirmButton = { Button(onClick = onAccept) { Text(stringResource(R.string.npu_license_accept)) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )
}

/** Opens the unchanged PDF from Qualcomm's package. Text taken from it mixes up its two columns. */
private suspend fun Context.openNpuLicense() {
  val file = try {
    withContext(Dispatchers.IO) {
      File(cacheDir, "licenses").apply { mkdirs() }.resolve(NpuRuntime.LICENSE_ASSET).also { file ->
        assets.open(NpuRuntime.LICENSE_ASSET).use { input -> file.outputStream().use(input::copyTo) }
      }
    }
  } catch (e: IOException) {
    Log.e("OlliteRT.NpuLicense", "Could not copy the licence", e)
    Toast.makeText(this, R.string.npu_license_copy_failed, Toast.LENGTH_LONG).show()
    return
  }
  val uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
  val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  openOrExplain(R.string.npu_license_no_pdf_app) { startActivity(view) }
}
