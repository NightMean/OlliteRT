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

import android.content.Context
import com.google.mediapipe.tasks.audio.texttospeech.AudioChunk
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TtsStream
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.model.SPEECH_PATH
import com.ollitert.llm.server.data.model.VOICES_PATH
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.runtime.speech.MediaPipeSynthesizer
import com.ollitert.llm.server.runtime.speech.SpeechAudio
import com.ollitert.llm.server.runtime.speech.SpeechSynthesizer
import com.ollitert.llm.server.runtime.speech.SpeechToTextInstance
import com.ollitert.llm.server.runtime.speech.SpeechTranscriber
import com.ollitert.llm.server.runtime.speech.TextToSpeechInstance
import com.ollitert.llm.server.service.http.HttpResponse
import com.ollitert.llm.server.service.http.NonChatRequestRunner
import com.ollitert.llm.server.service.http.finalizeLogEntry
import com.ollitert.llm.server.service.inference.ModelAccess
import com.ollitert.llm.server.service.thermal.ThermalGuard
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val LOG_ID = "log-1"

class SpeechHandlersTest {
  private val spoken = mutableListOf<Triple<String, String?, Float>>()

  private inner class FakeSynthesizer(private val speed: Float) : SpeechSynthesizer {
    override val voices = listOf(Voice("af_heart", "en-US"), Voice("ef_dora", "es"), Voice("custom"))

    override fun speak(text: String, voiceId: String?, isStopped: () -> Boolean): SpeechAudio {
      spoken += Triple(text, voiceId, speed)
      return SpeechAudio(listOf(ShortArray(12_000), ShortArray(12_000)), 24_000)
    }

    override fun close() = Unit
  }

  private class FakeTranscriber : SpeechTranscriber {
    override fun transcribe(samples: FloatArray) = "some \"text\""
  }

  private val speaker = Model(name = "Speaker", capabilities = setOf(ModelCapability.TEXT_TO_SPEECH)).apply {
    instance = TextToSpeechInstance(FakeSynthesizer(1f), 1f, null, ::FakeSynthesizer)
  }
  private val listener = Model(name = "Listener", capabilities = setOf(ModelCapability.SPEECH_TO_TEXT)).apply {
    instance = SpeechToTextInstance(FakeTranscriber())
  }
  private val runner = NonChatRequestRunner(
    context = mockk<Context>(relaxed = true),
    thermalGuard = ThermalGuard(),
    acquireModel = { type, _ -> ModelAccess.Ready(if (type == ModelType.TEXT_TO_SPEECH) speaker else listener, isMainModel = true) {} },
    nextRequestId = { "r1" },
    logEvent = {},
  )
  private var logText = ""
  private var runningSpeaker: Model? = speaker
  private val textToSpeech = TextToSpeechHandler(Json, runner) { runningSpeaker }

  @Before
  fun setUp() {
    mockkObject(ServerPrefs)
    every { ServerPrefs.getTimeoutBlocking(any()) } returns 30L
    RequestLogStore.add(RequestLogEntry(id = LOG_ID, method = "POST", path = SPEECH_PATH, isPending = true))
  }

  @After
  fun tearDown() {
    unmockkAll()
    ServerMetrics.resetForTesting()
    RequestLogStore.resetForTesting()
  }

  private fun speak(body: String) = runBlocking { textToSpeech.handle(body, {}, { logText = it }, LOG_ID) }

  private fun transcribe(file: ByteArray?, vararg fields: Pair<String, String>) = runBlocking {
    SpeechToTextHandler(runner).handle(file, fields.toMap(), { logText = it }, LOG_ID)
  }

  @Test
  fun speaksWithTheValuesOfTheClientOrOfTheUser() {
    // Clients that know only OpenAI send its names, and ask for MP3 by default.
    val answer = speak("""{"model":"tts-1","input":"Hello","voice":"alloy","response_format":"mp3"}""") as HttpResponse.Binary
    assertEquals("audio/wav", answer.contentType)
    assertEquals(24_000, WavAudio.of(answer.bytes)?.rateHz)
    assertTrue(logText, logText.startsWith("[audio/wav, 1.0 s, 48 kB, voice af_heart"))

    speaker.configValues = mapOf(ConfigKeys.VOICE.id to "ef_dora", ConfigKeys.SPEED.id to 1.5f)
    val raw = speak("""{"input":"a","response_format":"pcm","voice":null,"speed":null}""") as HttpResponse.Binary
    assertEquals("audio/pcm" to 48_000, raw.contentType to raw.bytes.size)
    speak("""{"input":"b","voice":{"id":"CUSTOM"},"speed":2}""")
    // Nothing to say gives a short silence without the model.
    assertEquals(4_844, (speak("""{"input":"👍"}""") as HttpResponse.Binary).bytes.size)

    assertEquals(listOf(Triple("Hello", "af_heart", 1f), Triple("a", "ef_dora", 1.5f), Triple("b", "custom", 2f)), spoken)
    val metrics = ServerMetrics.speechMetrics(ModelType.TEXT_TO_SPEECH).value
    assertEquals(4L to 3100L, metrics.requests to metrics.audioMs)
    assertEquals("Speaker", RequestLogStore.entries.value.single().modelName)
  }

