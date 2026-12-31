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
import com.ollitert.llm.server.common.SharedRam
import com.ollitert.llm.server.common.readPhoneRam
import com.ollitert.llm.server.common.sharedRamOfPhone
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.ui.common.SharedRamWarningAlert
import com.ollitert.llm.server.ui.common.highlightSearchMatches
import com.ollitert.llm.server.ui.common.icon
import com.ollitert.llm.server.ui.common.labelResId
import com.ollitert.llm.server.ui.common.openLink
import com.ollitert.llm.server.ui.common.shortLabelResId
import com.ollitert.llm.server.ui.settings.SettingsViewModel
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary

private const val DISABLED_ALPHA = 0.4f

private class AutoStartRamQuestion(val ram: SharedRam, val added: Model, val kept: List<Model>, val apply: () -> Unit)

@Composable
internal fun AutoLaunchCard(vm: SettingsViewModel, downloadedModels: List<Model>) {
  val context = LocalContext.current
  val defaultModel = downloadedModels.find { it.name == vm.defaultModelEntry.current }
  var ramQuestion by remember { mutableStateOf<AutoStartRamQuestion?>(null) }

  /** Nobody can answer a question at an auto start, so it comes here. [added] is the new default model, or a new secondary one. */
  fun choose(added: Model?, isDefault: Boolean, apply: () -> Unit) {
    val main = if (isDefault) added else defaultModel
    val secondary = SECONDARY_MODELS.keys.filter { it != main?.type && (isDefault || it != added?.type) }
      .mapNotNull { type -> downloadedModels.find { it.type == type && it.name == vm.secondaryModelEntry(type).current } }
    val kept = if (isDefault) secondary else listOfNotNull(main) + secondary
    val phoneRam = readPhoneRam(context)
    if (added == null || kept.isEmpty() || phoneRam == null) return apply()
    val ram = sharedRamOfPhone(phoneRam, kept + added)
    if (ram.isEnough) apply() else ramQuestion = AutoStartRamQuestion(ram, added, kept, apply)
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
        val manualStartLabel = stringResource(R.string.settings_none_manual_start)
        val typeTags = ModelType.entries.associateWith { stringResource(it.shortLabelResId) }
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
              add(SettingsDropdownOption(value = model.name, label = model.name, tag = typeTags[model.type], icon = model.type.icon))
            }
          },
          onSelected = { modelName ->
            choose(added = downloadedModels.find { it.name == modelName }, isDefault = true) {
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

    val secondarySettings = SECONDARY_MODELS.values.toTypedArray()
    if (isAnyVisible(DEFAULT_MODEL) && isAnyVisible(*secondarySettings)) {
      SettingDivider()
    }

    if (isAnyVisible(*secondarySettings)) {
      SecondaryModelFields(
        vm = vm,
        downloadedModels = downloadedModels,
        defaultModel = defaultModel,
        onSelected = { type, name ->
          choose(added = downloadedModels.find { it.name == name }, isDefault = false) { vm.secondaryModelEntry(type).update(name) }
        },
      )
    }

    if (isAnyVisible(DEFAULT_MODEL, *secondarySettings) && isAnyVisible(START_ON_BOOT)) {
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

    if (isAnyVisible(DEFAULT_MODEL, *secondarySettings, START_ON_BOOT) && isAnyVisible(KEEP_ALIVE)) {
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

    if (isAnyVisible(DEFAULT_MODEL, *secondarySettings, START_ON_BOOT, KEEP_ALIVE) && isAnyVisible(DONTKILLMYAPP)) {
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
      added = question.added,
      kept = question.kept,
      canStopAsking = false,
      onProceeded = {
        // The answer is for all of them, because an auto start skips the last ones and not the new one.
        (question.kept + question.added).forEach { vm.allowLowRam(it.name) }
        question.apply()
        ramQuestion = null
      },
      onDismissed = { ramQuestion = null },
    )
  }
}

/** One field for each type, because only one model of each type can run. */
@Composable
private fun SecondaryModelFields(
  vm: SettingsViewModel,
  downloadedModels: List<Model>,
  defaultModel: Model?,
  onSelected: (type: ModelType, modelName: String?) -> Unit,
) {
  val hasDefaultModel = vm.defaultModelEntry.current != null
  Column(modifier = Modifier.alpha(if (hasDefaultModel) 1f else DISABLED_ALPHA)) {
    Text(
      text = highlightSearchMatches(stringResource(R.string.settings_secondary_models_label), vm.searchQuery, OlliteRTPrimary),
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    for ((type, setting) in SECONDARY_MODELS) {
      if (!vm.settingVisible(setting.key)) continue
      val selected = vm.secondaryModelEntry(type).current
      // A saved model can be missing here, for example after its source was turned off. Show it, so that the user can remove it.
      val names = (downloadedModels.filter { it.type == type }.map { it.name } + listOfNotNull(selected)).distinct()
      val isUsedByDefaultModel = defaultModel?.type == type
      val isEnabled = hasDefaultModel && !isUsedByDefaultModel && names.isNotEmpty()
      Spacer(modifier = Modifier.height(8.dp))
      SettingsDropdown(
        // The saved choice comes back when the user selects a default model of another type.
        selectedValue = selected.takeIf { isEnabled },
        options = listOf(
          SettingsDropdownOption<String?>(
            value = null,
            label = stringResource(
              when {
                isUsedByDefaultModel -> R.string.settings_secondary_model_is_default
                names.isEmpty() -> R.string.settings_secondary_model_not_downloaded
                else -> R.string.settings_secondary_model_none
              },
            ),
            dividerAfter = true,
          ),
        ) + names.map { SettingsDropdownOption(value = it, label = it) },
        onSelected = { onSelected(type, it) },
        modifier = Modifier.fillMaxWidth().alpha(if (isEnabled || !hasDefaultModel) 1f else DISABLED_ALPHA),
        enabled = isEnabled,
        icon = type.icon,
        iconDescription = stringResource(type.labelResId),
        tag = stringResource(type.shortLabelResId),
      )
    }
    Spacer(modifier = Modifier.height(4.dp))
    Text(
      text = stringResource(
        if (hasDefaultModel) R.string.settings_secondary_models_desc else R.string.settings_secondary_model_needs_default,
      ),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}
