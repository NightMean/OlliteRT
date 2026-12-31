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

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/**
 * Changes the rate of audio that arrives in parts. It removes the frequencies that the new rate cannot
 * hold. Without this, they would become noise in the range of the voice.
 */
internal class Resampler(fromHz: Int, toHz: Int) {
  // The positions of the new samples between the old ones repeat after `phases` samples.
  private val divisor = gcd(fromHz, toHz)
  private val step = fromHz / divisor
  private val phases = toHz / divisor
  private val isNeeded = fromHz != toHz

  /** Below 1, the filter must also remove high frequencies. */
  private val cutoff = minOf(1.0, toHz.toDouble() / fromHz) * 0.95
  private val halfWidth = ceil(ZERO_CROSSINGS / cutoff).toInt()
  /** Exact for all usual rates. An unusual one, such as 383,999 Hz, would need 50 MB of filters. */
  private val filters = arrayOfNulls<FloatArray>(if (isNeeded) minOf(phases, MAX_FILTERS) else 0)

  /** The old samples that the filter still needs. Starts with silence before the audio. */
  private var pending = FloatArray(halfWidth)
  /** The next position in [pending], in steps of 1 / [phases]. */
  private var position = halfWidth.toLong() * phases

  fun process(samples: FloatArray): FloatArray {
    if (!isNeeded) return samples
    pending += samples
    val end = (pending.size - halfWidth).toLong() * phases
    if (position >= end) return FloatArray(0)
    val result = FloatArray(((end - position + step - 1) / step).toInt()) { index ->
      val at = position + index.toLong() * step
      // The nearest filter. After the last one comes the first one of the next sample.
      val filter = ((at % phases) * filters.size + phases / 2) / phases
      if (filter == filters.size.toLong()) filtered((at / phases).toInt() + 1, 0) else filtered((at / phases).toInt(), filter.toInt())
    }
    position += result.size.toLong() * step
    val unused = (position / phases).toInt() - halfWidth
    if (unused > 0) {
      val drop = minOf(unused, pending.size)
      pending = pending.copyOfRange(drop, pending.size)
      position -= drop.toLong() * phases
    }
    return result
  }

  /** The rest, after the last part. */
  fun finish(): FloatArray = if (isNeeded) process(FloatArray(halfWidth)) else FloatArray(0)

  private fun filtered(center: Int, index: Int): Float {
    val filter = filters[index] ?: createFilter(index).also { filters[index] = it }
    var sum = 0f
    val first = center - halfWidth + 1
    for (i in filter.indices) {
      val at = first + i
      if (at in pending.indices) sum += pending[at] * filter[i]
    }
    return sum
  }

  /** A sinc filter with a Hann window. Its sum is 1, so that the volume stays the same. */
  private fun createFilter(index: Int): FloatArray {
    val weights = DoubleArray(2 * halfWidth) { i ->
      val distance = i - halfWidth + 1 - index.toDouble() / filters.size
      val x = distance * cutoff * PI
      val sinc = if (x == 0.0) 1.0 else sin(x) / x
      sinc * (0.5 + 0.5 * cos(PI * distance / halfWidth))
    }
    val sum = weights.sum()
    return FloatArray(weights.size) { (weights[it] / sum).toFloat() }
  }

  private companion object {
    const val ZERO_CROSSINGS = 16
    const val MAX_FILTERS = 640

    tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
  }
}
