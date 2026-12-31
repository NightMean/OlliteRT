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

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.recordInferenceFailure
import com.ollitert.llm.server.runtime.ModelClosedException
import com.ollitert.llm.server.runtime.NonChatModelLoader
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.runtime.speech.SpeechAudio
import com.ollitert.llm.server.runtime.speech.SpeechPlayer
import com.ollitert.llm.server.runtime.speech.TextToSpeechInstance
import com.ollitert.llm.server.service.ServerCleanupCoordinator
import com.ollitert.llm.server.service.ServerService
import com.ollitert.llm.server.service.speak
import com.ollitert.llm.server.ui.common.formatModelError
import com.ollitert.llm.server.ui.modelmanager.ModelCardState
import com.ollitert.llm.server.ui.modelmanager.RunningModels
import com.ollitert.llm.server.ui.modelmanager.modelCardState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

private const val TAG = "OlliteRT.VoicePreview"

/** A sample is one short sentence. The limit is for a runtime that hangs. */
private const val SPEAK_TIMEOUT_MS = 60_000L

/** How long the server can need until it starts to load a model. */
private const val START_TIMEOUT_MS = 10_000L

/** The voice that the user hears now or soon. */
@Immutable
internal data class VoicePreview(val voiceId: String? = null, val isPlaying: Boolean = false)

/** Speaks a sample with a voice. If no server runs, the model loads only for the samples. */
@HiltViewModel
internal class VoicePreviewViewModel @Inject constructor(@ApplicationContext private val context: Context) : ViewModel() {
  private val _preview = MutableStateFlow(VoicePreview())
  val preview: StateFlow<VoicePreview> = _preview.asStateFlow()

  private val _errors = Channel<String>(Channel.BUFFERED)
  val errors = _errors.receiveAsFlow()

  private val player = SpeechPlayer(context)
  private var job: Job? = null
  private var ownModel: OwnModel? = null

  /** Only the newest preview can change [preview]. An older one can need a moment to stop. */
  private var turn = 0

  init {
    viewModelScope.launch {
      // The server needs the memory.
      ServerMetrics.status.collect { if (ownModel != null && it.isActive) close() }
    }
  }

  /** @param usesServer if the server runs the model now, or will run it soon */
  fun play(model: Model, voice: Voice, speed: Float, usesServer: Boolean) {
    stop()
    if (player.isMuted) {
      _errors.trySend(context.getString(R.string.voice_preview_muted))
      return
    }
    val myTurn = ++turn
    _preview.value = VoicePreview(voice.id)
    job = viewModelScope.launch {
      try {
        val audio = if (usesServer) speakOnServer(model, voice, speed) else speakAlone(model, voice, speed)
        if (audio != null) playAudio(audio, model) { if (turn == myTurn) _preview.value = VoicePreview(voice.id, isPlaying = true) }
      } catch (e: CancellationException) {
        throw e
      } catch (_: ModelClosedException) {
        // The user stopped the model.
      } catch (e: Throwable) {
        // Also errors such as too little memory, which must not end the app and its server.
        val summary = "'${model.name}' could not speak a sample"
        Log.e(TAG, summary, e)
        recordInferenceFailure("voice-preview", summary, e)
        RequestLogStore.addEvent(
          "Could not play a voice", LogLevel.ERROR, model.name, EventCategory.MODEL, unsafeDetails = e.message,
        )
        _errors.send(context.getString(R.string.voice_preview_failed))
      } finally {
        if (turn == myTurn) _preview.value = VoicePreview()
      }
    }
  }

  fun stop() {
    turn++
    job?.cancel()
    job = null
    _preview.value = VoicePreview()
  }

  /** Stops the sound and frees the memory. */
  fun close() {
    stop()
    ownModel?.free()
    ownModel = null
  }

  override fun onCleared() = close()

  private suspend fun playAudio(audio: SpeechAudio, model: Model, onStart: () -> Unit) {
    if (audio.isSilent) {
      Log.w(TAG, "'${model.name}' gave only silence for a sample")
      _errors.send(context.getString(R.string.voice_preview_silent))
      return
    }
    onStart()
    if (!player.play(audio)) _errors.send(context.getString(R.string.voice_preview_sound_in_use))
  }

  /** Null if the server does not run the model. */
  private suspend fun speakOnServer(model: Model, voice: Voice, speed: Float): SpeechAudio? {
    val states = combine(
      ServerMetrics.status, ServerMetrics.activeModelName, ServerMetrics.mainModelType, ServerMetrics.secondaryModels,
    ) { status, mainName, mainType, secondary ->
      modelCardState(model, RunningModels(status, mainName, mainType, secondary = secondary))
    }
    // The start can also wait for an answer of the user.
    withTimeoutOrNull(START_TIMEOUT_MS) { states.first { it.isRunning || it.isLoading } } ?: return null
    if (!states.first { !it.isLoading }.isRunning) {
      val failed = ServerMetrics.secondaryModels.value[model.type] as? SecondaryModelState.Failed
      val error = if (failed?.modelName == model.name) failed.message else ServerMetrics.lastError.value
      // Without an error, the user stopped the load.
      if (error != null) _errors.send(formatModelError(context, error))
      return null
    }
    return ServerService.speak(model.name, voiceSample(voice.language), voice.id, speed, SPEAK_TIMEOUT_MS)
  }

  /** Null if the model cannot load. The loader writes the cause into the Logs. */
  private suspend fun speakAlone(model: Model, voice: Voice, speed: Float): SpeechAudio? {
    val own = ownModel ?: OwnModel(model).also { ownModel = it }
    val error = own.awaitLoaded()
    if (error.isNotEmpty()) {
      own.free()
      if (ownModel === own) ownModel = null
      _errors.send(formatModelError(context, error))
      return null
    }
    val instance = own.model.instance as? TextToSpeechInstance ?: throw ModelClosedException()
    return instance.speak(voiceSample(voice.language), voice.id, speed, SPEAK_TIMEOUT_MS)
  }

  /** A copy of a model, so that the server never uses it. */
  private inner class OwnModel(source: Model) {
    val model = source.copy(instance = null)
    @Volatile private var error = ""
    @Volatile private var isFreed = false

    // Before the load, because the cleanup of this model waits for its load.
    private val previousCleanup = ServerCleanupCoordinator.lastCleanup()
    private val load = viewModelScope.launch(Dispatchers.IO) {
      error = try {
        when {
          !ServerCleanupCoordinator.awaitCleanup(previousCleanup) -> context.getString(R.string.error_previous_model_still_unloading)
          isFreed -> ""
          else -> NonChatModelLoader.load(context, model)
        }
      } catch (e: Throwable) {
        Log.e(TAG, "Could not load '${model.name}' for the samples", e)
        e.message ?: context.getString(R.string.error_unknown)
      }
    }

    suspend fun awaitLoaded(): String {
      load.join()
      return error
    }

    /** Nothing can stop a load of the runtime, so this waits for its end in the background. */
    fun free() {
      isFreed = true
      ServerCleanupCoordinator.enqueueCleanup("OlliteRT-VoicePreview") {
        runBlocking { load.join() }
        ServerLlmModelHelper.safeCleanup(model)
      }
    }
  }
}

private val ServerStatus.isActive get() = this == ServerStatus.RUNNING || this == ServerStatus.LOADING
private val ModelCardState.isLoading get() = this == ModelCardState.Loading || this == ModelCardState.LoadingSecondary
private val ModelCardState.isRunning get() = this is ModelCardState.StopServer || this is ModelCardState.StopSecondary
