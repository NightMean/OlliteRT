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
import com.ollitert.llm.server.runtime.speech.toPcm16
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechAudioTest {
  private fun tone(frequency: Int, rate: Int, seconds: Double = 1.0) =
    FloatArray((rate * seconds).toInt()) { (0.5 * sin(2 * PI * frequency * it / rate)).toFloat() }

  private fun resample(samples: FloatArray, rate: Int, partSize: Int): FloatArray {
    val resampler = Resampler(rate, SPEECH_INPUT_RATE_HZ)
    return samples.toList().chunked(partSize).map { resampler.process(it.toFloatArray()) }.plus(resampler.finish()).reduce(FloatArray::plus)
  }

  /** Without the start and the end, where the filter also sees the silence around the audio. */
  private fun FloatArray.middle() = copyOfRange(size / 10, size * 9 / 10)

  @Test
  fun keepsTheVoiceAndRemovesHighFrequencies() {
    for (rate in listOf(8_000, 11_025, 22_050, 24_000, 44_100, 47_999, 48_000)) {
      val voice = resample(tone(1_000, rate), rate, partSize = 1_152)
      assertEquals("length at $rate", SPEECH_INPUT_RATE_HZ, voice.size)
      val expected = tone(1_000, SPEECH_INPUT_RATE_HZ)
      assertArrayEquals("voice at $rate", expected.middle(), voice.middle(), 0.01f)
    }
    val hiss = resample(tone(11_000, 48_000), 48_000, partSize = 5_000).middle()
    assertTrue("max ${hiss.maxOf(::abs)}", hiss.maxOf(::abs) < 0.005f)
  }

  @Test
  fun theSizeOfThePartsDoesNotChangeTheResult() {
    val sound = tone(700, 44_100, seconds = 0.2)
    val whole = resample(sound, 44_100, partSize = sound.size)
    for (partSize in listOf(1, 7, 441)) assertArrayEquals(whole, resample(sound, 44_100, partSize), 1e-6f)
  }

  private fun wav(tag: Int, channels: Int, bits: Int, data: ByteArray, extra: ByteArray = ByteArray(0), dataSize: Int = data.size): ByteArray {
    val extensible = tag == 0xFFFE
    val formatSize = if (extensible) 40 else 16
    return ByteBuffer.allocate(12 + 8 + formatSize + extra.size + 8 + data.size).order(ByteOrder.LITTLE_ENDIAN).run {
      put("RIFF".toByteArray()).putInt(0).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(formatSize)
      putShort(tag.toShort()).putShort(channels.toShort()).putInt(16_000).putInt(0).putShort(0).putShort(bits.toShort())
      if (extensible) putShort(22).putShort(bits.toShort()).putInt(0).putShort(1).put(ByteArray(14))
      put(extra).put("data".toByteArray()).putInt(dataSize).put(data)
      array()
    }
  }

  private fun bytes(size: Int, write: ByteBuffer.() -> Unit) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(write).array()

  private fun mono(file: ByteArray): List<Float> {
    val result = mutableListOf<Float>()
    checkNotNull(WavAudio.of(file)).readMono { result.addAll(it.toList()) }
    return result
  }

  @Test
  fun readsTheUsualKindsOfWavFiles() {
    val expected = listOf(0.5f, -0.25f)
    assertEquals(expected, mono(wav(1, 1, 8, byteArrayOf(192.toByte(), 96))))
    val pcm16 = bytes(4) { putShort(16_384).putShort(-8_192) }
    assertEquals(expected, mono(wav(1, 1, 16, pcm16)))
    assertEquals(expected, mono(wav(0xFFFE, 1, 16, pcm16)))
    assertEquals(expected, mono(wav(1, 1, 24, byteArrayOf(0, 0, 0x40, 0, 0, 0xE0.toByte()))))
    assertEquals(expected, mono(wav(3, 1, 32, bytes(8) { putFloat(0.5f).putFloat(-0.25f) })))
    val stereo = bytes(8) { putShort(16_384).putShort(16_384).putShort(0).putShort(-16_384) }
    assertEquals(expected, mono(wav(1, 2, 16, stereo)))
    // A list with an odd size and its fill byte before the audio.
    assertEquals(expected, mono(wav(1, 1, 16, pcm16, extra = "LIST".toByteArray() + byteArrayOf(3, 0, 0, 0, 1, 2, 3, 0))))
    // The size is not known while the client records.
    for (size in listOf(0, -1, 1_000)) assertEquals(expected, mono(wav(1, 1, 16, pcm16, dataSize = size)))
  }

  @Test
  fun refusesOtherAndDamagedFiles() {
    val file = wav(1, 1, 16, ByteArray(8))
    assertNull("compressed", WavAudio.of(wav(85, 1, 16, ByteArray(8))))
    assertNull("no channels", WavAudio.of(wav(1, 0, 16, ByteArray(8))))
    assertNull("not a WAV file", WavAudio.of("ID3 some other file with text".toByteArray()))
    for (size in 0 until 44) assertNull("$size bytes", WavAudio.of(file.copyOf(size)))
  }

  @Test
  fun writesAWavFileThatItCanReadAgain() {
    val file = encodeWav(listOf(toPcm16(floatArrayOf(0.5f, -0.25f)), toPcm16(floatArrayOf(2f))), 24_000)
    assertEquals(24_000, WavAudio.of(file)?.rateHz)
    assertArrayEquals(floatArrayOf(0.5f, -0.25f, 1f), mono(file).toFloatArray(), 0.0001f)
    assertEquals("the size in the header", file.size - 8, ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).getInt(4))
    assertArrayEquals(file.copyOfRange(44, file.size), encodePcm16(listOf(toPcm16(floatArrayOf(0.5f, -0.25f, 2f)))))
  }

  @Test
  fun aRecordingStopsWhenTheModelNeedsNoMoreAudio() {
    val recording = AudioFileRecording(encodeWav(listOf(toPcm16(tone(500, 48_000, seconds = 3.0))), 48_000))
    var calls = 0
    recording.read { ++calls < 2 }
    assertEquals(2, calls)
    assertTrue(recording.durationSeconds < 1)

    var samples = 0
    val complete = AudioFileRecording(encodeWav(listOf(toPcm16(tone(500, 48_000, seconds = 3.0))), 48_000))
    complete.read { samples += it.size; true }
    assertEquals(3 * SPEECH_INPUT_RATE_HZ, samples)
    assertEquals(3.0, complete.durationSeconds, 0.001)
  }
}
