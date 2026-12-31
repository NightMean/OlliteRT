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

package com.ollitert.llm.server.service.inference

import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*
import com.ollitert.llm.server.service.http.*

import android.content.Context
import android.os.SystemClock
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.data.prefs.DEFAULT_STT_TRANSCRIPTION_PROMPT_TEXT
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.llmSupportAudio
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.ollitert.llm.server.service.speech.InvalidTranscriptionException
import com.ollitert.llm.server.service.speech.TranscriptionRequest

internal const val MAX_FILE_SIZE_BYTES = 50_000_000L
private const val TAG = "OlliteRT.AudioSTT"

internal fun parseTranscriptionTemperature(value: String?): Double? {
  if (value.isNullOrBlank()) return null
  val parsed = value.toDoubleOrNull()
  if (parsed == null || !parsed.isFinite()) throw ConfigFieldException("temperature", "finite number")
  return parsed
}

/**
 * Handles POST /v1/audio/transcriptions — OpenAI Whisper-compatible endpoint.
 *
 * Accepts pre-parsed multipart data: fileBytes from the "file" part, fields for
 * all other form fields (model, language, prompt, temperature, response_format).
 * Content-Length checking and multipart parsing happen in the caller (AudioRoutes)
 * before this method is invoked. Passes audio directly to the LiteRT SDK via
 * Content.AudioBytes, with an optional transcription prompt from the settings.
 */
