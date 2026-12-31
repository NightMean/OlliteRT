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

import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.runtime.ModelTurns
import com.ollitert.llm.server.runtime.NonChatModelInstance
import kotlin.math.roundToInt

/** Mono audio with 16 bits. In [parts], because a long text gives many samples. */
internal class SpeechAudio(val parts: List<ShortArray>, val sampleRateHz: Int) {
  val durationSeconds: Double get() = parts.sumOf { it.size }.toDouble() / sampleRateHz

  /** Some GPUs return only zeros. But a text can also have no sound, such as "...". */
  val isSilent: Boolean get() = parts.all { part -> part.all { it == 0.toShort() } }
}

/** @param samples from -1 to 1 */
internal fun toPcm16(samples: FloatArray): ShortArray = ShortArray(samples.size) {
  // Some GPUs return invalid numbers.
  check(samples[it].isFinite()) { "The model returned no usable audio" }
  (samples[it].coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt().toShort()
}

/** The audio needs up to 90 MB of the memory of the app, which has 256 MB on many phones. */
private const val MAX_AUDIO_SECONDS = 15 * 60

internal class SpeechTooLongException :
  IllegalArgumentException("The speech is longer than ${MAX_AUDIO_SECONDS / 60} minutes. Send a shorter text")

/** Speaks with one fixed speed. */
internal interface SpeechSynthesizer : AutoCloseable {
  val voices: List<Voice>

  /** Returns only a part of the audio if [isStopped] becomes true. */
  fun speak(text: String, voiceId: String?, isStopped: () -> Boolean): SpeechAudio
}

internal class MediaPipeSynthesizer(private val task: TextToSpeech) : SpeechSynthesizer {
  override val voices: List<Voice> = try {
    task.listVoices().map { Voice(it.voiceId, it.locale) }
  } catch (e: Exception) {
    task.close()
    throw e
  }

  override fun speak(text: String, voiceId: String?, isStopped: () -> Boolean): SpeechAudio {
    val parts = mutableListOf<ShortArray>()
    var rate = DEFAULT_RATE_HZ
    var seconds = 0.0
    // Far more than the slowest speech. A model with a defect can speak without end.
    val maxSeconds = MIN_AUDIO_LIMIT_SECONDS + text.length
    task.openStream(text, SynthesisOptions(voiceId), true).use { stream ->
      while (!isStopped()) {
        val part = stream.readNext() ?: break
        parts += toPcm16(part.samples)
        rate = part.sampleRateHz
        seconds += part.samples.size.toDouble() / rate
        check(seconds <= maxSeconds) { "The model does not stop speaking" }
        if (seconds > MAX_AUDIO_SECONDS) throw SpeechTooLongException()
      }
    }
    return SpeechAudio(parts, rate)
  }

  override fun close() = task.close()

  private companion object {
    /** For a text without any sound. */
    const val DEFAULT_RATE_HZ = 24_000
    const val MIN_AUDIO_LIMIT_SECONDS = 60
  }
}

/**
 * A loaded text-to-speech model.
 *
 * @param firstVoice the voice that [first] already used
 * @param open creates the engine again. The runtime can change the speed only in this way.
 */
internal class TextToSpeechInstance(
  first: SpeechSynthesizer,
  private var speed: Float,
  firstVoice: String?,
  private val open: (speed: Float) -> SpeechSynthesizer,
) : NonChatModelInstance {
  /** Null after a failed [open]. The next request then tries it again. */
  private var synthesizer: SpeechSynthesizer? = first
  private val usedVoices = mutableSetOf(firstVoice)
  private val turns = ModelTurns("text-to-speech") { synthesizer?.close() }

  val voices: List<Voice> = first.voices

  /** @param timeoutMs how long the model can work without progress */
  suspend fun speak(text: String, voiceId: String?, speed: Float, timeoutMs: Long): SpeechAudio =
    turns.take(timeoutMs, stopWaitMs = STOP_WAIT_MS) { isStopped ->
      val hasRoom = (usedVoices + voiceId).let { it.size <= MAX_USED_VOICES && it.languages.size <= MAX_USED_LANGUAGES }
      val current = synthesizer?.takeIf { speed == this.speed && hasRoom }
      turns.isLoading = current == null || (usedVoices + voiceId).languages != usedVoices.languages
      val speaker = current ?: reopen(speed)
      usedVoices += voiceId
      speaker.speak(text, voiceId, isStopped)
    }

  /** American and British English are one language here, because the weights of a model are too. */
  private val Set<String?>.languages: Set<String>
    get() = mapTo(mutableSetOf()) { id -> voices.firstOrNull { it.id == id }?.language.orEmpty().substringBefore('-') }

  private fun reopen(speed: Float): SpeechSynthesizer {
    synthesizer?.close()
    synthesizer = null
    usedVoices.clear()
    return open(speed).also {
      synthesizer = it
      this.speed = speed
    }
  }

  override fun close() = turns.close()

  private companion object {
    const val STOP_WAIT_MS = 5_000L

    /** The runtime keeps up to 20 MB for each voice that it used, and Kokoro has 54 voices. */
    const val MAX_USED_VOICES = 8

    /** PocketTTS loads own weights for each language. They need about 400 MB, and the runtime keeps them. */
    const val MAX_USED_LANGUAGES = 2
  }
}
