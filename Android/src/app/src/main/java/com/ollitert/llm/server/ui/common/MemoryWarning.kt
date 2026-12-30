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

package com.ollitert.llm.server.ui.common

import android.content.Context
import androidx.core.content.edit
import com.ollitert.llm.server.diagnostics.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.needsRamForLongTexts
import com.ollitert.llm.server.common.readPhoneRam
import com.ollitert.llm.server.common.recommendedPhoneRamGb
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.bytesToGb
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import com.ollitert.llm.server.ui.theme.SpaceGroteskFontFamily
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

private const val TAG = "OlliteRT.MemWarn"
private const val PREFS_NAME = "memory_warning_prefs"
private const val KEY_PREFIX = "suppress_"

/** Asks before a model starts that needs a phone with more RAM. */
@Composable
fun MemoryWarningAlert(
  model: Model,
  onProceeded: (dontAskAgain: Boolean) -> Unit,
  onDismissed: () -> Unit,
) {
  val context = LocalContext.current
  RamWarningAlert(
    title = stringResource(R.string.memory_warning_title),
    text = stringResource(
      if (model.needsRamForLongTexts) R.string.memory_warning_content_max_tokens else R.string.memory_warning_content,
      model.displayName.ifEmpty { model.name },
    ),
    rows = listOfNotNull(
      readPhoneRam(context)?.let { stringResource(R.string.memory_warning_phone_ram) to ramInGb(it, roundUp = false) },
      model.recommendedPhoneRamGb?.let {
        stringResource(R.string.memory_warning_recommended_ram) to stringResource(R.string.ram_gb, it.toString())
      },
    ),
    canStopAsking = true,
    onProceeded = onProceeded,
    onDismissed = onDismissed,
  )
}

/** @param rows Names and values that the user can compare. */
@Composable
internal fun RamWarningAlert(
  title: String,
  text: String,
  rows: List<Pair<String, String>>,
  canStopAsking: Boolean,
  onProceeded: (dontAskAgain: Boolean) -> Unit,
  onDismissed: () -> Unit,
) {
  var dontAskAgain by remember { mutableStateOf(false) }

  AlertDialog(
    icon = {
      Icon(
        Icons.Rounded.Warning,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.error,
      )
    },
    title = { Text(title, textAlign = TextAlign.Center) },
    text = {
      Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
        Text(text)
        Spacer(modifier = Modifier.height(12.dp))
        rows.forEachIndexed { index, (name, value) ->
          if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
          ) {
            Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            Text(
              text = value,
              style = MaterialTheme.typography.bodyMedium,
              fontFamily = SpaceGroteskFontFamily,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colorScheme.onSurface,
            )
          }
        }
        if (canStopAsking) Row(
          horizontalArrangement = Arrangement.spacedBy(12.dp),
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = dontAskAgain, role = Role.Checkbox, onValueChange = { dontAskAgain = it })
            .padding(vertical = 6.dp),
        ) {
          // The row takes the taps. A checkbox with its own touch area adds empty space around it.
          Checkbox(
            checked = dontAskAgain,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = OlliteRTPrimary),
          )
          Text(
            text = stringResource(R.string.label_dont_ask_again_for_model),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    },
    onDismissRequest = onDismissed,
    confirmButton = {
      Button(onClick = { onProceeded(dontAskAgain) }) {
        Text(stringResource(R.string.memory_warning_proceed_anyway))
      }
    },
    dismissButton = { TextButton(onClick = onDismissed) { Text(stringResource(R.string.cancel)) } },
  )
}

/** With one decimal. Round available RAM down and needed RAM up, so that a small difference stays visible. */
@Composable
internal fun ramInGb(bytes: Long, roundUp: Boolean): String {
  val tenths = bytes.bytesToGb() * 10
  val rounded = (if (roundUp) ceil(tenths) else floor(tenths)) / 10
  return stringResource(R.string.ram_gb, String.format(Locale.US, "%.1f", rounded).removeSuffix(".0"))
}

/** Check if memory warning is suppressed for this model. */
fun isMemoryWarningSuppressed(context: Context, modelName: String): Boolean =
  context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    .getBoolean("$KEY_PREFIX$modelName", false)

/** Suppress memory warning for this model. */
fun suppressMemoryWarning(context: Context, modelName: String) {
  context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    .edit { putBoolean("$KEY_PREFIX$modelName", true) }
}

internal fun showMemoryWarningAgain(context: Context, modelName: String) {
  context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit { remove("$KEY_PREFIX$modelName") }
}

/** Checks if the device's memory is lower than the required minimum for the given model. */
fun isMemoryLow(context: Context, model: Model): Boolean {
  val neededGb = model.recommendedPhoneRamGb ?: return false
  val phoneGb = readPhoneRam(context)?.bytesToGb() ?: return false
  Log.d(TAG, "Device memory (GB): $phoneGb. Model's required min device memory (GB): $neededGb.")
  return phoneGb < neededGb
}