  @Test
  fun distinguishesLongSpeechFromAnEngineThatNeverStops() {
    val stream = mockk<TtsStream>(relaxUnitFun = true)
    // One sample per second keeps the simulated recording small.
    every { stream.readNext() } returns AudioChunk(FloatArray(901), 1) andThen null
    val task = mockk<TextToSpeech> {
      every { listVoices() } returns emptyList()
      every { openStream(any(), any(), any()) } returns stream
    }
    speaker.instance = TextToSpeechInstance(MediaPipeSynthesizer(task), 1f, null, ::FakeSynthesizer)
    assertEquals(400, speak("""{"input":"${"a".repeat(1000)}"}""").statusCode)
    every { stream.readNext() } returns AudioChunk(FloatArray(70), 1) andThen null
    assertEquals(500, speak("""{"input":"Hello"}""").statusCode)
  }

  @Test
  fun refusesWhatItCannotSpeak() {
    val requests = listOf(
      "{", "[]", "{}", """{"input":" \n"}""", """{"input":1}""", """{"input":"${"a".repeat(MAX_SPEECH_INPUT_CHARS + 1)}"}""",
      """{"input":"a","speed":0.2}""", """{"input":"a","speed":5}""", """{"input":"a","speed":"fast"}""", """{"input":"a","voice":1}""",
      """{"input":"a","response_format":"midi"}""", """{"input":"a","stream_format":"sse"}""",
    )
    requests.forEach { assertEquals(it.take(60), 400, speak(it).statusCode) }
    assertTrue(spoken.isEmpty())
  }

  @Test
  fun listsTheVoicesOfTheModelThatRuns() {
    RequestLogStore.update(LOG_ID) { it.copy(method = "GET", path = "$VOICES_PATH?model=tts-1") }
    val response = textToSpeech.listVoices(LOG_ID) as HttpResponse.Json
    val body = response.body
    finalizeLogEntry(LOG_ID, 0, response, null, body, defaultModelName = "Chat")
    assertEquals(speaker.name, RequestLogStore.entries.value.single().modelName)
    val voices = Json.parseToJsonElement(body).jsonObject.getValue("voices").jsonArray.map { voice ->
      voice.jsonObject.mapValues { it.value.jsonPrimitive.content }
    }
    assertEquals(
      listOf(
        mapOf("id" to "af_heart", "name" to "Heart (en-US, female)", "language" to "en-US"),
        mapOf("id" to "ef_dora", "name" to "Dora (es, female)", "language" to "es"),
        mapOf("id" to "custom", "name" to "Custom"),
      ),
      voices,
    )
    ServerLlmModelHelper.cleanUp(speaker) {}
    assertEquals(body, (textToSpeech.listVoices(LOG_ID) as HttpResponse.Json).body)
    runningSpeaker = null
    assertEquals(400, textToSpeech.listVoices(LOG_ID).statusCode)
    ServerMetrics.onServerStarting(0, speaker.name)
    assertEquals(503, textToSpeech.listVoices(LOG_ID).statusCode)
  }

  @Test
  fun writesDownARecordingInTheFormatOfTheClient() {
    val file = encodeWav(listOf(ShortArray(24_000)), 24_000)
    val json = transcribe(file, "model" to "whisper-1", "language" to "en") as HttpResponse.Json
    assertEquals("some \"text\"", Json.parseToJsonElement(json.body).jsonObject.getValue("text").jsonPrimitive.content)
    assertTrue(logText, "language=en" in logText)
    assertEquals("some \"text\"", (transcribe(file, "response_format" to "text") as HttpResponse.PlainText).body)
    val verbose = Json.parseToJsonElement((transcribe(file, "response_format" to "verbose_json") as HttpResponse.Json).body).jsonObject
    assertEquals("1.0", verbose.getValue("duration").jsonPrimitive.content)
    assertEquals(3000, ServerMetrics.speechMetrics(ModelType.SPEECH_TO_TEXT).value.audioMs)

    assertEquals(400, transcribe(null).statusCode)
    assertEquals(400, transcribe(ByteArray(0)).statusCode)
    assertEquals(400, transcribe(file.copyOf(45)).statusCode)
    assertEquals(400, transcribe(file, "response_format" to "srt").statusCode)
    assertEquals(400, transcribe(file, "temperature" to "warm").statusCode)
  }
}
