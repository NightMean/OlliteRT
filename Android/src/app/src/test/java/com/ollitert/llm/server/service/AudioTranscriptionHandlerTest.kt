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

package com.ollitert.llm.server.service

import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.service.routes.canStillTranscribe
import com.ollitert.llm.server.service.routes.useSpeechToTextModel
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AudioTranscriptionHandlerTest {

  private val context: Context = mockk(relaxed = true)
  private val inferenceRunner: InferenceRunner = mockk(relaxed = true)
  private val modelLifecycle: ModelLifecycle = mockk(relaxed = true)

  private val loggedEvents = mutableListOf<String>()
  private val handler = AudioTranscriptionHandler(context, inferenceRunner, modelLifecycle, logEvent = { loggedEvents += it }) { "r1" }

  private fun audioModel(): Model = Model(
    name = "test-audio-model",
    capabilities = setOf(ModelCapability.AUDIO),
  )

  private fun nonAudioModel(): Model = Model(
    name = "test-text-model",
    capabilities = emptySet(),
  )

  @Test
  fun aFailedSpeechModelYieldsToAudioChatUntilTheNextAutoStartAttempt() {
    val failed = SecondaryModelState.Failed("listener", "error")
    assertFalse(useSpeechToTextModel(audioModel(), failed))
    assertTrue(useSpeechToTextModel(nonAudioModel(), failed))
    assertFalse(useSpeechToTextModel(audioModel(), failed.copy(retryAtElapsedMs = 1001)))
    assertTrue(useSpeechToTextModel(audioModel(), failed.copy(retryAtElapsedMs = 1000)))
  }

  @Test
  fun aModelChangeDuringTheUploadGivesNoPermanentError() {
    val none = SecondaryModelState.None
    val loading = SecondaryModelState.Loading("listener", 0, 0, isReload = false)
    fun speech(name: String = "listener") = Model(name = name, capabilities = setOf(ModelCapability.SPEECH_TO_TEXT))
    fun canStill(before: Model?, secondaryBefore: SecondaryModelState, after: Model?, secondaryAfter: SecondaryModelState) =
      canStillTranscribe(useSpeechToTextModel(before, secondaryBefore), before, secondaryBefore, after, secondaryAfter)

    // The answer comes from a model of the same type, also if it is a new object after its idle time.
    assertTrue(canStill(speech(), none, speech(), none))
    assertTrue(canStill(speech(), none, speech("other"), none))
    assertTrue(canStill(nonAudioModel(), loading, audioModel(), loading))
    assertTrue(canStill(null, loading, nonAudioModel(), loading))
    assertTrue(canStill(null, none, audioModel(), none))
    assertTrue(canStill(audioModel(), none, audioModel(), loading))
    // No model can transcribe, before and after. The client gets the permanent error that says so.
    assertTrue(canStill(nonAudioModel(), none, nonAudioModel(), none))
    val speaker = Model(name = "speaker", capabilities = setOf(ModelCapability.TEXT_TO_SPEECH))
    assertTrue(canStill(speaker, none, speaker, none))

    assertFalse(canStill(null, none, speech(), none))
    assertFalse(canStill(null, none, null, none))
    assertFalse(canStill(audioModel(), none, speech(), none))
    assertFalse(canStill(speech(), none, audioModel(), none))
    assertFalse(canStill(speech(), none, speaker, none))
    assertFalse(canStill(speaker, loading, speaker, none))
    assertFalse(canStill(nonAudioModel(), none, nonAudioModel(), loading))
    assertFalse(canStill(nonAudioModel(), loading, nonAudioModel(), none))
    assertFalse(canStill(audioModel(), none, nonAudioModel(), none))
    assertFalse(canStill(audioModel(), loading, audioModel(), SecondaryModelState.Failed("listener", "error")))
  }

  @Before
  fun setUp() {
    mockkStatic(Log::class)
    every { Log.d(any(), any()) } returns 0
    every { Log.i(any(), any()) } returns 0
    every { Log.w(any<String>(), any<String>()) } returns 0
    every { Log.e(any(), any()) } returns 0
    every { Log.e(any(), any(), any()) } returns 0

    mockkStatic(SystemClock::class)
    every { SystemClock.elapsedRealtime() } returns 1000L

    mockkObject(ServerMetrics)
    every { ServerMetrics.onInferenceStarted() } returns Unit
    every { ServerMetrics.onInferenceCompleted() } returns Unit

    mockkObject(RequestLogStore)
    every { RequestLogStore.addEvent(any(), any(), any(), any(), any()) } returns Unit
  }

  @After
  fun tearDown() {
    unmockkAll()
  }

  // ── Missing file ──────────────────────────────────────────────────────────

  @Test
  fun missingFileReturns400() = runBlocking {
    val result = handler.handle(
      fileBytes = null,
      fields = emptyMap(),
      contentLength = 0,
      model = audioModel(),
    )
    assertBadRequest(result, "Missing required 'file' field")
  }

  // ── Empty file ────────────────────────────────────────────────────────────

  @Test
  fun emptyFileReturns400() = runBlocking {
    val result = handler.handle(
      fileBytes = ByteArray(0),
      fields = emptyMap(),
      contentLength = 0,
      model = audioModel(),
    )
    assertBadRequest(result, "empty")
  }

  // ── File too large ────────────────────────────────────────────────────────

  @Test
  fun fileTooLargeReturns400() = runBlocking {
    val oversized = ByteArray(MAX_FILE_SIZE_BYTES.toInt() + 1)
    val result = handler.handle(
      fileBytes = oversized,
      fields = emptyMap(),
      contentLength = oversized.size.toLong(),
      model = audioModel(),
    )
    assertBadRequest(result, "File too large")
  }

  // ── Unsupported response_format ───────────────────────────────────────────

  @Test
  fun unsupportedSrtFormatReturns400() = runBlocking {
    val wavBytes = buildMinimalWav()
    val result = handler.handle(
      fileBytes = wavBytes,
      fields = mapOf("response_format" to "srt"),
      contentLength = wavBytes.size.toLong(),
      model = audioModel(),
    )
    assertBadRequest(result, "srt")
  }

  @Test
  fun unsupportedVttFormatReturns400() = runBlocking {
    val wavBytes = buildMinimalWav()
    val result = handler.handle(
      fileBytes = wavBytes,
      fields = mapOf("response_format" to "vtt"),
      contentLength = wavBytes.size.toLong(),
      model = audioModel(),
    )
    assertBadRequest(result, "vtt")
  }

  // ── Invalid response_format ───────────────────────────────────────────────

  @Test
  fun invalidResponseFormatReturns400() = runBlocking {
    val wavBytes = buildMinimalWav()
    val result = handler.handle(
      fileBytes = wavBytes,
      fields = mapOf("response_format" to "xml"),
      contentLength = wavBytes.size.toLong(),
      model = audioModel(),
    )
    assertBadRequest(result, "Invalid response_format")
  }

  // ── Model without audio support ───────────────────────────────────────────

  @Test
  fun nonAudioModelReturns400() = runBlocking {
    val wavBytes = buildMinimalWav()
    val result = handler.handle(
      fileBytes = wavBytes,
      fields = emptyMap(),
      contentLength = wavBytes.size.toLong(),
      model = nonAudioModel(),
    )
    assertBadRequest(result, "does not support audio")
  }

  // ── Unsupported audio format ──────────────────────────────────────────────

  @Test
  fun unknownAudioFormatReturns400() = runBlocking {
    val garbage = ByteArray(100) { 0x42 }
    val result = handler.handle(
      fileBytes = garbage,
      fields = emptyMap(),
      contentLength = garbage.size.toLong(),
      model = audioModel(),
    )
    assertBadRequest(result, "Unsupported audio format")
  }

  // ── Successful transcription (json format) ────────────────────────────────

  @Test
  fun successfulTranscriptionReturnsJsonResponse() = runBlocking {
    val wavBytes = buildMinimalWav()
    coEvery { inferenceRunner.runLlm(
      model = any(),
      prompt = any(),
      requestId = any(),
      endpoint = any(),
      timeoutSeconds = any(),
      images = any(),
      audioClips = any(),
      eagerVisionInit = any(),
      logId = any(),
      configSnapshot = any(),
      prefs = any(),
      suppressPerModelSystem = any(),
      enableThinkingOverride = any(),
      maxOutputToken = any(),
    ) } returns LlmRunResult("Hello world", null)

    val result = handler.handle(
      fileBytes = wavBytes,
      fields = emptyMap(),
      contentLength = wavBytes.size.toLong(),
      model = audioModel(),
      prefs = RequestPrefsSnapshot(),
    )
    assertEquals(200, result.statusCode)
    val json = (result as HttpResponse.Json).body
    assertTrue(json.contains("Hello world"))
    coVerify(exactly = 1) {
      inferenceRunner.runLlm(
        model = any(),
        prompt = any(),
        requestId = any(),
        endpoint = "/v1/audio/transcriptions",
        timeoutSeconds = any(),
        images = any(),
        audioClips = any(),
        eagerVisionInit = any(),
        logId = any(),
        configSnapshot = any(),
        prefs = any(),
        suppressPerModelSystem = true,
        enableThinkingOverride = false,
        maxOutputToken = null,
      )
    }
  }

  @Test
  fun verboseJsonReportsActualWavDurationInsteadOfInferenceTime() = runBlocking {
    // 16000 Hz, 1 channel, 16-bit PCM: 32000 bytes = 1.0s audio duration.
    val oneSecondWav = buildMinimalWav(sampleCount = 16000)
    // Make inference wall-clock appear to take 9.5 seconds to prove duration comes from WAV header.
    every { SystemClock.elapsedRealtime() } returnsMany listOf(1000L, 1000L, 1000L, 1000L, 10500L, 10500L)
    coEvery { inferenceRunner.runLlm(
      model = any(),
      prompt = any(),
      requestId = any(),
      endpoint = any(),
      timeoutSeconds = any(),
      images = any(),
      audioClips = any(),
      eagerVisionInit = any(),
      logId = any(),
      configSnapshot = any(),
      prefs = any(),
      suppressPerModelSystem = any(),
      enableThinkingOverride = any(),
      maxOutputToken = any(),
    ) } returns LlmRunResult("One second of speech", null)

    val result = handler.handle(
      fileBytes = oneSecondWav,
      fields = mapOf("response_format" to "verbose_json", "language" to "en"),
      contentLength = oneSecondWav.size.toLong(),
      model = audioModel(),
      prefs = RequestPrefsSnapshot(),
    )
    assertEquals(200, result.statusCode)
    val body = (result as HttpResponse.Json).body
    assertTrue("Expected WAV duration 1.0 in verbose_json, got: $body", body.contains(""""duration":1.0"""))
    assertFalse("Must not report 9.5s inference wall time as audio duration", body.contains("9.5"))
  }

  // ── Successful transcription strips thinking tags ─────────────────────────

  @Test
  fun successfulTranscriptionStripsThinkingTags() = runBlocking {
    val wavBytes = buildMinimalWav()
    coEvery { inferenceRunner.runLlm(
      model = any(),
      prompt = any(),
      requestId = any(),
      endpoint = any(),
      timeoutSeconds = any(),
      images = any(),
      audioClips = any(),
      eagerVisionInit = any(),
      logId = any(),
      configSnapshot = any(),
      prefs = any(),
      suppressPerModelSystem = any(),
      enableThinkingOverride = any(),
      maxOutputToken = any(),
    ) } returns LlmRunResult("<think>internal reasoning</think>Actual output", null)

    val result = handler.handle(
      fileBytes = wavBytes,
      fields = emptyMap(),
      contentLength = wavBytes.size.toLong(),
      model = audioModel(),
      prefs = RequestPrefsSnapshot(),
    )
    assertEquals(200, result.statusCode)
    val json = (result as HttpResponse.Json).body
    assertTrue(json.contains("Actual output"))
    assertFalse(json.contains("<think>"))
  }

  // ── Text response format ──────────────────────────────────────────────────

  @Test
  fun textResponseFormatReturnsPlainText() = runBlocking {
    val wavBytes = buildMinimalWav()
    coEvery { inferenceRunner.runLlm(
      model = any(),
      prompt = any(),
      requestId = any(),
      endpoint = any(),
      timeoutSeconds = any(),
      images = any(),
      audioClips = any(),
      eagerVisionInit = any(),
      logId = any(),
      configSnapshot = any(),
      prefs = any(),
      suppressPerModelSystem = any(),
      enableThinkingOverride = any(),
      maxOutputToken = any(),
    ) } returns LlmRunResult("Plain text output", null)

    val result = handler.handle(
      fileBytes = wavBytes,
      fields = mapOf("response_format" to "text"),
      contentLength = wavBytes.size.toLong(),
      model = audioModel(),
      prefs = RequestPrefsSnapshot(),
    )
    assertEquals(200, result.statusCode)
    assertTrue(result is HttpResponse.PlainText)
    assertEquals("Plain text output", (result as HttpResponse.PlainText).body)
  }

  // ── Inference error ───────────────────────────────────────────────────────

  @Test
  fun inferenceErrorReturnsErrorResponse() = runBlocking {
    val wavBytes = buildMinimalWav()

    mockkStatic("com.ollitert.llm.server.service.http.EndpointUtilsKt")
    every { handleBlockingInferenceError(any(), any(), any()) } returns
      httpInternalError("Model inference failed")

    coEvery { inferenceRunner.runLlm(
      model = any(),
      prompt = any(),
      requestId = any(),
      endpoint = any(),
      timeoutSeconds = any(),
      images = any(),
      audioClips = any(),
      eagerVisionInit = any(),
      logId = any(),
      configSnapshot = any(),
      prefs = any(),
      suppressPerModelSystem = any(),
      enableThinkingOverride = any(),
      maxOutputToken = any(),
    ) } returns LlmRunResult(null, "timeout")

    val result = handler.handle(
      fileBytes = wavBytes,
      fields = emptyMap(),
      contentLength = wavBytes.size.toLong(),
      model = audioModel(),
      prefs = RequestPrefsSnapshot(),
    )
    assertEquals(500, result.statusCode)
  }

  @Test
  fun textFromTheClientStaysOutOfTheDiagnosticLog() = runBlocking {
    val wavBytes = buildMinimalWav()
    coEvery { inferenceRunner.runLlm(
      model = any(),
      prompt = any(),
      requestId = any(),
      endpoint = any(),
      timeoutSeconds = any(),
      images = any(),
      audioClips = any(),
      eagerVisionInit = any(),
      logId = any(),
      configSnapshot = any(),
      prefs = any(),
      suppressPerModelSystem = any(),
      enableThinkingOverride = any(),
      maxOutputToken = any(),
    ) } returns LlmRunResult("private answer", null)
    val messages = mutableListOf<String>()
    val loggableMessages = mutableListOf<String?>()
    val bodies = mutableListOf<String?>()
    val safeDetails = mutableListOf<String?>()
    every {
      RequestLogStore.addEvent(capture(messages), any(), any(), any(), captureNullable(bodies), captureNullable(safeDetails), any(), captureNullable(loggableMessages))
    } returns Unit

    handler.handle(
      fileBytes = wavBytes,
      fields = mapOf("prompt" to "private context", "language" to "private, language", "model" to "private model"),
      contentLength = wavBytes.size.toLong(),
      model = audioModel(),
      prefs = RequestPrefsSnapshot(
        verboseDebug = true,
        sttTranscriptionPromptEnabled = true,
        sttTranscriptionPromptText = "private instruction",
      ),
    )

    val loggedMessages = messages.zip(loggableMessages) { message, loggable -> loggable ?: message }
    val diagnosticText = (loggedEvents + loggedMessages + safeDetails.filterNotNull()).joinToString("\n")
    assertFalse(diagnosticText, "private" in diagnosticText)
    assertTrue(diagnosticText, "WAV: 1ch" in diagnosticText)
    assertTrue("$messages", messages.any { "lang=private, language" in it })
    assertTrue("$bodies", bodies.any { "Client prompt: private context" in it.orEmpty() })
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private fun assertBadRequest(response: HttpResponse, expectedSubstring: String) {
    assertEquals(400, response.statusCode)
    val body = (response as HttpResponse.Json).body
    assertTrue(
      "Expected body to contain '$expectedSubstring' but was: $body",
      body.contains(expectedSubstring),
    )
  }

  private fun buildMinimalWav(sampleCount: Int = 1): ByteArray {
    val dataSize = sampleCount * 2
    val fileSize = 36 + dataSize
    val buffer = java.nio.ByteBuffer.allocate(44 + dataSize)
      .order(java.nio.ByteOrder.LITTLE_ENDIAN)
    buffer.put("RIFF".toByteArray())
    buffer.putInt(fileSize)
    buffer.put("WAVE".toByteArray())
    buffer.put("fmt ".toByteArray())
    buffer.putInt(16)
    buffer.putShort(1) // PCM
    buffer.putShort(1) // mono
    buffer.putInt(16000) // sample rate
    buffer.putInt(32000) // byte rate
    buffer.putShort(2) // block align
    buffer.putShort(16) // bits per sample
    buffer.put("data".toByteArray())
    buffer.putInt(dataSize)
    repeat(sampleCount) { buffer.putShort(0) }
    return buffer.array()
  }
}
