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
import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MultiChoiceSegmentedButtonRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.prefs.BooleanSwitchConfig
import com.ollitert.llm.server.data.prefs.Config
import com.ollitert.llm.server.data.prefs.ConfigKey
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.EditableTextConfig
import com.ollitert.llm.server.data.prefs.LabelConfig
import com.ollitert.llm.server.data.prefs.NumberSliderConfig
import com.ollitert.llm.server.data.prefs.SegmentedButtonConfig
import com.ollitert.llm.server.data.prefs.ValueType
import java.util.Locale
import kotlin.math.nextUp

// The values are floats, which hold each whole number exactly only up to here.
private const val MAX_EXACT_NUMBER = 16_777_216f

private val NumberSliderConfig.allowedRange: ClosedFloatingPointRange<Float>
  get() = sliderMin..(if (allowAboveMax) MAX_EXACT_NUMBER else sliderMax)

/** A number field while the user types in it. */
internal data class NumberEdit(
  val text: String,
  /** The number in the text, or null if there is none. */
  val typed: Float?,
  val valueBeforeEdit: Float,
  val outOfRange: Boolean,
) {
  /** The value to keep now. Digits on the way to another number must not replace the last good value. */
  val value: Float get() = if (typed == null || outOfRange) valueBeforeEdit else typed
}

internal fun NumberSliderConfig.editNumber(text: String, valueBeforeEdit: Float): NumberEdit {
  val typed = if (valueType == ValueType.INT) {
    text.toBigIntegerOrNull()?.let { number ->
      // The nearest float of a number just above the limit is the limit itself.
      if (number > MAX_EXACT_NUMBER.toInt().toBigInteger()) maxOf(number.toFloat(), MAX_EXACT_NUMBER.nextUp()) else number.toFloat()
    }
  } else {
    // Many languages use a comma as the decimal separator.
    text.replace(',', '.').toFloatOrNull()?.takeIf { !it.isNaN() }
  }
  return NumberEdit(text, typed, valueBeforeEdit, outOfRange = typed != null && typed !in allowedRange)
}

/** Tells a form that the number in the field with the focus is not allowed, so that it is not saved. */
@Stable
class NumberInputState {
  // Only the field with the focus is edited. A slider of another field can move without taking the focus.
  private var outOfRangeField by mutableStateOf<ConfigKey?>(null)
  internal var showError by mutableStateOf(false)

  internal fun setOutOfRange(field: ConfigKey, outOfRange: Boolean) {
    if (outOfRange) outOfRangeField = field else if (outOfRangeField == field) outOfRangeField = null
  }

  /** True if the form can be saved. If not, it tells the user why. */
  fun checkRange(context: Context): Boolean {
    if (outOfRangeField == null) return true
    showError = true
    Toast.makeText(context, R.string.inference_settings_error_out_of_range, Toast.LENGTH_SHORT).show()
    return false
  }
}

/** Composable function to display a list of config editor rows. */
@Composable
fun ConfigEditorsPanel(
  configs: List<Config>,
  values: SnapshotStateMap<String, Any>,
  numberInput: NumberInputState,
  /** Why the text of a field is not valid. */
  textErrors: Map<ConfigKey, String> = emptyMap(),
) {
  for (config in configs) {
    when (config) {
      // Editable text field.
      is EditableTextConfig -> {
        EditableTextRow(config = config, values = values, error = textErrors[config.key])
      }

      // Label.
      is LabelConfig -> {
        LabelRow(config = config, values = values)
      }

      // Number slider.
      is NumberSliderConfig -> {
        NumberSliderRow(config = config, values = values, numberInput = numberInput)
      }

      // Boolean switch.
      is BooleanSwitchConfig -> {
        BooleanSwitchRow(config = config, values = values)
      }

      // Segmented button.
      is SegmentedButtonConfig -> {
        SegmentedButtonRow(config = config, values = values)
      }

      else -> {}
    }
  }
}

@Composable
fun LabelRow(config: LabelConfig, values: SnapshotStateMap<String, Any>) {
  Column(modifier = Modifier.fillMaxWidth()) {
    // Field label.
    Text(stringResource(config.key.labelResId), style = MaterialTheme.typography.titleSmall)
    // Content label.
    val label = values[config.key.id] as? String ?: ""
    Text(label, style = MaterialTheme.typography.bodyMedium)
  }
}

