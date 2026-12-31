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
import com.ollitert.llm.server.data.allowlist.ModelDefaults
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.allowlist.accelerators
import com.ollitert.llm.server.data.allowlist.embedding
import com.ollitert.llm.server.data.allowlist.type
import com.ollitert.llm.server.data.allowlist.voices
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.DEFAULT_SPEECH_SPEED
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.SPEECH_ACCELERATORS
import com.ollitert.llm.server.data.model.isSpeech
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.proto.LlmConfig
import com.ollitert.llm.server.ui.common.ConfigEditorsPanel
import com.ollitert.llm.server.ui.common.NumberInputState

private val namePattern = Regex("^[a-zA-Z0-9._-]+$")

/** Edits import defaults. The caller owns persistence and the meaning of a rename. */
@Composable
internal fun EditModelDefaultsDialog(
  initialName: String,
  fileExtension: String,
  initialDefaults: ModelDefaults,
  isCurrentlyActive: Boolean,
  onDismiss: () -> Unit,
  onSave: (String, ModelDefaults, (Int?) -> Unit) -> Unit,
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
  val embedding = initialDefaults as? ModelDefaults.Embedding
  val embeddingSizes = embedding?.fileSizes(target?.embedding) ?: EmbeddingSizes()
  var embeddingForm by rememberSaveable(initialDefaults, target, stateSaver = EmbeddingForm.Saver) {
    mutableStateOf(embedding?.let { EmbeddingForm.of(it.config, embeddingSizes) } ?: EmbeddingForm())
  }
  val textToSpeech = (initialDefaults as? ModelDefaults.TextToSpeech)?.config
  val voices = target?.voices.orEmpty().ifEmpty { textToSpeech?.voices.orEmpty() }
  val type = initialDefaults.type
  val initialConfig = (initialDefaults as? ModelDefaults.Chat)?.config
    ?: LlmConfig.newBuilder().addAllCompatibleAccelerators(initialDefaults.accelerators).build()
  val values = rememberSaveable(initialDefaults, target, saver = configValuesSaver) {
    mutableStateMapOf<String, Any>().apply {
      for (config in buildImportConfigsLlm(context, fileExtension)) {
        if (config.key != ConfigKeys.NAME) put(config.key.id, config.defaultValue)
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
      if (textToSpeech != null) {
        put(ConfigKeys.VOICE.id, textToSpeech.defaultVoice)
        put(ConfigKeys.SPEED.id, textToSpeech.defaultSpeed.takeIf { it > 0 } ?: DEFAULT_SPEECH_SPEED)
      }
      if (initialConfig.compatibleAcceleratorsList.isNotEmpty()) {
        put(ConfigKeys.COMPATIBLE_ACCELERATORS.id, initialConfig.compatibleAcceleratorsList.joinToString(","))
      }
      if (target is ModelFileTarget.NpuOnly) put(ConfigKeys.COMPATIBLE_ACCELERATORS.id, Accelerator.NPU.label)
    }
  }

  val npuOnly = selectsOnlyNpu(values)
  val editConfigs = remember(context, fileExtension, target, npuOnly, type) {
    buildImportConfigsLlm(
      context, fileExtension,
      canChangeMaxTokens = fixedContextTokens == null,
      usesSampling = !npuOnly,
      canChangeAccelerator = target !is ModelFileTarget.NpuOnly,
      accelerators = SUPPORTED_ACCELERATORS.filter { !type.isSpeech || it in SPEECH_ACCELERATORS },
    ).filter { it.key != ConfigKeys.NAME }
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
          if (type != ModelType.CHAT) {
            if (type == ModelType.EMBEDDING) {
              EmbeddingDefaultsFields(embeddingForm, embeddingSizes, onChange = { embeddingForm = it }, enabled = !isSaving)
            }
            if (type == ModelType.TEXT_TO_SPEECH) TextToSpeechDefaultsFields(voices, values, numberInput, enabled = !isSaving)
            ConfigEditorsPanel(
              configs = editConfigs.filter { it.key == ConfigKeys.COMPATIBLE_ACCELERATORS }, values = values, numberInput = numberInput,
            )
          } else {
            NpuSettingsNote(fixedContextTokens, usesSampling = !npuOnly)
            ConfigEditorsPanel(configs = editConfigs, values = values, numberInput = numberInput)
            CapabilityToggles(values, enabled = !isSaving)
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
              val defaults = modelDefaultsFrom(type, values, embeddingForm, embeddingSizes, voices) ?: return@Button
              isSaving = true
              saveError = null
              onSave(name, defaults) { error ->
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
