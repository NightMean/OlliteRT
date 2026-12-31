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

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.DEFAULT_SPEECH_SPEED
import com.ollitert.llm.server.data.model.MAX_SPEECH_SPEED
import com.ollitert.llm.server.data.model.MIN_SPEECH_SPEED
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.defaultVoiceOf
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.configSpeed
import com.ollitert.llm.server.data.prefs.configVoice
import com.ollitert.llm.server.runtime.GpuAvailability
import com.ollitert.llm.server.ui.common.GpuUnavailableDialog
import com.ollitert.llm.server.ui.modelmanager.AcceleratorSelectionCard
import com.ollitert.llm.server.ui.modelmanager.ParameterInputBox
import com.ollitert.llm.server.ui.modelmanager.ParameterLabel
import com.ollitert.llm.server.ui.modelmanager.ReloadNote
import com.ollitert.llm.server.ui.modelmanager.ResetSettingsDialog
import com.ollitert.llm.server.ui.modelmanager.SaveSettingsButton
import com.ollitert.llm.server.ui.modelmanager.SettingsInfoBox
import com.ollitert.llm.server.ui.modelmanager.SettingsSheet
import com.ollitert.llm.server.ui.modelmanager.usableAccelerator
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import java.util.Locale
import kotlin.math.roundToInt

/** The slider moves in steps of 0.05. The text field also takes values between them. */
private const val SLIDER_STEPS_PER_UNIT = 20

/**
 * The settings of a text-to-speech model.
 *
 * @param previewControls for the given speed
 */
@Composable
internal fun TextToSpeechSettingsSheet(
  model: Model,
  previewControls: @Composable (speed: Float) -> VoicePreviewControls,
  onDismiss: () -> Unit,
  onApply: (configValues: Map<String, Any>, isReset: Boolean) -> Unit,
  onEditDefaults: (() -> Unit)?,
) {
  val context = LocalContext.current
  val configValues = model.configValues
  val accelerators = model.accelerators.ifEmpty { listOf(Accelerator.CPU) }
  val gpuAccessible = GpuAvailability.isOpenClAccessible
  var voiceId by rememberSaveable { mutableStateOf(defaultVoiceOf(model.voices, configValues.configVoice())) }
  var speed by rememberSaveable { mutableFloatStateOf(configValues.configSpeed() ?: DEFAULT_SPEECH_SPEED) }
  var isSpeedTooHigh by remember { mutableStateOf(false) }
  var showSpeedError by remember { mutableStateOf(false) }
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
    VoicePicker(
      model.voices, voiceId, onSelected = { voiceId = it },
      previewControls = previewControls(speed.coerceIn(MIN_SPEECH_SPEED, MAX_SPEECH_SPEED)),
    )
    SpeedSetting(
      speed = speed,
      onSpeedChange = {
        speed = it
        showSpeedError = false
      },
      showError = isSpeedTooHigh || showSpeedError,
      onTooHighChange = { isSpeedTooHigh = it },
    )
    SettingsInfoBox(stringResource(R.string.text_to_speech_settings_explanation))
    AcceleratorSelectionCard(
      availableAccelerators = accelerators,
      selectedAccelerator = accelerator,
      gpuAccessible = gpuAccessible,
      onSelect = { accelerator = it },
      onShowGpuInfo = { showGpuInfo = true },
    )
    if (accelerators.size > 1) ReloadNote(stringResource(R.string.reload_accelerator))
    SaveSettingsButton(
      onClick = {
        if (isSpeedTooHigh || speed !in MIN_SPEECH_SPEED..MAX_SPEECH_SPEED) {
          showSpeedError = true
          Toast.makeText(context, R.string.inference_settings_error_out_of_range, Toast.LENGTH_SHORT).show()
          return@SaveSettingsButton
        }
        onApply(
          configValues + mapOf(
            ConfigKeys.VOICE.id to voiceId,
            ConfigKeys.SPEED.id to speed,
            ConfigKeys.ACCELERATOR.id to accelerator.label,
          ),
          false,
        )
      },
    )
  }
}

/** @param onTooHighChange tells if the text field has a number above the limit. [speed] is then the last valid one. */
@Composable
private fun SpeedSetting(
  speed: Float,
  onSpeedChange: (Float) -> Unit,
  showError: Boolean,
  onTooHighChange: (Boolean) -> Unit,
) {
  val label = stringResource(R.string.speech_settings_label_speed)
  // The slider does not take the focus from the box, so the box must drop its typed text.
  val shownSpeed = String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
  var sliderMoves by remember { mutableIntStateOf(0) }
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    ParameterLabel(
      label = label,
      hint = "$MIN_SPEECH_SPEED–${MAX_SPEECH_SPEED.roundToInt()}",
      color = if (showError) MaterialTheme.colorScheme.error else OlliteRTPrimary,
      hintColor = if (showError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
      Slider(
        value = speed.coerceIn(MIN_SPEECH_SPEED, MAX_SPEECH_SPEED),
        onValueChange = {
          sliderMoves++
          onTooHighChange(false)
          onSpeedChange((it * SLIDER_STEPS_PER_UNIT).roundToInt().toFloat() / SLIDER_STEPS_PER_UNIT)
        },
        valueRange = MIN_SPEECH_SPEED..MAX_SPEECH_SPEED,
        colors = SliderDefaults.colors(thumbColor = OlliteRTPrimary, activeTrackColor = OlliteRTPrimary),
        modifier = Modifier.weight(1f).semantics {
          contentDescription = label
          // Without it, a screen reader says the position in percent.
          stateDescription = shownSpeed
        },
      )
      ParameterInputBox(
        label = label,
        value = shownSpeed,
        onValueChange = { onSpeedChange(it.toFloat()) },
        min = MIN_SPEECH_SPEED,
        max = MAX_SPEECH_SPEED,
        isFloat = true,
        keyboardType = KeyboardType.Decimal,
        modifier = Modifier.width(100.dp),
        forceError = showError,
        onErrorStateChange = onTooHighChange,
        showLabel = false,
        resetKey = sliderMoves,
      )
    }
  }
}
