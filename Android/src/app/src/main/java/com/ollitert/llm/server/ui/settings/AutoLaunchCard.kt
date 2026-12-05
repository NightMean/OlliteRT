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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.ui.common.highlightSearchMatches
import com.ollitert.llm.server.ui.settings.SettingsViewModel
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary

@Composable
internal fun AutoLaunchCard(
  vm: SettingsViewModel,
  downloadedModelNames: List<String>,
  asrModelNames: List<String> = emptyList(),
  ttsModelNames: List<String> = emptyList(),
) {
  val uriHandler = LocalUriHandler.current

  SettingsCard(
    icon = Icons.Outlined.PlayArrow,
    title = stringResource(R.string.settings_card_auto_launch),
    searchQuery = vm.searchQuery,
  ) {
    if (vm.settingVisible(DEFAULT_MODEL.key)) {
      Text(
        text = highlightSearchMatches(stringResource(R.string.settings_default_model_label), vm.searchQuery, OlliteRTPrimary),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(modifier = Modifier.height(4.dp))
      if (downloadedModelNames.isEmpty()) {
        Text(
          text = stringResource(R.string.settings_no_downloaded_models),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
      } else {
        val manualStartLabel = stringResource(R.string.settings_none_manual_start)
        SettingsDropdown(
          selectedValue = vm.defaultModelEntry.current,
          options = buildList {
            add(
              SettingsDropdownOption<String?>(
                value = null,
                label = manualStartLabel,
                dividerAfter = true,
              ),
            )
            downloadedModelNames.forEach { modelName ->
              add(SettingsDropdownOption(value = modelName, label = modelName))
            }
          },
          onSelected = { modelName ->
            vm.defaultModelEntry.update(modelName)
            if (modelName == null) vm.autoStartOnBootEntry.update(false)
          },
          modifier = Modifier.fillMaxWidth(),
        )
      }
      Spacer(modifier = Modifier.height(4.dp))
      Text(
        text = stringResource(R.string.settings_default_model_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }

    if (vm.settingVisible(DEFAULT_ASR.key)) {
      Text(
        text = highlightSearchMatches(stringResource(R.string.settings_default_asr_label), vm.searchQuery, OlliteRTPrimary),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(modifier = Modifier.height(4.dp))
      SettingsDropdown(
        selectedValue = vm.defaultAsrEntry.current,
        options = buildList {
          add(
            SettingsDropdownOption<String?>(
              value = null,
              label = stringResource(R.string.settings_audio_none_label),
              dividerAfter = true,
            ),
          )
          asrModelNames.forEach { modelName ->
            add(SettingsDropdownOption(value = modelName, label = modelName))
          }
        },
        onSelected = { modelName -> vm.defaultAsrEntry.update(modelName) },
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(modifier = Modifier.height(4.dp))
      Text(
        text = stringResource(R.string.settings_default_asr_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }

    if (vm.settingVisible(DEFAULT_ASR.key) && vm.settingVisible(DEFAULT_TTS.key)) {
      SettingDivider()
    }

    if (vm.settingVisible(DEFAULT_TTS.key)) {
      Text(
        text = highlightSearchMatches(stringResource(R.string.settings_default_tts_label), vm.searchQuery, OlliteRTPrimary),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(modifier = Modifier.height(4.dp))
      SettingsDropdown(
        selectedValue = vm.defaultTtsEntry.current,
        options = buildList {
          add(
            SettingsDropdownOption<String?>(
              value = null,
              label = stringResource(R.string.settings_audio_none_label),
              dividerAfter = true,
            ),
          )
          ttsModelNames.forEach { modelName ->
            add(SettingsDropdownOption(value = modelName, label = modelName))
          }
        },
        onSelected = { modelName -> vm.defaultTtsEntry.update(modelName) },
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(modifier = Modifier.height(4.dp))
      Text(
        text = stringResource(R.string.settings_default_tts_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }

    if ((vm.settingVisible(DEFAULT_MODEL.key) || vm.settingVisible(DEFAULT_ASR.key) || vm.settingVisible(DEFAULT_TTS.key)) &&
      vm.settingVisible(START_ON_BOOT.key)
    ) {
      SettingDivider()
    }

    if (vm.settingVisible(START_ON_BOOT.key)) {
      ToggleSettingRow(
        label = stringResource(R.string.settings_start_on_boot),
        description = stringResource(
          if (vm.defaultModelEntry.current == null) R.string.settings_start_on_boot_desc_no_model
          else R.string.settings_start_on_boot_desc,
        ),
        checked = vm.autoStartOnBootEntry.current,
        onCheckedChange = { vm.autoStartOnBootEntry.update(it) },
        searchQuery = vm.searchQuery,
        enabled = vm.isSettingEnabled(START_ON_BOOT.key),
        alphaOverride = vm.settingAlpha(START_ON_BOOT.key),
      )
    }

    if (vm.settingVisible(START_ON_BOOT.key) && vm.settingVisible(KEEP_ALIVE.key)) {
      SettingDivider()
    }

    if (vm.settingVisible(KEEP_ALIVE.key)) {
      ToggleSettingRow(
        label = stringResource(R.string.settings_keep_alive),
        description = stringResource(R.string.settings_keep_alive_desc),
        checked = vm.keepAliveEnabledEntry.current,
        onCheckedChange = { vm.keepAliveEnabledEntry.update(it) },
        searchQuery = vm.searchQuery,
      )

      SettingDivider(verticalPadding = 8)

      NumericWithUnitRow(
        def = KEEP_ALIVE_TIMEOUT,
        baseValue = vm.keepAliveMinutesEntry.current,
        savedBaseValue = vm.keepAliveMinutesEntry.saved,
        onBaseValueChange = { vm.keepAliveMinutesEntry.update(it) },
        searchQuery = vm.searchQuery,
        isError = vm.hasError(KEEP_ALIVE_TIMEOUT.key),
        enabled = vm.keepAliveEnabledEntry.current,
        onErrorClear = { vm.clearError(KEEP_ALIVE_TIMEOUT.key) },
        modifier = Modifier.alpha(vm.settingAlpha(KEEP_ALIVE_TIMEOUT.key)),
      )
    }

    if (vm.settingVisible(KEEP_ALIVE.key) && vm.settingVisible(DONTKILLMYAPP.key)) {
      SettingDivider()
    }

    if (vm.settingVisible(DONTKILLMYAPP.key)) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(12.dp))
          .clickable { uriHandler.openUri("https://dontkillmyapp.com") }
          .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = highlightSearchMatches(stringResource(R.string.settings_dontkillmyapp_title), vm.searchQuery, OlliteRTPrimary),
            style = MaterialTheme.typography.bodyMedium,
            color = OlliteRTPrimary,
          )
          Text(
            text = stringResource(R.string.settings_dontkillmyapp_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
          imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
          contentDescription = stringResource(R.string.settings_dontkillmyapp_cd),
          tint = OlliteRTPrimary,
          modifier = Modifier.size(18.dp),
        )
      }
    }
  }
}
