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

package com.ollitert.llm.server.ui.modelmanager.speech

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.runtime.GpuAvailability
import com.ollitert.llm.server.ui.common.GpuUnavailableDialog
import com.ollitert.llm.server.ui.common.languageNames
import com.ollitert.llm.server.ui.modelmanager.AcceleratorSelectionCard
import com.ollitert.llm.server.ui.modelmanager.ParameterButtonBox
import com.ollitert.llm.server.ui.modelmanager.ReloadNote
import com.ollitert.llm.server.ui.modelmanager.ResetSettingsDialog
import com.ollitert.llm.server.ui.modelmanager.SaveSettingsButton
import com.ollitert.llm.server.ui.modelmanager.SettingsInfoBox
import com.ollitert.llm.server.ui.modelmanager.SettingsSheet
import com.ollitert.llm.server.ui.modelmanager.usableAccelerator

/** The settings of a speech-to-text model. The runtime has no setting for the language. */
@Composable
internal fun SpeechToTextSettingsSheet(
  model: Model,
  onDismiss: () -> Unit,
  onApply: (configValues: Map<String, Any>, isReset: Boolean) -> Unit,
  onEditDefaults: (() -> Unit)?,
) {
  val configValues = model.configValues
  val accelerators = model.accelerators.ifEmpty { listOf(Accelerator.CPU) }
  val gpuAccessible = GpuAvailability.isOpenClAccessible
  var accelerator by rememberSaveable { mutableStateOf(usableAccelerator(configValues, accelerators, gpuAccessible)) }
  var showGpuInfo by remember { mutableStateOf(false) }
  var showReset by remember { mutableStateOf(false) }

  if (showGpuInfo) GpuUnavailableDialog(onDismiss = { showGpuInfo = false })
  if (showReset) {
    ResetSettingsDialog(
      onDismiss = { showReset = false },
      onConfirm = {
        showReset = false
        onApply(configValues + model.configs.associate { it.key.id to it.defaultValue }, true)
      },
    )
  }

  SettingsSheet(onDismiss, onEditDefaults, onReset = { showReset = true }) {
    val onlyLanguage = languageNames(model.languages).values.singleOrNull()
    ParameterButtonBox(
      label = stringResource(R.string.speech_settings_label_language),
      text = onlyLanguage ?: stringResource(R.string.speech_settings_language_automatic),
      enabled = false,
      onClick = {},
    )
    if (onlyLanguage == null) SettingsInfoBox(stringResource(R.string.speech_to_text_settings_explanation))
    AcceleratorSelectionCard(
      availableAccelerators = accelerators,
      selectedAccelerator = accelerator,
      gpuAccessible = gpuAccessible,
      onSelect = { accelerator = it },
      onShowGpuInfo = { showGpuInfo = true },
    )
    if (accelerators.size > 1) ReloadNote(stringResource(R.string.reload_accelerator))
    SaveSettingsButton(onClick = { onApply(configValues + (ConfigKeys.ACCELERATOR.id to accelerator.label), false) })
  }
}
