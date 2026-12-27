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

package com.ollitert.llm.server.ui.modelmanager

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.DEFAULT_MAX_TOKEN
import com.ollitert.llm.server.data.prefs.DEFAULT_TEMPERATURE
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPK
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPP
import com.ollitert.llm.server.data.prefs.ValueType
import com.ollitert.llm.server.proto.LlmConfig
import com.ollitert.llm.server.ui.common.ConfigEditorsPanel
import com.ollitert.llm.server.ui.common.NumberInputState

private val namePattern = Regex("^[a-zA-Z0-9._-]+$")
private val capabilityRows = listOf(
  ConfigKeys.SUPPORT_IMAGE,
  ConfigKeys.SUPPORT_AUDIO,
  ConfigKeys.SUPPORT_THINKING,
  ConfigKeys.SUPPORT_TOOLS,
  ConfigKeys.SUPPORT_SPECULATIVE_DECODING,
).chunked(2)

/** Edits import defaults. The caller owns persistence and the meaning of a rename. */
@Composable
internal fun EditModelDefaultsDialog(
  initialName: String,
  fileExtension: String,
  initialConfig: LlmConfig,
  isCurrentlyActive: Boolean,
  onDismiss: () -> Unit,
  onSave: (String, LlmConfig, (Int?) -> Unit) -> Unit,
  validateName: (String) -> Int? = { null },
  target: ModelFileTarget? = null,
) {
  val context = LocalContext.current
  val interactionSource = remember { MutableInteractionSource() }
  var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
  var nameError by remember { mutableStateOf<Int?>(null) }
  var saveError by remember { mutableStateOf<Int?>(null) }
  val numberInput = remember { NumberInputState() }
  var isSaving by remember { mutableStateOf(false) }
  val fixedContextTokens = target.fixedContextTokens
  val values = rememberSaveable(initialConfig, target, saver = configValuesSaver) {
    mutableStateMapOf<String, Any>().apply {
      for (config in buildImportConfigsLlm(context, fileExtension)) {
        if (config.key != ConfigKeys.NAME && config.key != ConfigKeys.MODEL_TYPE) put(config.key.id, config.defaultValue)
      }
      put(ConfigKeys.DEFAULT_MAX_TOKENS.id, (fixedContextTokens ?: initialConfig.defaultMaxTokens).toFloat())
      put(ConfigKeys.DEFAULT_TOPK.id, initialConfig.defaultTopk.toFloat())
      put(ConfigKeys.DEFAULT_TOPP.id, initialConfig.defaultTopp)
      put(ConfigKeys.DEFAULT_TEMPERATURE.id, initialConfig.defaultTemperature)
      put(ConfigKeys.SUPPORT_IMAGE.id, initialConfig.supportImage)
      put(ConfigKeys.SUPPORT_AUDIO.id, initialConfig.supportAudio)
      put(ConfigKeys.SUPPORT_THINKING.id, initialConfig.supportThinking)
      put(ConfigKeys.SUPPORT_TOOLS.id, initialConfig.supportTools)
      put(ConfigKeys.SUPPORT_SPECULATIVE_DECODING.id, initialConfig.supportSpeculativeDecoding)
      if (initialConfig.compatibleAcceleratorsList.isNotEmpty()) {
        put(ConfigKeys.COMPATIBLE_ACCELERATORS.id, initialConfig.compatibleAcceleratorsList.joinToString(","))
      }
      if (target is ModelFileTarget.Compiled) put(ConfigKeys.COMPATIBLE_ACCELERATORS.id, Accelerator.NPU.label)
    }
  }

  val npuOnly = selectsOnlyNpu(values)
  val editConfigs = remember(context, fileExtension, target, npuOnly) {
    buildImportConfigsLlm(
      context, fileExtension,
      canChangeMaxTokens = fixedContextTokens == null,
      usesSampling = !npuOnly,
      canChangeAccelerator = target !is ModelFileTarget.Compiled,
    ).filter { it.key != ConfigKeys.NAME && it.key != ConfigKeys.MODEL_TYPE }
  }

  fun nameErrorFor(value: String): Int? = when {
    value.isBlank() -> R.string.error_model_name_empty
    value != initialName && modelNameError(value) != null -> modelNameError(value)
    value != initialName && !namePattern.matches(value) -> R.string.error_model_name_invalid_chars
    else -> validateName(value)
  }

  Dialog(onDismissRequest = { if (!isSaving) onDismiss() }) {
    val focusManager = LocalFocusManager.current
    Card(
      modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().clickable(
        interactionSource = interactionSource,
        indication = null,
      ) { focusManager.clearFocus() },
      shape = RoundedCornerShape(16.dp),
    ) {
      Column(
        modifier = Modifier.padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        Text(
          stringResource(R.string.dialog_edit_model_defaults_title),
          style = MaterialTheme.typography.titleLarge,
          modifier = Modifier.padding(bottom = 4.dp),
        )
        Row(
          modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          if (isCurrentlyActive) {
            Icon(
              Icons.Rounded.Error,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(18.dp),
            )
          }
          Text(
            stringResource(
              if (isCurrentlyActive) R.string.dialog_edit_model_active_warning
              else R.string.dialog_edit_model_defaults_note,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }

        Column(
          modifier = Modifier.verticalScroll(rememberScrollState()).weight(1f, fill = false),
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          OutlinedTextField(
            value = name,
            onValueChange = {
              name = it
              nameError = nameErrorFor(it)
            },
            label = { Text(stringResource(R.string.config_label_name)) },
            suffix = { Text(fileExtension, color = MaterialTheme.colorScheme.onSurfaceVariant) },
            isError = nameError != null,
            supportingText = nameError?.let { error -> { Text(stringResource(error)) } },
            singleLine = true,
            enabled = !isCurrentlyActive && !isSaving,
            modifier = Modifier.fillMaxWidth(),
          )
          NpuSettingsNote(fixedContextTokens, usesSampling = !npuOnly)
          ConfigEditorsPanel(configs = editConfigs, values = values, numberInput = numberInput)
          for (row in capabilityRows) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
              for (key in row) {
                CompactToggle(
                  label = stringResource(key.labelResId),
                  checked = values[key.id] == true,
                  onCheckedChange = { values[key.id] = it },
                  modifier = Modifier.weight(1f),
                  enabled = !isSaving,
                )
              }
              if (row.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
          }
          saveError?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        }

        Row(
          modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
          horizontalArrangement = Arrangement.End,
        ) {
          TextButton(enabled = !isSaving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
          Button(
            onClick = {
              nameError = nameErrorFor(name)
              if (nameError != null || !numberInput.checkRange(context)) return@Button
              isSaving = true
              saveError = null
              onSave(name, configFromValues(values)) { error ->
                isSaving = false
                saveError = error
              }
            },
            enabled = !isSaving,
          ) {
            Text(stringResource(R.string.button_save))
          }
        }
      }
    }
  }
}

private fun configFromValues(values: Map<String, Any>): LlmConfig = LlmConfig.newBuilder()
  .addAllCompatibleAccelerators(
    safeConfigValue(values, ConfigKeys.COMPATIBLE_ACCELERATORS, ValueType.STRING, SUPPORTED_ACCELERATORS.first().label)
      .split(","),
  )
  .setDefaultMaxTokens(safeConfigValue(values, ConfigKeys.DEFAULT_MAX_TOKENS, ValueType.INT, DEFAULT_MAX_TOKEN))
  .setDefaultTopk(safeConfigValue(values, ConfigKeys.DEFAULT_TOPK, ValueType.INT, DEFAULT_TOPK))
  .setDefaultTopp(safeConfigValue(values, ConfigKeys.DEFAULT_TOPP, ValueType.FLOAT, DEFAULT_TOPP))
  .setDefaultTemperature(safeConfigValue(values, ConfigKeys.DEFAULT_TEMPERATURE, ValueType.FLOAT, DEFAULT_TEMPERATURE))
  .setSupportImage(values[ConfigKeys.SUPPORT_IMAGE.id] == true)
  .setSupportAudio(values[ConfigKeys.SUPPORT_AUDIO.id] == true)
  .setSupportThinking(values[ConfigKeys.SUPPORT_THINKING.id] == true)
  .setSupportTools(values[ConfigKeys.SUPPORT_TOOLS.id] == true)
  .setSupportSpeculativeDecoding(values[ConfigKeys.SUPPORT_SPECULATIVE_DECODING.id] == true)
  .build()