@Composable
fun EditableTextRow(config: EditableTextConfig, values: SnapshotStateMap<String, Any>, error: String? = null) {
  val focusManager = LocalFocusManager.current
  var isFocused by remember { mutableStateOf(false) }
  val focusRequester = remember { FocusRequester() }
  var textValue by remember {
    mutableStateOf(values[config.key.id] as? String ?: "")
  }

  Column(modifier = Modifier.fillMaxWidth()) {
    Text(stringResource(config.key.labelResId), style = MaterialTheme.typography.titleSmall)
    Spacer(modifier = Modifier.height(4.dp))
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      BasicTextField(
        value = textValue,
        modifier =
          Modifier.weight(1f).focusRequester(focusRequester).onFocusChanged {
            isFocused = it.isFocused
          },
        keyboardOptions = KeyboardOptions.Default,
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        singleLine = true,
        onValueChange = {
          textValue = it
          values[config.key.id] = it
        },
        textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
      ) { innerTextField ->
        Box(
          modifier =
            Modifier.border(
              width = if (isFocused) 2.dp else 1.dp,
              color =
                if (error != null) MaterialTheme.colorScheme.error
                else if (isFocused) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outline,
              shape = RoundedCornerShape(4.dp),
            )
        ) {
          Box(modifier = Modifier.padding(8.dp)) { innerTextField() }
        }
      }
      if (config.suffix.isNotEmpty()) {
        Spacer(modifier = Modifier.width(4.dp))
        Text(
          config.suffix,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
    if (error != null) FieldError(error)
  }
}

@Composable
private fun FieldError(text: String) {
  Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.error,
    modifier = Modifier.padding(top = 4.dp),
  )
}

fun getTextFieldDisplayValue(valueType: ValueType, value: Float): String {
  return when (valueType) {
    ValueType.FLOAT -> String.format(Locale.US, "%.2f", value)
    ValueType.INT -> "${value.toInt()}"
    else -> ""
  }
}

/**
 * Composable function to display a number slider with an associated text input field.
 *
 * This function renders a row containing a slider and a text field, both used to modify a numeric
 * value. The slider allows users to visually adjust the value within a specified range, while the
 * text field provides precise numeric input.
 */
@Composable
fun NumberSliderRow(config: NumberSliderConfig, values: SnapshotStateMap<String, Any>, numberInput: NumberInputState) {
  val focusManager = LocalFocusManager.current
  val contentAlpha = if (config.enabled) 1f else 0.38f
  val rawValue = values[config.key.id] as? Float ?: 0f
  var lastEdit by remember(values) { mutableStateOf<NumberEdit?>(null) }
  // The app can change the value during an edit. The typed text then no longer stands for it.
  fun currentEdit() = lastEdit?.takeIf { it.outOfRange || it.value == values[config.key.id] }
  val edit = currentEdit()
  // A number that is too small can still grow with the next digit, so it is an error only when the user saves.
  val showError = edit != null && edit.outOfRange &&
    (numberInput.showError || (edit.typed ?: 0f) > config.allowedRange.endInclusive)

  Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
    // Field label.
    Text(
      stringResource(config.key.labelResId),
      style = MaterialTheme.typography.titleSmall,
      color = LocalContentColor.current.copy(alpha = contentAlpha),
    )

    // Controls row.
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      var isFocused by remember { mutableStateOf(false) }
      val focusRequester = remember { FocusRequester() }

      val sliderValue = rawValue.coerceIn(config.sliderMin, config.sliderMax)

      Text(
        text = getTextFieldDisplayValue(config.valueType, config.sliderMin),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
      )

      Slider(
        modifier = Modifier.height(24.dp).weight(1f).padding(horizontal = 8.dp),
        value = sliderValue,
        enabled = config.enabled,
        valueRange = config.sliderMin..config.sliderMax,
        onValueChange = {
          values[config.key.id] = it
          lastEdit = null
          numberInput.setOutOfRange(config.key, false)
        },
      )

      Spacer(modifier = Modifier.width(8.dp))

      // A smaller text field.
      BasicTextField(
        value = edit?.text ?: getTextFieldDisplayValue(config.valueType, rawValue),
        enabled = config.enabled,
        modifier =
          Modifier.width(80.dp).focusRequester(focusRequester).onFocusChanged {
            if (isFocused && !it.isFocused) {
              val typed = lastEdit?.takeIf { edit -> edit.value == values[config.key.id] }?.typed
              // A field that is switched off has a fixed value.
              if (typed != null && config.enabled) values[config.key.id] = typed.coerceIn(config.allowedRange)
              lastEdit = null
              numberInput.setOutOfRange(config.key, false)
            }
            isFocused = it.isFocused
          },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
        singleLine = true,
        onValueChange = {
          val newEdit = config.editNumber(it, valueBeforeEdit = currentEdit()?.valueBeforeEdit ?: rawValue)
          lastEdit = newEdit
          values[config.key.id] = newEdit.value
          numberInput.setOutOfRange(config.key, newEdit.outOfRange)
          numberInput.showError = false
        },
        textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha)),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
      ) { innerTextField ->
        Box(
          modifier =
            Modifier.border(
              width = if (isFocused) 2.dp else 1.dp,
              color =
                if (showError) MaterialTheme.colorScheme.error
                else if (isFocused) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outline,
              shape = RoundedCornerShape(4.dp),
            )
        ) {
          Box(modifier = Modifier.padding(8.dp)) { innerTextField() }
        }
      }
    }

    if (showError) {
      val min = getTextFieldDisplayValue(config.valueType, config.allowedRange.start)
      FieldError(
        // Without a real maximum, the technical limit would only confuse the user.
        if (config.allowAboveMax && (edit.typed ?: 0f) < config.allowedRange.start) {
          stringResource(R.string.error_number_too_small, min)
        } else {
          val max = getTextFieldDisplayValue(config.valueType, config.allowedRange.endInclusive)
          stringResource(R.string.error_number_out_of_range, min, max)
        }
      )
    }

    if (config.key == ConfigKeys.MAX_TOKENS) {
      val sliderValue = values[config.key.id] as? Float ?: 0f
      if (sliderValue >= 10000f) {
        Text(
          text = stringResource(R.string.max_tokens_warning_message),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.error,
          modifier = Modifier.padding(top = 8.dp),
        )
      }
    }
  }
}

