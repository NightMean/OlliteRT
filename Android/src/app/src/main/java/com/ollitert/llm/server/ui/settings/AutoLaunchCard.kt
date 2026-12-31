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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.common.SharedRam
import com.ollitert.llm.server.common.readPhoneRam
import com.ollitert.llm.server.common.sharedRamOfPhone
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.ui.common.SharedRamWarningAlert
import com.ollitert.llm.server.ui.common.highlightSearchMatches
import com.ollitert.llm.server.ui.common.openLink
import com.ollitert.llm.server.ui.settings.SettingsViewModel
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary

private class AutoStartRamQuestion(val ram: SharedRam, val main: Model, val second: Model, val apply: () -> Unit)

@Composable
internal fun AutoLaunchCard(vm: SettingsViewModel, downloadedModels: List<Model>) {
  val context = LocalContext.current
  val embeddingModels = downloadedModels.filter { it.isEmbedding }
  val defaultModel = vm.defaultModelEntry.current
  // An embedding model runs alone or next to a chat model.
  val isDefaultEmbedding = embeddingModels.any { it.name == defaultModel }
  val isSecondaryModelEnabled = defaultModel != null && !isDefaultEmbedding
  val secondaryModel = vm.secondaryModelEntry.current
  // A saved model can be missing here, for example after its source was turned off. Show it, so that the user can remove it.
  val secondaryModelNames = (embeddingModels.map { it.name } + listOfNotNull(secondaryModel)).distinct()
  var ramQuestion by remember { mutableStateOf<AutoStartRamQuestion?>(null) }

  // Nobody can answer a question at an auto start, so it comes here.
  fun choose(mainName: String?, secondName: String?, apply: () -> Unit) {
    val main = downloadedModels.find { it.name == mainName }?.takeUnless { it.isEmbedding }
    val second = embeddingModels.find { it.name == secondName }
    val phoneRam = readPhoneRam(context)
    if (main == null || second == null || phoneRam == null) return apply()
    val ram = sharedRamOfPhone(phoneRam, listOf(main, second))
    if (ram.isEnough) apply() else ramQuestion = AutoStartRamQuestion(ram, main, second, apply)
  }

  fun isAnyVisible(vararg settings: SettingDef) = settings.any { vm.settingVisible(it.key) }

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
      if (downloadedModels.isEmpty()) {
        Text(
          text = stringResource(R.string.settings_no_downloaded_models),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
      } else {
        val embeddingLabel = stringResource(R.string.capability_embedding)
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
            downloadedModels.forEach { model ->
              add(SettingsDropdownOption(value = model.name, label = model.name, tag = embeddingLabel.takeIf { model.isEmbedding }))
            }
          },
          onSelected = { modelName ->
            choose(mainName = modelName, secondName = secondaryModel) {
              vm.defaultModelEntry.update(modelName)
              if (modelName == null) vm.autoStartOnBootEntry.update(false)
            }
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

    if (isAnyVisible(DEFAULT_MODEL) && isAnyVisible(SECONDARY_MODEL)) {
      SettingDivider()
    }

    if (vm.settingVisible(SECONDARY_MODEL.key)) {
      Column(modifier = Modifier.alpha(if (isSecondaryModelEnabled) 1f else 0.4f)) {
        Text(
          text = highlightSearchMatches(stringResource(R.string.settings_secondary_model_label), vm.searchQuery, OlliteRTPrimary),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(4.dp))
        if (secondaryModelNames.isEmpty()) {
          Text(
            text = stringResource(R.string.settings_no_downloaded_embedding_models),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
          )
        } else {
          SettingsDropdown(
            // The saved choice comes back when the user selects a chat model again.
            selectedValue = secondaryModel.takeIf { isSecondaryModelEnabled },
            options = listOf(
              SettingsDropdownOption<String?>(
                value = null,
                label = stringResource(R.string.settings_secondary_model_none),
                dividerAfter = true,
              ),
            ) + secondaryModelNames.map { SettingsDropdownOption(value = it, label = it) },
            onSelected = { choose(mainName = defaultModel, secondName = it) { vm.secondaryModelEntry.update(it) } },
            modifier = Modifier.fillMaxWidth(),
            enabled = isSecondaryModelEnabled,
          )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
          text = stringResource(
            when {
              defaultModel == null -> R.string.settings_secondary_model_needs_default
              isDefaultEmbedding -> R.string.settings_secondary_model_needs_chat
              else -> R.string.settings_secondary_model_desc
            },
          ),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }

    if (isAnyVisible(DEFAULT_MODEL, SECONDARY_MODEL) && isAnyVisible(START_ON_BOOT)) {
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

    if (isAnyVisible(DEFAULT_MODEL, SECONDARY_MODEL, START_ON_BOOT) && isAnyVisible(KEEP_ALIVE)) {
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
        onBaseValueChange = { vm.keepAliveMinutesEntry.update(it) },
        searchQuery = vm.searchQuery,
        isError = vm.hasError(KEEP_ALIVE_TIMEOUT.key),
        enabled = vm.keepAliveEnabledEntry.current,
        onErrorClear = { vm.clearError(KEEP_ALIVE_TIMEOUT.key) },
        modifier = Modifier.alpha(vm.settingAlpha(KEEP_ALIVE_TIMEOUT.key)),
      )
    }

    if (isAnyVisible(DEFAULT_MODEL, SECONDARY_MODEL, START_ON_BOOT, KEEP_ALIVE) && isAnyVisible(DONTKILLMYAPP)) {
      SettingDivider()
    }

    if (vm.settingVisible(DONTKILLMYAPP.key)) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .clip(RoundedCornerShape(12.dp))
          .clickable { context.openLink("https://dontkillmyapp.com") }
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

  ramQuestion?.let { question ->
    SharedRamWarningAlert(
      ram = question.ram,
      added = question.second,
      kept = listOf(question.main),
      canStopAsking = false,
      onProceeded = {
        vm.allowLowRam(question.second.name)
        question.apply()
        ramQuestion = null
      },
      onDismissed = { ramQuestion = null },
    )
  }
}
