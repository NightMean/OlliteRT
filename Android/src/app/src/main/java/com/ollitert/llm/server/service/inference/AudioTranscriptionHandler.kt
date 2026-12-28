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

internal const val MAX_FILE_SIZE_BYTES = 50_000_000L
private const val TAG = "OlliteRT.AudioSTT"
private val CLIENT_LABEL = Regex("[A-Za-z0-9._:/-]{1,100}")

internal fun parseTranscriptionTemperature(value: String?): Double? {
  if (value.isNullOrBlank()) return null
  val parsed = value.toDoubleOrNull()
  if (parsed == null || !parsed.isFinite()) throw ConfigFieldException("temperature", "finite number")
  return parsed
}

/** The diagnostic log is shared in public, and a client can send any text as a language or model name. */
private fun safeClientLabel(text: String): String =
  if (CLIENT_LABEL.matches(text)) text else "unknown (${text.length} characters)"

/**
 * Handles POST /v1/audio/transcriptions — OpenAI Whisper-compatible endpoint.
 *
 * Accepts pre-parsed multipart data: fileBytes from the "file" part, fields for
 * all other form fields (model, language, prompt, temperature, response_format).
 * Content-Length checking and multipart parsing happen in the caller (KtorServer)
 * before this method is invoked. Passes audio directly to the LiteRT SDK via
 * Content.AudioBytes — the model natively processes audio without prompt engineering.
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

    if (fileBytes == null) {
      return httpBadRequest("Missing required 'file' field in multipart form data.")
    }

    if (fileBytes.isEmpty()) {
      return httpBadRequest("Uploaded audio file is empty.")
    }

    if (fileBytes.size > MAX_FILE_SIZE_BYTES) {
      return httpBadRequest("File too large (${fileBytes.size / 1_000_000}MB). Maximum: ${MAX_FILE_SIZE_BYTES / 1_000_000}MB.")
    }

    val language = fields["language"]?.takeIf { it.isNotBlank() }
    val prompt = fields["prompt"]?.takeIf { it.isNotBlank() }
    val temperatureStr = fields["temperature"]?.takeIf { it.isNotBlank() }
    val temperature = try {
      parseTranscriptionTemperature(temperatureStr)
    } catch (e: ConfigFieldException) {
      return httpBadRequest(e.message ?: "Invalid temperature: expected a finite number", e)
    }
    val responseFormat = fields["response_format"]?.takeIf { it.isNotBlank() } ?: "json"

    // srt/vtt require word-level timestamps — LiteRT returns raw text without timing data
    if (responseFormat in TranscriptionFormatter.UNSUPPORTED_FORMATS) {
      return httpBadRequest("response_format '$responseFormat' requires word-level timing which the LiteRT runtime does not provide. Use json, text, or verbose_json.")
    }

    if (responseFormat !in TranscriptionFormatter.VALID_FORMATS) {
      return httpBadRequest("Invalid response_format '$responseFormat'. Supported: json, text, verbose_json.")
    }

    val requestedModel = fields["model"]

    if (requestedModel != null) {
      Log.d(TAG, "Client requested model='$requestedModel', using active model='${model.name}'")
    }

    // Log the request body summary for the Logs tab
    captureBody(buildString {
      append("multipart/form-data: file=${fileBytes.size} bytes")
      if (language != null) append(", language=$language")
      if (prompt != null) append(", prompt=${prompt.take(50)}")
      if (temperatureStr != null) append(", temperature=$temperatureStr")
      append(", response_format=$responseFormat")
      if (requestedModel != null) append(", model=$requestedModel")
    })

    // Validate model supports audio
    if (!model.llmSupportAudio) {
      return httpBadRequest("The active model '${model.name}' does not support audio input. Load a model with audio capability (e.g. Gemma 4).")
    }

    // Read and preprocess audio
    val preprocessStart = SystemClock.elapsedRealtime()
    val audioBytes: ByteArray
    val format: AudioFormat
    val rawSize: Long = fileBytes.size.toLong()
    var wavInfo: AudioPreprocessor.WavInfo? = null
    var downmixed = false
    try {
      format = AudioPreprocessor.detectFormat(fileBytes)
      if (format == AudioFormat.UNKNOWN) {
        return httpBadRequest("Unsupported audio format. Supported: wav, mp3, ogg, flac.")
      }
      if (format == AudioFormat.WAV) {
        wavInfo = AudioPreprocessor.inspectWav(fileBytes)
        downmixed = (wavInfo?.channels ?: 0) > 1
      }
      audioBytes = AudioPreprocessor.ensureMono(fileBytes, format)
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
    logEvent("request_start id=$requestId logId=$logId endpoint=/v1/audio/transcriptions audioBytes=${audioBytes.size} model=${requestedModel?.let(::safeClientLabel)} resolved=${model.name}")
    val inferenceStart = SystemClock.elapsedRealtime()
    val (rawOutput, llmError) = inferenceRunner.runLlm(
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

    if (rawOutput == null) {
      return handleBlockingInferenceError(llmError, logId, context)
    }

    // Some models write thinking tags into the answer itself.
    val text = stripThinkingTags(rawOutput).trim()

    // Log transcription event
    val formatLabel = format.name.lowercase()
    val fileSizeKb = fileBytes.size / 1024
    val sizeLabel = if (fileSizeKb >= 1024) {
      String.format(java.util.Locale.US, "%.1fMB", fileSizeKb / 1024.0)
    } else {
      "${fileSizeKb}KB"
    }
    val durationSec = String.format(java.util.Locale.US, "%.1f", elapsedMs / 1000.0)
    val forcedTag = if (useTranscriptionPrompt) ", forced" else ""
    val eventMessage = if (language != null) {
      "Audio transcription: ${model.name} (lang=${safeClientLabel(language)}, $formatLabel, $sizeLabel, ${durationSec}s$forcedTag)"
    } else {
      "Audio transcription: ${model.name} ($formatLabel, $sizeLabel, ${durationSec}s$forcedTag)"
    }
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
      eventMessage,
      modelName = model.name,
      category = EventCategory.MODEL,
      body = eventBody,
    )

    if (prefs.verboseDebug) {
      val debugText = buildString {
        appendLine("Format: ${formatLabel.uppercase()}, ${rawSize} bytes → ${audioBytes.size} bytes")
        if (wavInfo != null) {
          appendLine("WAV: ${wavInfo.channels}ch, ${wavInfo.sampleRate}Hz, ${wavInfo.bitsPerSample}-bit")
        }
        if (downmixed) appendLine("Stereo → mono downmix applied")
        appendLine("Force transcription: ${if (useTranscriptionPrompt) "on" else "off"}")
        appendLine("Response format: $responseFormat")
        if (language != null) appendLine("Language: $language")
        if (prompt != null) appendLine("Client prompt: $prompt")
        if (temperature != null) appendLine("Temperature: $temperature")
        appendLine("Hint text: ${hintText.ifEmpty { "(none)" }}")
        append("Timing: prep ${preprocessMs}ms, inference ${inferenceMs}ms, total ${elapsedMs}ms")
      }
      RequestLogStore.addEvent(
        "Audio transcription debug",
        level = LogLevel.DEBUG,
        modelName = model.name,
        category = EventCategory.MODEL,
        body = debugText,
      )
    }

    // Report actual WAV PCM duration when available; compressed formats have no cheap header duration.
    val audioDurationSeconds = wavInfo?.durationSeconds ?: 0.0

    val responseBody = when (responseFormat) {
      "text" -> TranscriptionFormatter.toText(text)
      "verbose_json" -> TranscriptionFormatter.toVerboseJson(text, language, audioDurationSeconds)
      else -> TranscriptionFormatter.toJson(text)
    }

    captureResponse(responseBody)

    return when (responseFormat) {
      "text" -> HttpResponse.PlainText(200, "text/plain; charset=utf-8", responseBody)
      else -> httpOkJson(responseBody)
    }
  }

  companion object {
    private val THINKING_TAG_REGEX = Regex("""<think>.*?</think>""", RegexOption.DOT_MATCHES_ALL)

    private fun stripThinkingTags(text: String): String =
      text.replace(THINKING_TAG_REGEX, "")

  }
}
