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

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** Plays short speech on this phone. */
internal class SpeechPlayer(context: Context) {
  private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

  val isMuted: Boolean get() = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

  /**
   * Returns at the end of the speech, or when another app takes the sound. A cancellation stops the sound.
   *
   * @return false if Android allows no sound now, for example during a call
   */
  suspend fun play(audio: SpeechAudio): Boolean = withContext(Dispatchers.IO) {
    val isInterrupted = AtomicBoolean()
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
      .setAudioAttributes(ATTRIBUTES)
      .setOnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) isInterrupted.set(true)
      }
      .build()
    if (audioManager?.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return@withContext false
    try {
      playUntil(audio, isInterrupted::get)
    } finally {
      audioManager?.abandonAudioFocusRequest(focus)
    }
    true
  }

  private suspend fun playUntil(audio: SpeechAudio, isInterrupted: () -> Boolean) {
    // In one array, because each write to a static track starts at its beginning again.
    val samples = ShortArray(audio.parts.sumOf { it.size })
    var end = 0
    for (part in audio.parts) {
      part.copyInto(samples, end)
      end += part.size
    }
    if (samples.isEmpty()) return
    val track = AudioTrack.Builder()
      .setAudioAttributes(ATTRIBUTES)
      .setAudioFormat(
        AudioFormat.Builder()
          .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
          .setSampleRate(audio.sampleRateHz)
          .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
          .build(),
      )
      .setTransferMode(AudioTrack.MODE_STATIC)
      .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
      .build()
    try {
      check(track.write(samples, 0, samples.size) == samples.size) { "Android did not accept the audio" }
      track.play()
      // A phone without a working output never moves the position.
      val latestEndMs = SystemClock.elapsedRealtime() + (audio.durationSeconds * 1000).toLong() + MAX_OUTPUT_DELAY_MS
      while (track.playbackHeadPosition < samples.size && !isInterrupted() && SystemClock.elapsedRealtime() < latestEndMs) delay(POLL_MS)
      // The position is ahead of the speaker, so a release now would cut the last sound.
      if (!isInterrupted()) delay(OUTPUT_TAIL_MS)
    } finally {
      track.release()
    }
  }

  private companion object {
    const val POLL_MS = 30L
    const val OUTPUT_TAIL_MS = 200L
    const val MAX_OUTPUT_DELAY_MS = 2_000L
    val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_MEDIA)
      .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
      .build()
  }
}
