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

import android.os.SystemClock
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.TRANSCRIPTIONS_PATH
import com.ollitert.llm.server.runtime.ModelClosedException
import com.ollitert.llm.server.runtime.speech.SpeechToTextInstance
import com.ollitert.llm.server.service.http.HttpResponse
import com.ollitert.llm.server.service.http.NonChatRequestRunner
import com.ollitert.llm.server.service.http.httpBadRequest
import kotlin.math.roundToLong

/** Handles POST /v1/audio/transcriptions with a speech-to-text model. It finds the language itself and takes no prompt. */
internal class SpeechToTextHandler(private val runner: NonChatRequestRunner) {
  suspend fun handle(
    file: ByteArray?,
    fields: Map<String, String>,
    captureBody: (String) -> Unit,
    logId: String,
  ): HttpResponse {
    val requestId = runner.nextRequestId()
    val request = try {
      TranscriptionRequest.of(file, fields)
    } catch (e: InvalidTranscriptionException) {
      return e.response
    }
    captureBody(request.describe())
    // Without the name of the model, because clients send names of OpenAI models such as "whisper-1".
    return runner.run(ModelType.SPEECH_TO_TEXT, TRANSCRIPTIONS_PATH, logId, requestId, null, "audioBytes=${request.file.size}") { model, timeoutMs ->
      val instance = model.instance as? SpeechToTextInstance ?: throw ModelClosedException()
      val recording = AudioFileRecording(request.file)
      val startMs = SystemClock.elapsedRealtime()
      val text = try {
        instance.transcribe(recording, timeoutMs)
      } catch (e: UnreadableAudioException) {
        return@run httpBadRequest(e.message.orEmpty(), e)
      }
      ServerMetrics.recordSpeechRequest(
        ModelType.SPEECH_TO_TEXT, (recording.durationSeconds * 1000).roundToLong(), SystemClock.elapsedRealtime() - startMs,
      )
      request.render(text, recording.durationSeconds)
    }
  }
}
