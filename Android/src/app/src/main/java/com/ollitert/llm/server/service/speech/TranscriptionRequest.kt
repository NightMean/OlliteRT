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

import com.ollitert.llm.server.service.http.ConfigFieldException
import com.ollitert.llm.server.service.http.HttpResponse
import com.ollitert.llm.server.service.http.httpBadRequest
import com.ollitert.llm.server.service.http.httpOkJson
import com.ollitert.llm.server.service.inference.MAX_FILE_SIZE_BYTES
import com.ollitert.llm.server.service.inference.TranscriptionFormatter
import com.ollitert.llm.server.service.inference.parseTranscriptionTemperature

private const val PROMPT_PREVIEW_CHARS = 50

/** The request cannot be answered. The client gets [response]. */
internal class InvalidTranscriptionException(val response: HttpResponse.Json) : IllegalArgumentException("Invalid transcription request")

/** A checked upload to /v1/audio/transcriptions. */
internal class TranscriptionRequest(
  val file: ByteArray,
  val language: String?,
  val prompt: String?,
  val temperature: Double?,
  val responseFormat: String,
  val requestedModel: String?,
) {
  /** The upload in the Logs. */
  fun describe(): String = buildString {
    append("multipart/form-data: file=${file.size} bytes")
    if (language != null) append(", language=$language")
    if (prompt != null) append(", prompt=${prompt.take(PROMPT_PREVIEW_CHARS)}")
    if (temperature != null) append(", temperature=$temperature")
    append(", response_format=$responseFormat")
    if (requestedModel != null) append(", model=$requestedModel")
  }

  fun render(text: String, durationSeconds: Double): HttpResponse = when (responseFormat) {
    "text" -> HttpResponse.PlainText(200, "text/plain; charset=utf-8", TranscriptionFormatter.toText(text))
    "verbose_json" -> httpOkJson(TranscriptionFormatter.toVerboseJson(text, language, durationSeconds))
    else -> httpOkJson(TranscriptionFormatter.toJson(text))
  }

  companion object {
    /** Throws an [InvalidTranscriptionException]. */
    fun of(file: ByteArray?, fields: Map<String, String>): TranscriptionRequest {
      fun field(name: String) = fields[name]?.takeIf { it.isNotBlank() }
      if (file == null) throw invalid(httpBadRequest("Missing required 'file' field in multipart form data."))
      if (file.isEmpty()) throw invalid(httpBadRequest("Uploaded audio file is empty."))
      if (file.size > MAX_FILE_SIZE_BYTES) {
        throw invalid(httpBadRequest("File too large (${file.size / 1_000_000}MB). Maximum: ${MAX_FILE_SIZE_BYTES / 1_000_000}MB."))
      }
      val temperature = try {
        parseTranscriptionTemperature(field("temperature"))
      } catch (e: ConfigFieldException) {
        throw invalid(httpBadRequest(e.message ?: "Invalid temperature: expected a finite number", e))
      }
      val format = field("response_format") ?: "json"
      // srt and vtt need the time of each word, which the runtime does not give.
      if (format in TranscriptionFormatter.UNSUPPORTED_FORMATS) {
        throw invalid(
          httpBadRequest(
            "response_format '$format' requires word-level timing which the LiteRT runtime does not provide. " +
              "Use json, text, or verbose_json.",
          ),
        )
      }
      if (format !in TranscriptionFormatter.VALID_FORMATS) {
        throw invalid(httpBadRequest(format) { "Invalid response_format '$it'. Supported: json, text, verbose_json." })
      }
      return TranscriptionRequest(file, field("language"), field("prompt"), temperature, format, field("model"))
    }

    private fun invalid(response: HttpResponse.Json) = InvalidTranscriptionException(response)
  }
}
