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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import com.ollitert.llm.server.ui.common.olliteTextFieldColors
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.ui.theme.customColors

@Composable
fun UrlInputDialog(
  title: String,
  label: String,
  confirmText: String,
  loadingText: String,
  isLoading: Boolean,
  error: String?,
  onDismiss: () -> Unit,
  onConfirm: (String) -> Unit,
  helperText: String? = null,
  /** False when the same address would always give the same error. */
  canRetry: Boolean = true,
) {
  var url by rememberSaveable { mutableStateOf("") }
  var submittedUrl by rememberSaveable { mutableStateOf("") }
  // An error is about the address that was sent, so it goes away when the user changes the address.
  val shownError = error.takeIf { url.trim() == submittedUrl }
  val showHttpWarning = shownError == null && url.trim().startsWith("http://", ignoreCase = true)
  val clipboardManager = LocalContext.current.getSystemService(android.content.ClipboardManager::class.java)

  AlertDialog(
    onDismissRequest = { if (!isLoading) onDismiss() },
    title = { Text(title) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (helperText != null) {
          Text(
            helperText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        OutlinedTextField(
          value = url,
          onValueChange = { url = it },
          label = { Text(label) },
          placeholder = { Text("https://...") },
          singleLine = true,
          enabled = !isLoading,
          modifier = Modifier.fillMaxWidth(),
          isError = shownError != null,
          supportingText = when {
            shownError != null -> {
              { Text(shownError, color = MaterialTheme.colorScheme.error) }
            }
            showHttpWarning -> {
              { Text(stringResource(R.string.http_warning), color = MaterialTheme.customColors.warningTextColor) }
            }
            else -> null
          },
          colors = olliteTextFieldColors(),
        )
        if (isLoading) {
          Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
              loadingText,
              style = MaterialTheme.typography.bodySmall,
            )
          }
        }
      }
    },
    confirmButton = {
      Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(
          onClick = {
            clipboardManager?.primaryClip?.getItemAt(0)?.text?.toString()?.let { url = it }
          },
          enabled = !isLoading,
        ) {
          Icon(Icons.Outlined.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(Modifier.size(4.dp))
          Text(stringResource(R.string.paste))
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onDismiss, enabled = !isLoading) {
          Text(stringResource(R.string.cancel))
        }
        Spacer(Modifier.size(8.dp))
        Button(
          onClick = {
            submittedUrl = url.trim()
            onConfirm(submittedUrl)
          },
          enabled = url.isNotBlank() && !isLoading && (shownError == null || canRetry),
        ) {
          Text(confirmText)
        }
      }
    },
  )
}
