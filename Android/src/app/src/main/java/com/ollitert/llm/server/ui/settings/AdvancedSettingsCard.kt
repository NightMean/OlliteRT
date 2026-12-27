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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.ui.common.highlightSearchMatches
import com.ollitert.llm.server.ui.common.olliteTextFieldColors
import com.ollitert.llm.server.ui.settings.SettingsViewModel
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType

@Composable
internal fun AdvancedSettingsCard(vm: SettingsViewModel) {
  CollapsibleSettingsCard(
    icon = Icons.Outlined.Science,
    title = stringResource(R.string.settings_card_advanced_settings),
    expanded = vm.advancedSettingsExpanded || vm.shouldAutoExpandAdvanced,
    onExpandedChange = { vm.advancedSettingsExpanded = it },
    searchQuery = vm.searchQuery,
  ) {
    val showSeed = vm.settingVisible(DEFAULT_SEED.key)
    val showChatCompletions = vm.settingVisible(TIMEOUT_CHAT_COMPLETIONS.key)
    val showResponses = vm.settingVisible(TIMEOUT_RESPONSES.key)
    val showBlocking = vm.settingVisible(TIMEOUT_BLOCKING.key)
    val showWarmup = vm.settingVisible(TIMEOUT_WARMUP.key)
    val showKeepAliveRecheck = vm.settingVisible(TIMEOUT_KEEP_ALIVE_RECHECK.key)
    val showCleanupAwait = vm.settingVisible(TIMEOUT_CLEANUP_AWAIT.key)
    val showAnyTimeout = showChatCompletions || showResponses || showBlocking ||
      showWarmup || showKeepAliveRecheck || showCleanupAwait

    Column {
      if (showSeed) {
        SectionHeader(
          icon = Icons.Outlined.Tune,
          title = stringResource(R.string.settings_advanced_sampling_section),
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
          text = highlightSearchMatches(
            stringResource(R.string.settings_default_seed_label),
            vm.searchQuery,
            OlliteRTPrimary,
          ),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(4.dp))
        OutlinedTextField(
          value = vm.defaultSeedEntry.current,
          onValueChange = { value ->
            vm.defaultSeedEntry.update(value.filter { it.isDigit() })
            vm.clearError(DEFAULT_SEED.key)
          },
          placeholder = { Text(stringResource(R.string.settings_default_seed_placeholder)) },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          isError = vm.hasError(DEFAULT_SEED.key),
          colors = olliteTextFieldColors(isError = vm.hasError(DEFAULT_SEED.key)),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
          text = stringResource(R.string.settings_default_seed_desc),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      if (showSeed && showAnyTimeout) {
        Spacer(modifier = Modifier.height(12.dp))
      }

      if (showAnyTimeout) {
        SectionHeader(
          icon = Icons.Outlined.Timer,
          title = stringResource(R.string.settings_advanced_timeouts_section),
        )
        Spacer(modifier = Modifier.height(12.dp))

        var shownTimeouts = 0

        if (showChatCompletions) {
          NumericWithUnitRow(
            def = TIMEOUT_CHAT_COMPLETIONS,
            baseValue = vm.timeoutChatCompletionsEntry.current,
            onBaseValueChange = { vm.timeoutChatCompletionsEntry.update(it) },
            searchQuery = vm.searchQuery,
            isError = vm.hasError(TIMEOUT_CHAT_COMPLETIONS.key),
            onErrorClear = { vm.clearError(TIMEOUT_CHAT_COMPLETIONS.key) },
          )
          shownTimeouts++
        }

        if (showResponses) {
          if (shownTimeouts > 0) SettingDivider()
          NumericWithUnitRow(
            def = TIMEOUT_RESPONSES,
            baseValue = vm.timeoutResponsesEntry.current,
            onBaseValueChange = { vm.timeoutResponsesEntry.update(it) },
            searchQuery = vm.searchQuery,
            isError = vm.hasError(TIMEOUT_RESPONSES.key),
            onErrorClear = { vm.clearError(TIMEOUT_RESPONSES.key) },
          )
          shownTimeouts++
        }

        if (showBlocking) {
          if (shownTimeouts > 0) SettingDivider()
          NumericWithUnitRow(
            def = TIMEOUT_BLOCKING,
            baseValue = vm.timeoutBlockingEntry.current,
            onBaseValueChange = { vm.timeoutBlockingEntry.update(it) },
            searchQuery = vm.searchQuery,
            isError = vm.hasError(TIMEOUT_BLOCKING.key),
            onErrorClear = { vm.clearError(TIMEOUT_BLOCKING.key) },
          )
          shownTimeouts++
        }

        if (showWarmup) {
          if (shownTimeouts > 0) SettingDivider()
          NumericWithUnitRow(
            def = TIMEOUT_WARMUP,
            baseValue = vm.timeoutWarmupEntry.current,
            onBaseValueChange = { vm.timeoutWarmupEntry.update(it) },
            searchQuery = vm.searchQuery,
            isError = vm.hasError(TIMEOUT_WARMUP.key),
            onErrorClear = { vm.clearError(TIMEOUT_WARMUP.key) },
          )
          shownTimeouts++
        }

        if (showKeepAliveRecheck) {
          if (shownTimeouts > 0) SettingDivider()
          NumericWithUnitRow(
            def = TIMEOUT_KEEP_ALIVE_RECHECK,
            baseValue = vm.timeoutKeepAliveRecheckEntry.current,
            onBaseValueChange = { vm.timeoutKeepAliveRecheckEntry.update(it) },
            searchQuery = vm.searchQuery,
            isError = vm.hasError(TIMEOUT_KEEP_ALIVE_RECHECK.key),
            onErrorClear = { vm.clearError(TIMEOUT_KEEP_ALIVE_RECHECK.key) },
          )
          shownTimeouts++
        }

        if (showCleanupAwait) {
          if (shownTimeouts > 0) SettingDivider()
          NumericWithUnitRow(
            def = TIMEOUT_CLEANUP_AWAIT,
            baseValue = vm.timeoutCleanupAwaitEntry.current,
            onBaseValueChange = { vm.timeoutCleanupAwaitEntry.update(it) },
            searchQuery = vm.searchQuery,
            isError = vm.hasError(TIMEOUT_CLEANUP_AWAIT.key),
            onErrorClear = { vm.clearError(TIMEOUT_CLEANUP_AWAIT.key) },
          )
        }
      }
    }
  }
}

@Composable
private fun SectionHeader(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  title: String,
) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Icon(
      imageVector = icon,
      contentDescription = null,
      tint = OlliteRTPrimary,
      modifier = Modifier.size(16.dp),
    )
    Spacer(modifier = Modifier.width(6.dp))
    Text(
      text = title,
      style = MaterialTheme.typography.titleSmall,
      color = MaterialTheme.colorScheme.onSurface,
    )
  }
  Spacer(modifier = Modifier.height(6.dp))
  HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}
