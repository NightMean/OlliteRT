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

package com.ollitert.llm.server.runtime.speech

import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriber
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriberResult
import com.ollitert.llm.server.runtime.ModelTurns
import com.ollitert.llm.server.runtime.NonChatModelInstance

/** The rate of the audio that a [SpeechTranscriber] gets. Speech models work with this rate. */
internal const val SPEECH_INPUT_RATE_HZ = 16_000

/** Mono audio with [SPEECH_INPUT_RATE_HZ], from -1 to 1. */
internal fun interface SpeechRecording {
  /** Gives the audio in parts of any size until [onSamples] returns false. */
  fun read(onSamples: (FloatArray) -> Boolean)
}

/** Writes down speech. */
internal fun interface SpeechTranscriber : AutoCloseable {
  /** @param samples a complete recording for the runtime. It does not know the audio before. */
  fun transcribe(samples: FloatArray): String

  override fun close() = Unit
}

internal class MediaPipeTranscriber(private val task: AudioTranscriber) : SpeechTranscriber {
  override fun transcribe(samples: FloatArray): String {
    val texts = mutableListOf<String>()
    try {
      texts += finalText(task.transcribe(samples, false))
    } finally {
      // Also after an error. Otherwise the next audio would continue this one.
      texts += finalText(task.finishStream())
    }
    return joinTexts(texts)
  }

  override fun close() = task.close()

  private fun finalText(result: AudioTranscriberResult): String = joinTexts(result.segments().filter { it.isFinal }.map { it.transcript() })
}

/** A loaded speech-to-text model. */
internal class SpeechToTextInstance(private val transcriber: SpeechTranscriber) : NonChatModelInstance {
  private val turns = ModelTurns("speech-to-text", transcriber::close)

  /** @param timeoutMs how long the model can work without progress */
  suspend fun transcribe(recording: SpeechRecording, timeoutMs: Long): String =
    turns.take(timeoutMs, stopWaitMs = STOP_WAIT_MS) { isStopped ->
      val texts = mutableListOf<String>()
      val pieces = SpeechPieces { piece ->
        var text = transcriber.transcribe(piece.withQuietEnd())
        if (text.isBlank() && piece.canHaveSpeech && !isStopped()) text = transcriber.transcribe(piece.moved())
        texts += text
      }
      recording.read { samples ->
        pieces.add(samples, isStopped)
        !isStopped()
      }
      if (!isStopped()) pieces.finish()
      joinTexts(texts)
    }

  override fun close() = turns.close()

  private companion object {
    const val STOP_WAIT_MS = 5_000L
  }
}

private fun joinTexts(texts: List<String>): String = texts.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
