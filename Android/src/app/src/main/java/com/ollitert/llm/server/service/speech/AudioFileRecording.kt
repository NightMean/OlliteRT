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

import com.ollitert.llm.server.runtime.speech.SPEECH_INPUT_RATE_HZ
import com.ollitert.llm.server.runtime.speech.SpeechRecording
import kotlinx.coroutines.CancellationException

/** Its text does not quote the request, so the diagnostic log can have it. */
internal class UnreadableAudioException(
  cause: Throwable? = null,
  message: String = "The audio file is damaged, or its format is not supported. Send WAV, MP3, OGG, FLAC, M4A, or WebM.",
) : IllegalArgumentException(message, cause)

/** Silence makes a very small file, so the size of the upload does not limit how long the model works. */
private const val MAX_RECORDING_HOURS = 4

/** Reads a [file] of a client in parts, because a long recording needs much more memory than its file. */
internal class AudioFileRecording(private val file: ByteArray) : SpeechRecording {
  /** The length of the audio that was read so far. */
  var durationSeconds = 0.0
    private set

  override fun read(onSamples: (FloatArray) -> Boolean) {
    var resampler: Resampler? = null
    var rate = 0
    var isStopped = false
    fun send(samples: FloatArray): Boolean {
      if (samples.isNotEmpty() && !onSamples(samples)) isStopped = true
      return !isStopped
    }

    fun convert(samples: FloatArray, rateHz: Int): Boolean {
      val current = resampler?.takeIf { rate == rateHz } ?: run {
        // Some files change their rate after the first sounds.
        resampler?.let { send(it.finish()) }
        if (rateHz !in RATES_HZ) throw UnreadableAudioException()
        rate = rateHz
        Resampler(rateHz, SPEECH_INPUT_RATE_HZ).also { resampler = it }
      }
      durationSeconds += samples.size.toDouble() / rateHz
      if (durationSeconds > MAX_RECORDING_HOURS * 3600) {
        throw UnreadableAudioException(message = "The recording is longer than $MAX_RECORDING_HOURS hours. Send it in parts.")
      }
      return send(current.process(samples))
    }

    val wav = WavAudio.of(file)
    if (wav != null) wav.readMono { convert(it, wav.rateHz) } else decode(::convert)
    // A valid header or audio track can still contain no complete frames.
    val last = resampler ?: throw UnreadableAudioException()
    if (!isStopped) send(last.finish())
  }

  private fun decode(convert: (FloatArray, Int) -> Boolean) {
    var consumerError: Throwable? = null
    val hasAudio = try {
      decodeCompressedAudio(file) { samples, rateHz ->
        try {
          convert(samples, rateHz)
        } catch (e: Throwable) {
          consumerError = e
          throw e
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // An error of the model is not an error of the file.
      if (e === consumerError || e is AudioDecoderException) throw e
      throw UnreadableAudioException(e)
    }
    if (!hasAudio) throw UnreadableAudioException()
  }
}
