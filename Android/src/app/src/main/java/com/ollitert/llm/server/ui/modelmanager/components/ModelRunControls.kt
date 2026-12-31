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

package com.ollitert.llm.server.ui.modelmanager.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.ui.common.formatModelError
import com.ollitert.llm.server.ui.common.namesInText
import com.ollitert.llm.server.ui.common.npuDownloadStatus
import com.ollitert.llm.server.ui.modelmanager.ModelCardState
import com.ollitert.llm.server.ui.modelmanager.RunningModels
import com.ollitert.llm.server.ui.modelmanager.modelCardState

/** What the buttons of a model card do with a server that already runs. */
data class ModelRunActions(
  val stopServer: () -> Unit,
  /** Runs the model together with the main model. */
  val add: (Model) -> Unit,
  val stopSecondary: (ModelType) -> Unit,
)

@Composable
internal fun ModelRunButton(
  @StringRes textRes: Int,
  icon: ImageVector,
  containerColor: Color,
  contentColor: Color,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  compact: Boolean = false,
  maxFontSize: TextUnit = 16.sp,
) {
  val color = if (enabled) contentColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
  Button(
    modifier = modifier.defaultMinSize(minHeight = 42.dp),
    enabled = enabled,
    colors = ButtonDefaults.buttonColors(
      containerColor = containerColor,
      disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ),
    contentPadding = PaddingValues(horizontal = 12.dp),
    onClick = onClick,
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Icon(icon, contentDescription = null, tint = color)
      if (!compact) ModelRunButtonText(textRes, color, maxFontSize)
    }
  }
}

@Composable
internal fun ModelLoadingButton(@StringRes textRes: Int, modifier: Modifier = Modifier, compact: Boolean = false) {
  Button(
    modifier = modifier.defaultMinSize(minHeight = 42.dp),
    colors = ButtonDefaults.buttonColors(disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    contentPadding = PaddingValues(horizontal = 12.dp),
    enabled = false,
    onClick = {},
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      CircularProgressIndicator(
        modifier = Modifier.size(18.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        strokeWidth = 2.dp,
      )
      if (!compact) ModelRunButtonText(textRes, MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

@Composable
private fun ModelRunButtonText(@StringRes textRes: Int, color: Color, maxFontSize: TextUnit = 16.sp) = Text(
  stringResource(textRes),
  color = color,
  style = MaterialTheme.typography.titleMedium,
  maxLines = 1,
  autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = maxFontSize, stepSize = 1.sp),
)

/** Text below the buttons of a downloaded model: an error, a loading hint, or what a button changes. */
@Composable
internal fun ModelRunStatusText(
  model: Model,
  running: RunningModels,
  isDownloaded: Boolean,
  shownName: (String) -> String,
) {
  val failed = running.secondary[model.type] as? SecondaryModelState.Failed
  val error = when {
    running.status == ServerStatus.ERROR && running.isMain(model) -> formatModelError(LocalContext.current, running.lastError)
    failed?.modelName == model.name -> failed.message
    else -> null
  }
  val hint = when (val state = modelCardState(model, running)) {
    ModelCardState.Loading, ModelCardState.LoadingSecondary -> npuDownloadStatus() ?: stringResource(R.string.model_loading_hint)
    is ModelCardState.StopServer -> state.alsoStops.takeIf { it.isNotEmpty() }
      ?.let { stringResource(R.string.model_hint_also_stops, namesInText(it.map(shownName))) }
    is ModelCardState.StopSecondary -> state.keepsRunning?.let { stringResource(R.string.model_hint_keeps_running, shownName(it)) }
    is ModelCardState.SwitchOrAdd -> stringResource(R.string.model_hint_switch_stops, shownName(state.runs))
    is ModelCardState.ReplaceSecond -> stringResource(R.string.model_hint_switch_stops, shownName(state.stops))
    ModelCardState.Start -> null
  }.takeIf { isDownloaded || running.isInUse(model) }
  if (error != null) RunStatusLine(error, MaterialTheme.colorScheme.error, maxLines = 2)
  if (hint != null) RunStatusLine(hint, MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun RunStatusLine(text: String, color: Color, maxLines: Int = Int.MAX_VALUE) = Text(
  text = text,
  style = MaterialTheme.typography.bodySmall,
  color = color,
  textAlign = TextAlign.Center,
  maxLines = maxLines,
  modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
)

/** The text of the card, or an empty text. Most users do not know what the special types of models are for. */
@Composable
internal fun modelCardDescription(model: Model): String = when {
  !model.imported && model.info.isNotEmpty() -> model.info
  else -> when (model.type) {
    ModelType.CHAT -> ""
    ModelType.EMBEDDING -> stringResource(R.string.embedding_model_description)
    ModelType.SPEECH_TO_TEXT -> stringResource(R.string.speech_to_text_model_description)
    ModelType.TEXT_TO_SPEECH -> stringResource(R.string.text_to_speech_model_description) + (
      if (model.voices.isEmpty()) "" else " " + pluralStringResource(R.plurals.model_voice_count, model.voices.size, model.voices.size)
    )
  }
}

/** The name on the card of the model with this server name. */
internal fun List<Model>.shownName(name: String): String =
  firstOrNull { it.name == name }?.displayName.orEmpty().ifEmpty { name }
