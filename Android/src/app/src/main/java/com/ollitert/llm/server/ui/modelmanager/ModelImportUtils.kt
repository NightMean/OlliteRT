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

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.isPixel10
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.allowlist.readModelFileTarget
import com.ollitert.llm.server.ui.common.npuLabelResId
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.prefs.Config
import com.ollitert.llm.server.data.prefs.ConfigKey
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.DEFAULT_MAX_TOKEN
import com.ollitert.llm.server.data.prefs.DEFAULT_TEMPERATURE
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPK
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPP
import com.ollitert.llm.server.data.prefs.EditableTextConfig
import com.ollitert.llm.server.data.prefs.LabelConfig
import com.ollitert.llm.server.data.prefs.MAX_MAX_TOKENS
import com.ollitert.llm.server.data.prefs.MAX_TEMPERATURE
import com.ollitert.llm.server.data.prefs.MAX_TOPK
import com.ollitert.llm.server.data.prefs.MAX_TOPP
import com.ollitert.llm.server.data.prefs.MIN_MAX_TOKENS
import com.ollitert.llm.server.data.prefs.MIN_TEMPERATURE
import com.ollitert.llm.server.data.prefs.MIN_TOPK
import com.ollitert.llm.server.data.prefs.MIN_TOPP
import com.ollitert.llm.server.data.prefs.NumberSliderConfig
import com.ollitert.llm.server.data.prefs.SegmentedButtonConfig
import com.ollitert.llm.server.data.prefs.ValueType
import com.ollitert.llm.server.data.prefs.convertValueToTargetType
import java.io.FileInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "OlliteRT.ModelImport"

internal inline fun <reified T> safeConfigValue(
  values: Map<String, Any>,
  key: ConfigKey,
  valueType: ValueType,
  default: T,
): T {
  val raw = values[key.id] ?: return default
  val converted = convertValueToTargetType(raw, valueType)
  return converted as? T ?: default
}

internal val SUPPORTED_ACCELERATORS: List<Accelerator> =
  if (isPixel10()) {
    listOf(Accelerator.CPU, Accelerator.NPU)
  } else {
    listOf(Accelerator.CPU, Accelerator.GPU, Accelerator.NPU)
  }

/** Keeps the values of an open settings form when Android recreates the activity. */
internal val configValuesSaver = Saver<SnapshotStateMap<String, Any>, HashMap<String, Any>>(
  save = { HashMap(it) },
  restore = { saved -> mutableStateMapOf<String, Any>().apply { putAll(saved) } },
)

/** Why a model cannot have this name, or null. The name goes without its file extension. */
internal fun modelNameError(name: String): Int? = when {
  name.isBlank() -> R.string.error_model_name_empty
  // "." and ".." are folders for the file system, and other names of only periods say nothing.
  name.all { it == '.' } -> R.string.error_model_name_only_periods
  else -> null
}

/** Reads a file on this phone, or returns null if it cannot be checked. */
internal suspend fun checkLocalModelFile(open: () -> FileInputStream?): ModelFileTarget? = withContext(Dispatchers.IO) {
  try {
    open()?.use { readModelFileTarget(it.channel) }
  } catch (e: Exception) {
    if (e is CancellationException) throw e
    // Some file providers do not allow reads at a position. The user can still enter the settings.
    Log.w(TAG, "Could not check the model file: ${e.javaClass.simpleName}")
    null
  }
}

/** The context size that is compiled into an NPU file, or null if the user can choose it. */
internal val ModelFileTarget?.fixedContextTokens: Int?
  get() = (this as? ModelFileTarget.Compiled)?.contextTokens

/** The context size that the author of a GPU / CPU file chose as its default, or null if not known. */
internal val ModelFileTarget?.suggestedContextTokens: Int?
  get() = (this as? ModelFileTarget.Portable)?.suggestedContextTokens

/**
 * The largest suggested context size that an import starts with. Some files suggest 262,144 tokens,
 * which needs more memory than a phone has. LiteRT-LM falls back to the same size on the GPU.
 */
internal const val MAX_INITIAL_CONTEXT_TOKENS = 4096

/** The import settings that are known from the contents of the file. */
internal val ModelFileTarget?.importDefaults: Map<ConfigKey, Any>
  get() = when (this) {
    // Compiled NPU code cannot run on another accelerator.
    is ModelFileTarget.Compiled -> mapOf(ConfigKeys.COMPATIBLE_ACCELERATORS to Accelerator.NPU.label)
    is ModelFileTarget.Portable -> suggestedContextTokens
      ?.let { mapOf(ConfigKeys.DEFAULT_MAX_TOKENS to minOf(it, MAX_INITIAL_CONTEXT_TOKENS).toFloat()) }.orEmpty()
    ModelFileTarget.Unknown, null -> emptyMap()
  }

/**
 * Builds the import config list with the file extension passed to the editable name field,
 * so the extension is shown as a read-only suffix next to the text input.
 */
internal fun buildImportConfigsLlm(
  context: Context,
  fileExtension: String,
  canChangeMaxTokens: Boolean = true,
  usesSampling: Boolean = true,
  canChangeAccelerator: Boolean = true,
): List<Config> =
  listOf(
    EditableTextConfig(key = ConfigKeys.NAME, suffix = fileExtension),
    LabelConfig(key = ConfigKeys.MODEL_TYPE),
    NumberSliderConfig(
      key = ConfigKeys.DEFAULT_MAX_TOKENS,
      sliderMin = MIN_MAX_TOKENS.toFloat(),
      sliderMax = MAX_MAX_TOKENS.toFloat(),
      defaultValue = DEFAULT_MAX_TOKEN.toFloat(),
      valueType = ValueType.INT,
      allowAboveMax = true,
    ).apply { enabled = canChangeMaxTokens },
    NumberSliderConfig(
      key = ConfigKeys.DEFAULT_TOPK,
      sliderMin = MIN_TOPK.toFloat(),
      sliderMax = MAX_TOPK.toFloat(),
      defaultValue = DEFAULT_TOPK.toFloat(),
      valueType = ValueType.INT,
    ).apply { enabled = usesSampling },
    NumberSliderConfig(
      key = ConfigKeys.DEFAULT_TOPP,
      sliderMin = MIN_TOPP,
      sliderMax = MAX_TOPP,
      defaultValue = DEFAULT_TOPP,
      valueType = ValueType.FLOAT,
    ).apply { enabled = usesSampling },
    NumberSliderConfig(
      key = ConfigKeys.DEFAULT_TEMPERATURE,
      sliderMin = MIN_TEMPERATURE,
      sliderMax = MAX_TEMPERATURE,
      defaultValue = DEFAULT_TEMPERATURE,
      valueType = ValueType.FLOAT,
    ).apply { enabled = usesSampling },
    SegmentedButtonConfig(
      key = ConfigKeys.COMPATIBLE_ACCELERATORS,
      defaultValue = SUPPORTED_ACCELERATORS[0].label,
      options = SUPPORTED_ACCELERATORS.map { it.label },
      allowMultiple = true,
      description = if (canChangeAccelerator) context.getString(R.string.import_compatible_accelerators_description)
        else context.getString(R.string.import_npu_only_description, context.getString(npuLabelResId)),
    ).apply { enabled = canChangeAccelerator },
  )

@Composable
internal fun CompactToggle(
  label: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  Row(
    modifier = modifier,
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
    Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
  }
}
