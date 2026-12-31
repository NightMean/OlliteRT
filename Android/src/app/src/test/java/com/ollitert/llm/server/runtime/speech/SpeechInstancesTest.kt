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

import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.runtime.ModelTimeoutException
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val LONG_MS = 10_000L

class SpeechInstancesTest {
  @Test
  fun aStoppedOrFailedRecordingIsNotPartOfTheNextOne() = runBlocking {
    val started = CountDownLatch(1)
    val continued = CountDownLatch(1)
    var pieces = 0
    val model = SpeechToTextInstance { samples ->
      pieces++
      if (samples[0] == SLOW) {
        started.countDown()
        continued.await(LONG_MS, TimeUnit.MILLISECONDS)
      }
      if (samples[0] == BROKEN) error("broken")
      "text"
    }
    val long = FloatArray(100 * SPEECH_INPUT_RATE_HZ).also { it[0] = SLOW }
    val stopped = async(Dispatchers.IO) { model.transcribe({ it(long) }, LONG_MS) }
    assertTrue(started.await(LONG_MS, TimeUnit.MILLISECONDS))
    stopped.cancelAndJoin()
    continued.countDown()

    assertEquals("text", model.transcribe({ it(FloatArray(5)) }, LONG_MS))
    assertEquals("the stopped recording ends after its current piece", 2, pieces)

    val error = assertThrows(IllegalStateException::class.java) { runBlocking { model.transcribe({ it(floatArrayOf(BROKEN)) }, LONG_MS) } }
    assertEquals("broken", error.message)
    assertEquals("text", model.transcribe({ it(FloatArray(3)) && it(FloatArray(4)) }, LONG_MS))
  }

  /** Words of 2 seconds with pauses of 0.4 seconds, and some background noise. */
  private val speech = Random(1).let { random ->
    FloatArray(20 * SPEECH_INPUT_RATE_HZ) { if (it % PERIOD < 2 * SPEECH_INPUT_RATE_HZ) 0.3f * sin(it * 0.1f) + 0.01f else random.nextFloat() * 0.001f }
  }

  @Test
  fun splitsALongRecordingOnlyInPauses() {
    val heard = mutableListOf<FloatArray>()
    val splitter = SpeechPieces { heard += it.samples }
    speech.toList().chunked(1_000).forEach { part -> splitter.add(part.toFloatArray()) { false } }
    splitter.finish()

    assertArrayEquals("no sound is lost", speech, heard.reduce(FloatArray::plus), 0f)
    val cuts = heard.dropLast(1).runningFold(0) { end, piece -> end + piece.size }.drop(1)
    cuts.forEach { assertTrue("cut at $it", it % PERIOD > 2 * SPEECH_INPUT_RATE_HZ) }
  }

  @Test
  fun cutsASilentEndButNoQuietWord() {
    fun seconds(level: Float, seconds: Int) = FloatArray(seconds * SPEECH_INPUT_RATE_HZ) { if (it % 2 == 0) level else -level }
    fun heardAfter(loud: Float, quiet: Float) = SpeechPiece(seconds(loud, 1) + seconds(quiet, 2)).withQuietEnd().size / SPEECH_INPUT_RATE_HZ.toFloat()

    assertEquals("silent end", 1.7f, heardAfter(loud = 0.1f, quiet = 0f), 0.1f)
    assertEquals("quiet end of a word", 3.4f, heardAfter(loud = 0.1f, quiet = 0.001f), 0f)
    assertEquals("quiet recording", 3.4f, heardAfter(loud = 0.003f, quiet = 0.0004f), 0f)
    assertEquals("no sound at all", 3.4f, heardAfter(loud = 0f, quiet = 0f), 0f)
  }

  @Test
  fun triesAgainOnlyWhenSpeechGivesNoText() = runBlocking {
    var attempts = 0
    val model = SpeechToTextInstance { if (++attempts == 1) "" else "hello" }
    assertEquals("hello", model.transcribe({ it(speech.copyOf(3 * SPEECH_INPUT_RATE_HZ)) }, LONG_MS))

    val silent = SpeechToTextInstance { "".also { attempts++ } }
    attempts = 0
    assertEquals("", silent.transcribe({ it(FloatArray(4 * SPEECH_INPUT_RATE_HZ)) }, LONG_MS))
    assertEquals(1, attempts)
  }

