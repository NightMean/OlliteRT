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

package com.ollitert.llm.server.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.ui.settings.SettingsViewModel

private fun maxEntriesFromText(text: String): Int = text.toIntOrNull() ?: EMPTY_NUMBER

private fun maxEntriesToText(value: Int): String = if (value == EMPTY_NUMBER) "" else value.toString()

@Composable
internal fun LogPersistenceCard(vm: SettingsViewModel) {
  val showPersistence = vm.settingVisible(LOG_PERSISTENCE_ENABLED.key)
  val showMaxEntries = vm.settingVisible(LOG_MAX_ENTRIES.key)
  val showAutoDelete = vm.settingVisible(LOG_AUTO_DELETE.key)
  val showClearAll = vm.settingVisible(CLEAR_ALL_LOGS.key)

  SettingsCard(
    icon = Icons.Outlined.Storage,
    title = stringResource(R.string.settings_card_log_persistence),
    searchQuery = vm.searchQuery,
  ) {
    val childAlpha = vm.settingAlpha(LOG_MAX_ENTRIES.key)
    var shownCount = 0

    if (showPersistence) {
      ToggleSettingRow(
        label = stringResource(R.string.settings_persist_logs),
        description = stringResource(R.string.settings_persist_logs_desc),
        checked = vm.logPersistenceEnabledEntry.current,
        onCheckedChange = { vm.logPersistenceEnabledEntry.update(it) },
        searchQuery = vm.searchQuery,
      )
      shownCount++
    }

    if (showMaxEntries) {
      if (shownCount > 0) SettingDivider(verticalPadding = 8)
      val maxEntries = vm.logMaxEntriesEntry.current
      var maxEntriesText by remember { mutableStateOf(maxEntriesToText(maxEntries)) }
      LaunchedEffect(maxEntries) {
        if (maxEntriesFromText(maxEntriesText) != maxEntries) maxEntriesText = maxEntriesToText(maxEntries)
      }
      NumericInputRow(
        label = stringResource(R.string.settings_max_log_entries_label),
        description = stringResource(R.string.settings_max_log_entries_desc),
        value = maxEntriesText,
        onValueChange = { text ->
          maxEntriesText = text
          vm.logMaxEntriesEntry.update(maxEntriesFromText(text))
          vm.clearError(LOG_MAX_ENTRIES.key)
        },
        searchQuery = vm.searchQuery,
        isError = vm.hasError(LOG_MAX_ENTRIES.key),
        enabled = vm.isSettingEnabled(LOG_MAX_ENTRIES.key),
        modifier = Modifier.alpha(childAlpha),
      )
      shownCount++
    }

    if (showAutoDelete) {
      if (shownCount > 0) SettingDivider(verticalPadding = 8)
      NumericWithUnitRow(
        def = LOG_AUTO_DELETE,
        baseValue = vm.logAutoDeleteMinutesEntry.current,
        onBaseValueChange = { vm.logAutoDeleteMinutesEntry.update(it) },
        searchQuery = vm.searchQuery,
        isError = vm.hasError(LOG_AUTO_DELETE.key),
        enabled = vm.isSettingEnabled(LOG_AUTO_DELETE.key),
        onErrorClear = { vm.clearError(LOG_AUTO_DELETE.key) },
        modifier = Modifier.alpha(childAlpha),
      )
      shownCount++
    }

    if (showClearAll) {
      if (shownCount > 0) SettingDivider(verticalPadding = 8)
      Column(modifier = Modifier.alpha(childAlpha)) {
        Button(
          onClick = { vm.showClearPersistedDialog = true },
          enabled = vm.isSettingEnabled(CLEAR_ALL_LOGS.key),
          colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
          ),
          shape = RoundedCornerShape(50),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(stringResource(R.string.settings_clear_all_logs_button), fontWeight = FontWeight.Bold)
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
          text = stringResource(R.string.settings_clear_all_logs_desc),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}
