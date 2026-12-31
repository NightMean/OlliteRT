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

import java.util.Random
import kotlin.math.sqrt

/**
 * Splits a recording at quiet places into pieces for the 5-second window of the model.
 *
 * The runtime can also take a long recording as one stream. But then its windows overlap: it needs
 * about three times as long, and repeats or invents words where two windows meet.
 */
internal class SpeechPieces(private val onPiece: (SpeechPiece) -> Unit) {
  private val waiting = FloatArray(MAX_PIECE)
  private var filled = 0

  /** @param isStopped true ends the work early */
  fun add(samples: FloatArray, isStopped: () -> Boolean) {
    var used = 0
    while (used < samples.size && !isStopped()) {
      if (filled == waiting.size) sendFirst(quietPlace())
      val count = minOf(samples.size - used, waiting.size - filled)
      samples.copyInto(waiting, filled, used, used + count)
      used += count
      filled += count
    }
  }

  fun finish() {
    if (filled > 0) sendFirst(filled)
  }

  private fun sendFirst(count: Int) {
    val piece = SpeechPiece(waiting.copyOf(count))
    waiting.copyInto(waiting, 0, count, filled)
    filled -= count
    onPiece(piece)
  }

  /** The middle of the quietest place in the second half, and of the last one if several are equal. */
  private fun quietPlace(): Int {
    var best = waiting.size
    var lowest = Float.MAX_VALUE
    for (start in waiting.size / 2..waiting.size - WINDOW step WINDOW / 10) {
      val level = waiting.level(start)
      if (level <= lowest) {
        lowest = level
        best = start + WINDOW / 2
      }
    }
    return best
  }

  private companion object {
    /** 4.5 seconds, so that the silence of [SpeechPiece.withQuietEnd] also fits into the window. */
    const val MAX_PIECE = SPEECH_INPUT_RATE_HZ * 9 / 2
  }
}

/** A part of a recording that the model can hear at once. */
internal class SpeechPiece(val samples: FloatArray) {
  private val levels = (0..samples.size - WINDOW step WINDOW / 4).map(samples::level)

  /** False for silence and for even noise. */
  val canHaveSpeech: Boolean = levels.isNotEmpty() && levels.max() > maxOf(MIN_SPEECH_LEVEL, SPEECH_ABOVE_NOISE * levels.min())

  /** Without a quiet end, the model often adds a word that nobody said. With a long and almost silent one, it does too. */
  fun withQuietEnd(): FloatArray = pad(startMs = 0, endMs = 400)

  /** The model sometimes returns no text for clear speech. The same speech at another place in its window then helps. */
  fun moved(): FloatArray = pad(startMs = 200, endMs = 200)

  /** Adds the background noise of the recording, because the model scales the volume, and complete silence disturbs that. */
  private fun pad(startMs: Int, endMs: Int): FloatArray {
    val end = endOfSpeech()
    val before = startMs * SPEECH_INPUT_RATE_HZ / 1000
    val noise = Random(0)
    val level = levels.minOrNull() ?: 0f
    val padded = FloatArray(before + end + endMs * SPEECH_INPUT_RATE_HZ / 1000) { noise.nextGaussian().toFloat() * level }
    return samples.copyInto(padded, before, 0, end)
  }

  /** Only for an almost silent end, because the end of a word can be as quiet as the noise of a room. */
  private fun endOfSpeech(): Int {
    val silence = minOf(MAX_SILENCE_LEVEL, (levels.maxOrNull() ?: 0f) / LOUDEST_TO_SILENCE)
    val last = levels.indexOfLast { it > silence }
    return if (last < 0) samples.size else minOf(samples.size, last * (WINDOW / 4) + 3 * WINDOW)
  }

  private companion object {
    /** About 16 of the 32767 steps in a 16-bit recording. */
    const val MAX_SILENCE_LEVEL = 0.0005f

    /** A quiet recording has quiet words too, so its silence must be even lower. */
    const val LOUDEST_TO_SILENCE = 100f
    const val MIN_SPEECH_LEVEL = 0.002f
    const val SPEECH_ABOVE_NOISE = 4f
  }
}

/** 100 ms. */
private const val WINDOW = SPEECH_INPUT_RATE_HZ / 10

/** The root mean square of the [WINDOW] from [start]. */
private fun FloatArray.level(start: Int): Float {
  var sum = 0f
  for (i in start until start + WINDOW) sum += this[i] * this[i]
  return sqrt(sum / WINDOW)
}
