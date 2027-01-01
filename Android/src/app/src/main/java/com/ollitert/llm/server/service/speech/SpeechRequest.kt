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

import com.ollitert.llm.server.data.model.MAX_SPEECH_SPEED
import com.ollitert.llm.server.data.model.MIN_SPEECH_SPEED
import com.ollitert.llm.server.service.http.invalidRequest
import com.ollitert.llm.server.service.http.textOf
import com.ollitert.llm.server.service.http.valueOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull

/** The limit of the OpenAI API. Clients divide a longer text into several requests. */
internal const val MAX_SPEECH_INPUT_CHARS = 4096

private const val PCM_FORMAT = "pcm"

/** Android cannot write MP3. Clients that ask for a compressed format also play WAV, so they get it instead of an error. */
private val FORMATS = listOf("wav", PCM_FORMAT, "mp3", "opus", "aac", "flac")

/** A checked request to /v1/audio/speech. */
internal class SpeechRequest(
  /** Without the marks that nobody can hear. Empty if nothing else was in the text, for example only an emoji. */
  val text: String,
  /** Can be a voice that the model does not have, because the API needs a voice in each request. */
  val voice: String?,
  val speed: Float?,
  /** Samples without a header. All other requests get a WAV file. */
  val isPcm: Boolean,
)

/** Throws an [com.ollitert.llm.server.service.http.InvalidRequestException] with a text for the client. */
internal fun parseSpeechRequest(json: Json, body: String): SpeechRequest {
  val root = json.parseToJsonElement(body) as? JsonObject ?: invalidRequest("The request body must be a JSON object.")
  val text = root.textOf("input").orEmpty()
  if (text.isBlank()) invalidRequest("'input' is missing or empty. Send the text to speak.")
  if (text.length > MAX_SPEECH_INPUT_CHARS) {
    invalidRequest("'input' has ${text.length} characters. The limit is $MAX_SPEECH_INPUT_CHARS. Send a long text in several requests.")
  }
  // The API also takes an object with the ID of an own voice.
  val voice = (root["voice"] as? JsonObject)?.textOf("id") ?: root.takeIf { it["voice"] !is JsonObject }?.textOf("voice")
  val speed = root.valueOf("speed")?.let { value ->
    (value as? JsonPrimitive)?.floatOrNull?.takeIf { it in MIN_SPEECH_SPEED..MAX_SPEECH_SPEED }
      ?: invalidRequest("'speed' must be a number from $MIN_SPEECH_SPEED to $MAX_SPEECH_SPEED.")
  }
  val format = root.textOf("response_format") ?: FORMATS.first()
  if (format !in FORMATS) invalidRequest("'response_format' must be one of ${FORMATS.joinToString()}. All except pcm give a WAV file.")
  if (root.textOf("stream_format") == "sse") invalidRequest("'stream_format' can only be 'audio'. This server sends the complete audio at once.")
  return SpeechRequest(spokenText(text), voice?.trim()?.takeIf { it.isNotEmpty() }, speed, isPcm = format == PCM_FORMAT)
}