class AudioTranscriptionHandler(
  private val context: Context,
  private val inferenceRunner: InferenceRunner,
  @Suppress("UNUSED_PARAMETER") modelLifecycle: ModelLifecycle,
  private val logEvent: (String) -> Unit,
  private val nextRequestId: () -> String,
) {

  suspend fun handle(
    fileBytes: ByteArray?,
    fields: Map<String, String>,
    contentLength: Long,
    model: Model,
    captureBody: (String) -> Unit = {},
    captureResponse: (String) -> Unit = {},
    logId: String? = null,
    prefs: RequestPrefsSnapshot = RequestPrefsSnapshot(),
  ): HttpResponse {
    val startMs = SystemClock.elapsedRealtime()

    val request = try {
      TranscriptionRequest.of(fileBytes, fields)
    } catch (e: InvalidTranscriptionException) {
      return e.response
    }
    val file = request.file
    val language = request.language
    val prompt = request.prompt
    val temperature = request.temperature
    val responseFormat = request.responseFormat
    val requestedModel = request.requestedModel

    if (requestedModel != null) {
      Log.d(TAG, "Client requested model='${BridgeUtils.safeClientLabel(requestedModel)}', using active model='${model.name}'")
    }

    captureBody(request.describe())

    // Validate model supports audio
    if (!model.llmSupportAudio) {
      return httpBadRequest("The active model '${model.name}' does not support audio input. Load a speech-to-text model, or a model with audio capability (e.g. Gemma 4).")
    }

    // Read and preprocess audio
    val preprocessStart = SystemClock.elapsedRealtime()
    val audioBytes: ByteArray
    val format: AudioFormat
    val rawSize: Long = file.size.toLong()
    var wavInfo: AudioPreprocessor.WavInfo? = null
    var downmixed = false
    try {
      format = AudioPreprocessor.detectFormat(file)
      if (format == AudioFormat.UNKNOWN) {
        return httpBadRequest("Unsupported audio format. Supported: wav, mp3, ogg, flac.")
      }
      if (format == AudioFormat.WAV) {
        wavInfo = AudioPreprocessor.inspectWav(file)
        downmixed = (wavInfo?.channels ?: 0) > 1
      }
      audioBytes = AudioPreprocessor.ensureMono(file, format)
    } catch (e: IllegalArgumentException) {
      return httpBadRequest(e.message ?: "Audio preprocessing failed.", e)
    }
    val preprocessMs = SystemClock.elapsedRealtime() - preprocessStart

    val useTranscriptionPrompt = prefs.sttTranscriptionPromptEnabled
    val hintText = buildString {
      if (useTranscriptionPrompt) {
        val customPrompt = prefs.sttTranscriptionPromptText
        append(customPrompt.ifBlank { DEFAULT_STT_TRANSCRIPTION_PROMPT_TEXT })
      }
      if (language != null) {
        if (isNotEmpty()) append("\n")
        append("Language: $language")
      }
      if (prompt != null) {
        if (isNotEmpty()) append("\n")
        append("Context: $prompt")
      }
    }

    val configSnapshot = resolveSamplerOverrides(model, prefs, temperature, topP = null, topK = null, maxTokens = null, seed = null, logId)

    // Run inference — suppress per-model chat system prompt and thinking channel so
    // transcription returns clean transcript text without chat persona or reasoning overhead.
    val requestId = nextRequestId()
    logEvent("request_start id=$requestId logId=$logId endpoint=/v1/audio/transcriptions audioBytes=${audioBytes.size} model=${requestedModel?.let(BridgeUtils::safeClientLabel)} resolved=${model.name}")
    val inferenceStart = SystemClock.elapsedRealtime()
    val result = inferenceRunner.runLlm(
      model = model,
      prompt = hintText,
      requestId = requestId,
      endpoint = "/v1/audio/transcriptions",
      timeoutSeconds = ServerPrefs.getTimeoutBlocking(context),
      audioClips = listOf(audioBytes),
      logId = logId,
      configSnapshot = configSnapshot,
      prefs = prefs,
      suppressPerModelSystem = true,
      enableThinkingOverride = false,
      maxOutputToken = null,
    )
    val inferenceMs = SystemClock.elapsedRealtime() - inferenceStart

    val elapsedMs = SystemClock.elapsedRealtime() - startMs

    val rawOutput = result.text ?: return handleBlockingInferenceError(result, logId, context)

    // Some models write thinking tags into the answer itself.
    val text = stripThinkingTags(rawOutput).trim()

    // Log transcription event
    val formatLabel = format.name.lowercase()
    val fileSizeKb = file.size / 1024
    val sizeLabel = if (fileSizeKb >= 1024) {
      String.format(java.util.Locale.US, "%.1fMB", fileSizeKb / 1024.0)
    } else {
      "${fileSizeKb}KB"
    }
    val durationSec = String.format(java.util.Locale.US, "%.1f", elapsedMs / 1000.0)
    val forcedTag = if (useTranscriptionPrompt) ", forced" else ""
    val loggableLanguage = language?.let(BridgeUtils::safeClientLabel)
    fun eventMessage(language: String?) =
      "Audio transcription: ${model.name} (${language?.let { "lang=$it, " }.orEmpty()}$formatLabel, $sizeLabel, ${durationSec}s$forcedTag)"
    val eventBody = buildJsonObject {
      put("type", "audio_transcription")
      if (useTranscriptionPrompt) {
        val customPrompt = prefs.sttTranscriptionPromptText
        put("server_prompt", customPrompt.ifBlank { DEFAULT_STT_TRANSCRIPTION_PROMPT_TEXT })
      }
      if (language != null) put("client_language", language)
      if (prompt != null) put("client_prompt", prompt)
      put("transcription", text)
    }.toString()
    RequestLogStore.addEvent(
      eventMessage(language),
      modelName = model.name,
      category = EventCategory.MODEL,
      body = eventBody,
      loggableMessage = eventMessage(loggableLanguage),
    )

    if (prefs.verboseDebug) {
      fun details(language: String?, withPrompts: Boolean) = buildString {
        appendLine("Format: ${formatLabel.uppercase()}, ${rawSize} bytes → ${audioBytes.size} bytes")
        if (wavInfo != null) {
          appendLine("WAV: ${wavInfo.channels}ch, ${wavInfo.sampleRate}Hz, ${wavInfo.bitsPerSample}-bit")
        }
        if (downmixed) appendLine("Stereo → mono downmix applied")
        appendLine("Force transcription: ${if (useTranscriptionPrompt) "on" else "off"}")
        appendLine("Response format: $responseFormat")
        if (language != null) appendLine("Language: $language")
        if (withPrompts && prompt != null) appendLine("Client prompt: $prompt")
        if (temperature != null) appendLine("Temperature: $temperature")
        if (withPrompts) appendLine("Hint text: ${hintText.ifEmpty { "(none)" }}")
        append("Timing: prep ${preprocessMs}ms, inference ${inferenceMs}ms, total ${elapsedMs}ms")
      }
      RequestLogStore.addEvent(
        "Audio transcription debug",
        level = LogLevel.DEBUG,
        modelName = model.name,
        category = EventCategory.MODEL,
        body = details(language, withPrompts = true),
        safeDetails = details(loggableLanguage, withPrompts = false),
      )
    }

    // Report actual WAV PCM duration when available; compressed formats have no cheap header duration.
    val audioDurationSeconds = wavInfo?.durationSeconds ?: 0.0

    val response = request.render(text, audioDurationSeconds)
    captureResponse(response.bodyText.orEmpty())
    return response
  }

  companion object {
    private val THINKING_TAG_REGEX = Regex("""<think>.*?</think>""", RegexOption.DOT_MATCHES_ALL)

    private fun stripThinkingTags(text: String): String =
      text.replace(THINKING_TAG_REGEX, "")

  }
}
