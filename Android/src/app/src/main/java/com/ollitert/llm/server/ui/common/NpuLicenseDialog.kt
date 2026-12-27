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
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SOC
import com.ollitert.llm.server.data.allowlist.chipDisplayName
import com.ollitert.llm.server.runtime.npu.NpuRuntime
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Returns a function that runs an action, but first asks the user to accept Qualcomm's licence when
 * the action uses the NPU and this device needs that. The action does not run when the user declines.
 */
@Composable
internal fun rememberNpuLicensePrompt(): (usesNpu: Boolean, action: () -> Unit) -> Unit {
  val context = LocalContext.current
  var waitingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
  waitingAction?.let { action ->
    NpuLicenseDialog(
      onAccept = {
        NpuRuntime.acceptLicense(context)
        waitingAction = null
        action()
      },
      onDismiss = { waitingAction = null },
    )
  }
  return remember(context) {
    { usesNpu, action -> if (usesNpu && NpuRuntime.needsLicense(context)) waitingAction = action else action() }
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