/**
 * Composable function to display a row with a boolean switch.
 *
 * This function renders a row containing a label and a switch, allowing users to toggle a boolean
 * value.
 */
@Composable
fun BooleanSwitchRow(config: BooleanSwitchConfig, values: SnapshotStateMap<String, Any>) {
  val switchValue = values[config.key.id] as? Boolean ?: false
  Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
    Text(
      stringResource(config.key.labelResId),
      style = MaterialTheme.typography.titleSmall,
      color = if (config.enabled) MaterialTheme.colorScheme.onSurface
        else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
    )
    config.subtitle?.let {
      Text(
        text = it,
        style = MaterialTheme.typography.bodySmall,
        color = if (config.enabled) MaterialTheme.colorScheme.onSurfaceVariant
          else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
      )
    }
    Switch(
      checked = switchValue && config.enabled,
      onCheckedChange = { values[config.key.id] = it },
      enabled = config.enabled,
    )
  }
}

/**
 * Composable function to display a row with a segmented button.
 *
 * This function renders a row containing a label and a segmented button, allowing users to select
 * one or more options from a list.
 */
@Composable
fun SegmentedButtonRow(config: SegmentedButtonConfig, values: SnapshotStateMap<String, Any>) {
  val selectedOptions = (values[config.key.id] as? String ?: "").split(",")
  val selectionStates = config.options.map { it in selectedOptions }

  Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
    Text(stringResource(config.key.labelResId), style = MaterialTheme.typography.titleSmall)
    if (config.description != null && !config.enabled) {
      // Says why the choice is locked, so it must be easy to see.
      WarningBanner(config.description, Modifier.padding(vertical = 6.dp))
    } else if (config.description != null) {
      Text(
        config.description,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    MultiChoiceSegmentedButtonRow {
      config.options.forEachIndexed { index, label ->
        SegmentedButton(
          shape = SegmentedButtonDefaults.itemShape(index = index, count = config.options.size),
          onCheckedChange = {
            var newSelectionStates = selectionStates.toMutableList()
            val selectedCount = newSelectionStates.count { it }

            // Single select.
            if (!config.allowMultiple) {
              if (!newSelectionStates[index]) {
                newSelectionStates = MutableList(config.options.size) { it == index }
              }
            }
            // Multiple select.
            else {
              if (!(selectedCount == 1 && newSelectionStates[index])) {
                newSelectionStates[index] = !newSelectionStates[index]
              }
            }

            values[config.key.id] =
              config.options
                .filterIndexed { index, _ -> newSelectionStates[index] }
                .joinToString(",")
          },
          checked = selectionStates[index],
          // A locked choice stays readable. It cannot be cleared, because one option must stay selected.
          enabled = config.enabled || selectionStates[index],
          label = { Text(acceleratorDisplayLabel(label)) },
        )
      }
    }
  }
}

