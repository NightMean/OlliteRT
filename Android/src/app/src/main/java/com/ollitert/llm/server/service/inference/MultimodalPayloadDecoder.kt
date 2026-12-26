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

import android.content.Context
import android.util.Base64
import android.util.Log
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_SHORT_CHARS
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.service.http.ChatContent
import com.ollitert.llm.server.service.http.ChatMessage
import com.ollitert.llm.server.service.http.ContentPart

/** An image or audio clip of the request cannot be used. The message is for the client. */
internal class InvalidMediaException(message: String) : IllegalArgumentException(message)

/**
 * Decodes multimodal request payloads (base64 image data URIs and audio clips from
 * chat messages) into raw bytes for multimodal inference.
 *
 * Extracted from [ModelLifecycle] — payload decoding is per-request preparation,
 * not engine/model lifecycle state.
 */
internal class MultimodalPayloadDecoder(
  private val context: Context,
  /** Resolves the active model name for diagnostic log events at decode time. */
  private val activeModelName: () -> String?,
) {

  /**
   * Decodes base64 image data URIs from chat messages into raw byte arrays for multimodal
   * inference. The LiteRT SDK's Content.ImageBytes accepts raw bytes and detects the format
   * (JPEG, PNG, WebP) from magic bytes in the native layer — no Bitmap intermediate needed.
   * Expected format: `data:image/jpeg;base64,/9j/4AAQ...`
   */
  @Throws(InvalidMediaException::class)
  fun decodeImageDataUris(messages: List<ChatMessage>): List<ByteArray> =
    PromptBuilder.extractImageDataUris(messages).map { uri -> decodeMedia("image") { imageBytes(uri) } }

  private fun imageBytes(uri: String): ByteArray {
    val trimmed = uri.trim()
    // The decoder skips characters that are not base64, so a link would become random bytes.
    if (!trimmed.startsWith("data:", ignoreCase = true) && ':' in trimmed) {
      throw InvalidMediaException("Image links are not supported. Send the image as a base64 data URI (data:image/jpeg;base64,...)")
    }
    return Base64.decode(toStandardBase64(trimmed.substringAfter(',')), Base64.DEFAULT).also(::requireData)
  }

  /**
   * Decodes base64 audio data strings from `input_audio` content parts into raw byte arrays,
   * then ensures each clip is mono PCM (required by the LiteRT audio API).
   */
  @Throws(InvalidMediaException::class)
  fun decodeAudioData(dataStrings: List<String>): List<ByteArray> =
    dataStrings.map { data -> decodeMedia("audio") { audioBytes(data) } }

  private fun audioBytes(data: String): ByteArray {
    val bytes = Base64.decode(toStandardBase64(data), Base64.DEFAULT)
    return AudioPreprocessor.ensureMono(bytes, AudioPreprocessor.detectFormat(bytes)).also(::requireData)
  }

  private fun toStandardBase64(data: String): String =
    if ('-' in data || '_' in data) data.replace('-', '+').replace('_', '/') else data

  private fun requireData(bytes: ByteArray) = require(bytes.isNotEmpty()) { "no data" }

  /**
   * Replaces unusable images and audio of earlier turns with a note. Clients send the complete
   * history with each request, so an error for old media would end the conversation.
   */
  fun replaceUnusableOldMedia(messages: List<ChatMessage>, hasImages: Boolean, hasAudio: Boolean): List<ChatMessage> {
    val lastAnswer = messages.indexOfLast { it.role == "assistant" }
    return messages.mapIndexed { index, message ->
      if (index > lastAnswer) return@mapIndexed message
      val parts = message.content.parts.map { part ->
        val isUsable = try {
          if (hasImages && part.type == "image_url") part.image_url?.let { imageBytes(it.url) }
          if (hasAudio && part.type == "input_audio") part.input_audio?.let { audioBytes(it.data) }
          true
        } catch (e: IllegalArgumentException) {
          Log.w(TAG, "Unusable ${part.type} in an earlier message", e)
          false
        }
        if (isUsable) part else ContentPart(type = "text", text = "[${if (part.type == "image_url") "image" else "audio"} not available]")
      }
      if (parts == message.content.parts) return@mapIndexed message
      val text = parts.filter { it.type == "text" }.mapNotNull { it.text }.joinToString(" ")
      message.copy(content = ChatContent(text = text, parts = parts))
    }
  }

  /** Without an error, the model would answer as if the client had not sent the [kind]. */
  private fun decodeMedia(kind: String, decode: () -> ByteArray): ByteArray = try {
    decode()
  } catch (e: IllegalArgumentException) {
    Log.w(TAG, "Failed to decode $kind data", e)
    val reason = e.message?.take(LOG_ERROR_PREVIEW_SHORT_CHARS) ?: context.getString(R.string.error_unknown)
    RequestLogStore.addEvent(
      "Failed to decode $kind: $reason",
      level = LogLevel.ERROR,
      modelName = activeModelName(),
      category = EventCategory.SERVER,
    )
    throw e as? InvalidMediaException ?: InvalidMediaException("Invalid $kind data: $reason")
  }

  companion object {
    private const val TAG = "OlliteRT.Multimodal"
  }
}
