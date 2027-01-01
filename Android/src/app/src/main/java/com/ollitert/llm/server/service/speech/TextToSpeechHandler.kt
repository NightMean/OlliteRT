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

package com.ollitert.llm.server.service.speech

import com.ollitert.llm.server.service.http.httpServiceUnavailable
import com.ollitert.llm.server.common.SecondaryModelState
import android.os.SystemClock
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.DEFAULT_SPEECH_SPEED
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.SPEECH_PATH
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.defaultVoiceOf
import com.ollitert.llm.server.data.model.isFemale
import com.ollitert.llm.server.data.model.name
import com.ollitert.llm.server.data.prefs.configSpeed
import com.ollitert.llm.server.data.prefs.configVoice
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.ModelClosedException
import com.ollitert.llm.server.runtime.speech.SpeechAudio
import com.ollitert.llm.server.runtime.speech.SpeechTooLongException
import com.ollitert.llm.server.runtime.speech.TextToSpeechInstance
import com.ollitert.llm.server.service.http.HttpResponse
import com.ollitert.llm.server.service.http.InvalidRequestException
import com.ollitert.llm.server.service.http.NonChatRequestRunner
import com.ollitert.llm.server.service.http.httpBadRequest
import com.ollitert.llm.server.service.http.httpOkJson
import com.ollitert.llm.server.service.http.toHttpResponse
import com.ollitert.llm.server.service.inference.noModelError
import com.ollitert.llm.server.diagnostics.Log
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale
import kotlin.math.roundToLong

private const val TAG = "OlliteRT.TextToSpeech"

/** 0.1 s for a text with nothing to say. The voices make a strange sound then, and a client can refuse a file without audio. */
private val SILENCE = SpeechAudio(listOf(ShortArray(2_400)), sampleRateHz = 24_000)

/** Handles POST /v1/audio/speech in the format of the OpenAI API, and the list of voices for it. */
internal class TextToSpeechHandler(
  private val json: Json,
  private val runner: NonChatRequestRunner,
  /** The text-to-speech model that would answer a request now, also if it must load again first. */
  private val currentModel: () -> Model?,
) {
  suspend fun handle(
    body: String,
    captureBody: (String) -> Unit,
    captureResponse: (String) -> Unit,
    logId: String,
  ): HttpResponse {
    val requestId = runner.nextRequestId()
    captureBody(body)
    val request = try {
      parseSpeechRequest(json, body)
    } catch (e: SerializationException) {
      return httpBadRequest("Invalid JSON: ${e.message}", e)
    } catch (e: InvalidRequestException) {
      return httpBadRequest(e.message.orEmpty(), e)
    }
    var summary = ""
    // Without the name of the model, because clients send names of OpenAI models such as "tts-1".
    val response = runner.run(ModelType.TEXT_TO_SPEECH, SPEECH_PATH, logId, requestId, null, "chars=${request.text.length}") { model, timeoutMs ->
      val instance = model.instance as? TextToSpeechInstance ?: throw ModelClosedException()
      val voice = voiceFor(request.voice, instance.voices, model)
      val speed = request.speed ?: model.configValues.configSpeed() ?: DEFAULT_SPEECH_SPEED
      val startMs = SystemClock.elapsedRealtime()
      val audio = try {
        if (request.text.isEmpty()) SILENCE else instance.speak(request.text, voice.takeIf { it.isNotEmpty() }, speed, timeoutMs)
      } catch (e: SpeechTooLongException) {
        return@run httpBadRequest(e.message.orEmpty(), e)
      }
      val durationMs = SystemClock.elapsedRealtime() - startMs
      if (audio.isSilent && audio !== SILENCE) Log.w(TAG, "'${model.name}' gave only silence on ${model.loadedAccelerator}")
      val answer = if (request.isPcm) HttpResponse.Binary(200, "audio/pcm", encodePcm16(audio.parts))
        else HttpResponse.Binary(200, "audio/wav", encodeWav(audio.parts, audio.sampleRateHz))
      summary = String.format(
        Locale.US, "[%s, %.1f s, %d kB, voice %s, speed %s]",
        answer.contentType, audio.durationSeconds, answer.bytes.size / 1000, voice.ifEmpty { "default" }, speed,
      )
      ServerMetrics.recordSpeechRequest(ModelType.TEXT_TO_SPEECH, (audio.durationSeconds * 1000).roundToLong(), durationMs)
      answer
    }
    if (response.statusCode in 200..299) captureResponse(summary)
    return response
  }

  /** Handles GET /v1/audio/voices, which Open WebUI uses. The OpenAI API has no list of voices. */
  fun listVoices(logId: String): HttpResponse {
    val model = currentModel() ?: run {
      if (ServerMetrics.status.value == ServerStatus.LOADING ||
        ServerMetrics.secondaryModels.value[ModelType.TEXT_TO_SPEECH] != SecondaryModelState.None
      ) return httpServiceUnavailable("The text-to-speech model is not loaded yet. Retry later.")
      return noModelError(ModelType.TEXT_TO_SPEECH).toHttpResponse()
    }
    val voices = (model.instance as? TextToSpeechInstance)?.voices ?: model.idleVoices ?: model.voices
    val list = buildJsonObject {
      putJsonArray("voices") {
        for (voice in voices) addJsonObject {
          put("id", voice.id)
          put("name", describe(voice))
          if (voice.language.isNotEmpty()) put("language", voice.language)
        }
      }
    }
    RequestLogStore.update(logId) { it.copy(modelName = model.name) }
    return httpOkJson(list.toString())
  }

  /** With the language, because two languages can have voices with the same name. */
  private fun describe(voice: Voice): String {
    val gender = voice.isFemale?.let { if (it) "female" else "male" }
    val details = listOfNotNull(voice.language.takeIf { it.isNotEmpty() }, gender)
    return if (details.isEmpty()) voice.name else "${voice.name} (${details.joinToString()})"
  }

  /** The API needs a voice in each request, so a client that knows only OpenAI sends one of its names. */
  private fun voiceFor(requested: String?, voices: List<Voice>, model: Model): String =
    voices.firstOrNull { it.id.equals(requested, ignoreCase = true) }?.id
      ?: defaultVoiceOf(voices, model.configValues.configVoice())
}
