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
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.ui.modelmanager.ModelCardState
import com.ollitert.llm.server.ui.modelmanager.Neighbors
import com.ollitert.llm.server.ui.modelmanager.RunningModels
import com.ollitert.llm.server.ui.modelmanager.components.ModelRunButton
import com.ollitert.llm.server.ui.modelmanager.components.rememberStartRamCheck
import com.ollitert.llm.server.ui.modelmanager.modelCardState
import com.ollitert.llm.server.ui.modelmanager.neighborsAfterStart

/** What the play buttons of a list of voices show and do. */
internal class VoicePreviewControls(val preview: VoicePreview, val play: (Voice) -> Unit, val stop: () -> Unit)

/**
 * Plays samples of the voices of [model] while the settings are open. If the server runs another model,
 * this asks how to load it.
 *
 * @param speed the speed in the settings, also if it is not saved yet
 * @param onAdd loads a model next to the main model
 * @param onSwitch loads a model instead of the main model
 */
@Composable
internal fun rememberVoicePreviewControls(
  model: Model,
  speed: Float,
  running: RunningModels,
  findModel: (name: String) -> Model?,
  onAdd: (Model) -> Unit,
  onSwitch: (Model) -> Unit,
  viewModel: VoicePreviewViewModel = hiltViewModel(),
): VoicePreviewControls {
  val context = LocalContext.current
  val activity = LocalActivity.current
  val preview by viewModel.preview.collectAsStateWithLifecycle()
  val withEnoughRam = rememberStartRamCheck(model, findModel)
  // The voice that waits for an answer of the user.
  var waitingVoiceId by rememberSaveable { mutableStateOf<String?>(null) }

  val currentRunning by rememberUpdatedState(running)
  fun showPleaseWait() = Toast.makeText(context, R.string.label_please_wait_model_loading, Toast.LENGTH_SHORT).show()

  LaunchedEffect(viewModel) {
    viewModel.errors.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
  }
  // A rotation continues the sound.
  fun closeUnlessRotating() {
    if (activity?.isChangingConfigurations != true) viewModel.close()
  }
  LifecycleEventEffect(Lifecycle.Event.ON_STOP) { closeUnlessRotating() }
  DisposableEffect(viewModel) { onDispose { closeUnlessRotating() } }

  val state = modelCardState(model, running)
  val waitingVoice = model.voices.find { it.id == waitingVoiceId }
  if (waitingVoice != null) {
    fun load(add: Boolean) {
      waitingVoiceId = null
      withEnoughRam(neighborsAfterStart(model, running, add)) {
        if (add || state is ModelCardState.ReplaceSecond) onAdd(model) else onSwitch(model)
        viewModel.play(model, waitingVoice, speed, usesServer = true)
      }
    }
    fun shownName(name: String) = findModel(name)?.shownName ?: name
    VoiceLoadDialog(
      modelName = model.shownName,
      replacedName = (if (state is ModelCardState.ReplaceSecond) state.stops else running.mainName.orEmpty()).let(::shownName),
      keptName = (state as? ModelCardState.ReplaceSecond)?.let { running.mainName }?.let(::shownName),
      canAdd = state is ModelCardState.SwitchOrAdd,
      onLoad = ::load,
      onDismiss = { waitingVoiceId = null },
    )
    // Another client or screen can change the server while the question is open.
    if (!state.needsQuestion(running)) LaunchedEffect(Unit) { waitingVoiceId = null }
  }

  return VoicePreviewControls(
    preview = preview,
    play = { voice ->
      val isLoadingThis = state == ModelCardState.Loading || state == ModelCardState.LoadingSecondary
      when {
        isLoadingThis || state is ModelCardState.StopServer || state is ModelCardState.StopSecondary ->
          viewModel.play(model, voice, speed, usesServer = true)
        running.isLoading -> showPleaseWait()
        state.needsQuestion(running) -> waitingVoiceId = voice.id
        // The samples replace no model. Secondary models keep running after the main model has failed.
        else -> withEnoughRam(Neighbors(running.secondary.activeNames)) {
          // The server can start while a question is open.
          if (currentRunning.isServerActive) showPleaseWait() else viewModel.play(model, voice, speed, usesServer = false)
        }
      }
    },
    stop = viewModel::stop,
  )
}

/** Without a running main model, the model can load only for the samples. */
private fun ModelCardState.needsQuestion(running: RunningModels) =
  this is ModelCardState.SwitchOrAdd || this is ModelCardState.ReplaceSecond ||
    (this == ModelCardState.Start && running.status == ServerStatus.RUNNING)

private val Model.shownName get() = displayName.ifEmpty { name }

/**
 * @param replacedName the model that a switch stops
 * @param keptName a model that keeps running after a switch
 * @param canAdd false if another text-to-speech model runs, because the server runs only one of each type
 */
@Composable
private fun VoiceLoadDialog(
  modelName: String,
  replacedName: String,
  keptName: String?,
  canAdd: Boolean,
  onLoad: (add: Boolean) -> Unit,
  onDismiss: () -> Unit,
) {
  Dialog(onDismissRequest = onDismiss) {
    Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Text(stringResource(R.string.voice_load_title, modelName), style = MaterialTheme.typography.titleLarge)
        if (canAdd) LoadChoice(
          textRes = R.string.button_add_secondary_model,
          icon = Icons.Rounded.Add,
          explanation = stringResource(R.string.model_hint_keeps_running, replacedName),
          containerColor = MaterialTheme.colorScheme.primary,
          contentColor = MaterialTheme.colorScheme.onPrimary,
          onClick = { onLoad(true) },
        ) else Text(
          stringResource(R.string.voice_load_only_one),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LoadChoice(
          textRes = R.string.button_switch_model,
          icon = Icons.Rounded.SwapHoriz,
          explanation = if (keptName == null) stringResource(R.string.voice_load_switch, replacedName, modelName)
            else stringResource(R.string.voice_load_replace, replacedName, keptName),
          containerColor = if (canAdd) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primary,
          contentColor = if (canAdd) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onPrimary,
          onClick = { onLoad(false) },
        )
        Button(
          onClick = onDismiss,
          modifier = Modifier.fillMaxWidth(),
          colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
          ),
        ) { Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium) }
      }
    }
  }
}

@Composable
private fun LoadChoice(
  textRes: Int,
  icon: ImageVector,
  explanation: String,
  containerColor: Color,
  contentColor: Color,
  onClick: () -> Unit,
) = Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
  ModelRunButton(textRes, icon, containerColor, contentColor, onClick, Modifier.fillMaxWidth())
  Text(
    explanation,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign = TextAlign.Center,
    modifier = Modifier.fillMaxWidth(),
  )
}
