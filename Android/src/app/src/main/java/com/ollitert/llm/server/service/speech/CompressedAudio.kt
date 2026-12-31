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

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodec.CodecException
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val CODEC_WAIT_US = 10_000L

/**
 * Each part goes to another process and back, which needs 2 to 7 ms. For MP3 with its 40 parts
 * per second, this is most of the time. This decoder of Android accepts several MP3 parts at once.
 * A decoder of the phone maker can lose them.
 */
private const val ANDROID_MP3_DECODER = "c2.android.mp3.decoder"
private const val MAX_MP3_PART_BYTES = 2_881

/** The default of some decoders is too small, for example for the parts of a WAV file with G.711 audio. */
private const val MIN_INPUT_BYTES = 65_536

/** About 10 seconds. A codec without any progress for this time is broken. */
private const val MAX_IDLE_ROUNDS = 1_000

/** The file can be good, so the client can try again. */
internal class AudioDecoderException(cause: Throwable? = null) :
  IllegalStateException("The phone cannot decode the audio now. Send the request again, or send a WAV file", cause)

/**
 * Decodes MP3, OGG, FLAC, M4A, WebM, and the other formats of Android.
 *
 * @param onSamples gets mono audio and its rate. Stops the work with false.
 * @return false if the file has no audio that Android can read
 */
internal fun decodeCompressedAudio(file: ByteArray, onSamples: (samples: FloatArray, rateHz: Int) -> Boolean): Boolean {
  val extractor = MediaExtractor()
  var codec: MediaCodec? = null
  try {
    extractor.setDataSource(BytesDataSource(file))
    val track = (0 until extractor.trackCount).firstOrNull { mimeOf(extractor.getTrackFormat(it)).startsWith("audio/") } ?: return false
    extractor.selectTrack(track)
    val format = extractor.getTrackFormat(track)
    val mime = mimeOf(format)
    val mp3Decoder = if (mime == MediaFormat.MIMETYPE_AUDIO_MPEG) openAndroidMp3Decoder() else null
    codec = mp3Decoder ?: MediaCodec.createDecoderByType(mime)
    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 0), MIN_INPUT_BYTES))
    codec.configure(format, null, null, 0)
    codec.start()
    decode(extractor, codec, canJoinParts = mp3Decoder != null, onSamples)
    return true
  } catch (e: CodecException) {
    // Other apps use the same decoders, and Android can take one away.
    val isBusy = e.isTransient || e.isRecoverable || e.errorCode in listOf(CodecException.ERROR_INSUFFICIENT_RESOURCE, CodecException.ERROR_RECLAIMED)
    throw if (isBusy) AudioDecoderException(e) else e
  } finally {
    codec?.release()
    extractor.release()
  }
}

/** Some phones have only a vendor decoder. It needs one MP3 frame per input buffer. */
private fun openAndroidMp3Decoder(): MediaCodec? = try {
  MediaCodec.createByCodecName(ANDROID_MP3_DECODER)
} catch (_: IllegalArgumentException) {
  null
} catch (_: IOException) {
  null
}

private fun mimeOf(format: MediaFormat): String = format.getString(MediaFormat.KEY_MIME).orEmpty()

private fun decode(extractor: MediaExtractor, codec: MediaCodec, canJoinParts: Boolean, onSamples: (FloatArray, Int) -> Boolean) {
  val info = MediaCodec.BufferInfo()
  var format = codec.outputFormat
  var isInputDone = false
  var idleRounds = 0
  while (true) {
    // Without a wait. A file has about 50 parts for each second, so short waits would add up.
    while (!isInputDone) {
      val input = codec.dequeueInputBuffer(0)
      if (input < 0) break
      val buffer = checkNotNull(codec.getInputBuffer(input))
      val time = extractor.sampleTime.coerceAtLeast(0)
      var size = 0
      do {
        val count = extractor.readSampleData(buffer, size)
        isInputDone = count < 0
        if (isInputDone) break
        size += count
        extractor.advance()
      } while (canJoinParts && buffer.capacity() - size >= MAX_MP3_PART_BYTES)
      codec.queueInputBuffer(input, 0, size, time, if (isInputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
    }
    val output = codec.dequeueOutputBuffer(info, CODEC_WAIT_US)
    if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = codec.outputFormat
    if (output < 0) {
      if (++idleRounds >= MAX_IDLE_ROUNDS) throw AudioDecoderException()
      continue
    }
    idleRounds = 0
    val samples = codec.getOutputBuffer(output)?.let { buffer ->
      // The limit first, because the old one can be below the new position.
      buffer.limit(info.offset + info.size).position(info.offset)
      toMono(buffer, format)
    }
    codec.releaseOutputBuffer(output, false)
    if (samples != null && samples.isNotEmpty() && !onSamples(samples, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))) return
    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
  }
}

private fun toMono(buffer: ByteBuffer, format: MediaFormat): FloatArray {
  val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
  val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
  buffer.order(ByteOrder.nativeOrder())
  val read: (Int) -> Float
  val count: Int
  when (encoding) {
    AudioFormat.ENCODING_PCM_16BIT -> buffer.asShortBuffer().let { samples ->
      count = samples.remaining()
      read = { samples.get(it) / 32_768f }
    }
    AudioFormat.ENCODING_PCM_FLOAT -> buffer.asFloatBuffer().let { samples ->
      count = samples.remaining()
      read = { samples.get(it) }
    }
    else -> error("The audio decoder uses the unknown format $encoding")
  }
  return FloatArray(count / channels) { frame ->
    var sum = 0f
    for (channel in 0 until channels) sum += read(frame * channels + channel)
    sum / channels
  }
}

private class BytesDataSource(private val bytes: ByteArray) : MediaDataSource() {
  override fun getSize(): Long = bytes.size.toLong()

  override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
    if (position >= bytes.size) return -1
    val count = minOf(size.toLong(), bytes.size - position).toInt()
    bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
    return count
  }

  override fun close() = Unit
}
