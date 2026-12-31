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

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val HEADER_BYTES = 44
private const val BLOCK_FRAMES = 16_384
private const val FORMAT_PCM = 1
private const val FORMAT_FLOAT = 3
private const val FORMAT_EXTENSIBLE = 0xFFFE

/** Uncompressed audio in a WAV file. */
internal class WavAudio private constructor(
  private val data: ByteBuffer,
  private val isFloat: Boolean,
  private val channels: Int,
  val rateHz: Int,
  private val bytesPerSample: Int,
) {
  /** Gives the audio in blocks, as the average of all channels, until [onSamples] returns false. */
  fun readMono(onSamples: (FloatArray) -> Boolean) {
    val frameBytes = channels * bytesPerSample
    var position = 0
    while (data.limit() - position >= frameBytes) {
      val block = FloatArray(minOf(BLOCK_FRAMES, (data.limit() - position) / frameBytes)) { frame ->
        var sum = 0f
        for (channel in 0 until channels) sum += sample(position + frame * frameBytes + channel * bytesPerSample)
        sum / channels
      }
      if (!onSamples(block)) return
      position += block.size * frameBytes
    }
  }

  /** From -1 to 1. */
  private fun sample(at: Int): Float = when {
    isFloat -> data.getFloat(at)
    bytesPerSample == 1 -> ((data.get(at).toInt() and 0xFF) - 128) / 128f
    bytesPerSample == 2 -> data.getShort(at) / 32_768f
    bytesPerSample == 3 -> ((data.get(at + 2).toInt() shl 16) or (data.getShort(at).toInt() and 0xFFFF)) / 8_388_608f
    else -> data.getInt(at) / 2_147_483_648f
  }

  companion object {
    /** Returns null for other files, and for a WAV file with compressed audio. */
    fun of(file: ByteArray): WavAudio? {
      val bytes = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)
      fun id(at: Int) = String(file, at, 4, Charsets.ISO_8859_1)
      if (file.size < 12 || id(0) != "RIFF" || id(8) != "WAVE") return null
      var format = -1
      var position = 12
      while (position + 8 <= file.size) {
        val start = position + 8
        val available = file.size - start
        val declared = bytes.getInt(position + 4).toLong() and 0xFFFFFFFFL
        when (id(position)) {
          "fmt " -> if (declared >= 16 && available >= 16) format = start
          "data" -> if (format >= 0) {
            // A recorder that sends while it records does not know the size, and writes 0 or the maximum.
            val size = if (declared == 0L || declared > available) available else declared.toInt()
            return create(bytes, format, start, size)
          }
        }
        if (declared > available) return null
        // The next chunk starts at an even position.
        position = start + declared.toInt() + (declared.toInt() and 1)
      }
      return null
    }

    private fun create(bytes: ByteBuffer, format: Int, start: Int, size: Int): WavAudio? {
      fun number(at: Int) = bytes.getShort(at).toInt() and 0xFFFF
      var tag = number(format)
      // The real format is then in the first two bytes of a longer ID.
      if (tag == FORMAT_EXTENSIBLE && format + 26 <= start) tag = number(format + 24)
      val channels = number(format + 2)
      val rateHz = bytes.getInt(format + 4)
      val bits = number(format + 14)
      val isKnown = (tag == FORMAT_PCM && bits in setOf(8, 16, 24, 32)) || (tag == FORMAT_FLOAT && bits == 32)
      if (!isKnown || channels == 0 || rateHz !in RATES_HZ) return null
      val data = (bytes.duplicate().position(start).limit(start + size) as ByteBuffer).slice().order(ByteOrder.LITTLE_ENDIAN)
      return WavAudio(data, isFloat = tag == FORMAT_FLOAT, channels, rateHz, bits / 8)
    }
  }
}

/** The rates that real recordings have. Another number means a damaged file. */
internal val RATES_HZ = 4_000..384_000

/** 16-bit mono, which every player can read. */
internal fun encodeWav(parts: List<ShortArray>, rateHz: Int): ByteArray {
  val dataBytes = parts.sumOf { it.size } * Short.SIZE_BYTES
  return ByteBuffer.allocate(HEADER_BYTES + dataBytes).order(ByteOrder.LITTLE_ENDIAN).run {
    put("RIFF".toByteArray()).putInt(HEADER_BYTES - 8 + dataBytes).put("WAVE".toByteArray())
    put("fmt ".toByteArray()).putInt(16).putShort(FORMAT_PCM.toShort()).putShort(1)
    putInt(rateHz).putInt(rateHz * Short.SIZE_BYTES).putShort(Short.SIZE_BYTES.toShort()).putShort(Short.SIZE_BITS.toShort())
    put("data".toByteArray()).putInt(dataBytes)
    putPcm16(parts)
    array()
  }
}

/** The same audio without a header. */
internal fun encodePcm16(parts: List<ShortArray>): ByteArray =
  ByteBuffer.allocate(parts.sumOf { it.size } * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putPcm16(parts).array()

private fun ByteBuffer.putPcm16(parts: List<ShortArray>): ByteBuffer = apply {
  for (part in parts) for (sample in part) putShort(sample)
}