  private class FakeSynthesizer(val speed: Float) : SpeechSynthesizer {
    override val voices = listOf(
      Voice("a"), Voice("b"), Voice("us", "en-US"), Voice("uk", "en-GB"), Voice("de", "de-DE"), Voice("fr", "fr-FR"),
    )
    var isClosed = false

    /** The number of samples is the speed. The text "long" shows progress, and "load" and "stuck" do not. */
    override fun speak(text: String, voiceId: String?, isStopped: () -> Boolean): SpeechAudio {
      check(!isClosed) { "Used after close" }
      if (text == "load") Thread.sleep(300)
      if (text == "stuck") {
        Thread.sleep(300)
        check(isStopped()) { "Nobody stopped the work" }
      }
      if (text == "long") repeat(60) {
        Thread.sleep(10)
        check(!isStopped()) { "The timeout stopped a model that works" }
      }
      return SpeechAudio(listOf(ShortArray(speed.toInt())), 24_000)
    }

    override fun close() {
      isClosed = true
    }
  }

  private val opened = mutableListOf(FakeSynthesizer(1f))
  private var canOpen = true
  private val speaker = TextToSpeechInstance(opened[0], 1f, firstVoice = "a") { speed ->
    check(opened.last().isClosed) { "Two engines at the same time" }
    if (!canOpen) error("no memory")
    FakeSynthesizer(speed).also { opened += it }
  }

  private fun speak(voice: String = "a", speed: Float = 1f) =
    runBlocking { speaker.speak("text", voice, speed, LONG_MS).parts.sumOf { it.size } }

  @Test
  fun opensTheEngineAgainOnlyForAnotherSpeed() {
    assertEquals(listOf(1, 1, 2, 2), listOf(speak(), speak("b"), speak(speed = 2f), speak(speed = 2f)))
    assertEquals(listOf(1f, 2f), opened.map { it.speed })
  }

  @Test
  fun aFailedOpenDoesNotBreakTheNextRequests() {
    canOpen = false
    assertEquals("no memory", assertThrows(IllegalStateException::class.java) { speak(speed = 2f) }.message)
    canOpen = true
    assertEquals(1, speak())
    speaker.close()
    assertEquals(true, opened.last().isClosed)
  }

  @Test
  fun manyVoicesDoNotFillTheMemory() {
    repeat(20) { speak(voice = "voice $it") }
    assertEquals(3, opened.size)
    repeat(20) { speak(voice = "voice ${19 - it % 2}") }
    assertEquals(3, opened.size)
  }

  @Test
  fun manyLanguagesDoNotFillTheMemory() {
    val engines = listOf("us", "uk", "a", "de", "us", "de", "fr").map { voice ->
      speak(voice)
      opened.size
    }
    assertEquals(listOf(1, 1, 1, 2, 2, 2, 3), engines)
  }

  @Test
  fun theFirstTextInALanguageHasTimeToLoadIt() {
    assertEquals(1, runBlocking { speaker.speak("load", "de", 1f, 50) }.parts.single().size)
    assertThrows(ModelTimeoutException::class.java) { runBlocking { speaker.speak("stuck", "de", 1f, 50) } }
  }

  @Test
  fun aModelThatIsStuckDoesNotBlockTheNextText() {
    assertThrows(ModelTimeoutException::class.java) { runBlocking { speaker.speak("stuck", "a", 1f, 50) } }
    assertEquals(1, speak())
  }

  @Test
  fun aLongTextDoesNotEndWithATimeout() = runBlocking<Unit> {
    val long = async { speaker.speak("long", "a", 1f, 500) }
    // Also not for the request that waits for it.
    val next = async { speaker.speak("text", "a", 1f, 500) }
    long.await()
    next.await()
  }

  private companion object {
    const val PERIOD = SPEECH_INPUT_RATE_HZ * 12 / 5
    const val SLOW = 1f
    const val BROKEN = 2f
  }
}
