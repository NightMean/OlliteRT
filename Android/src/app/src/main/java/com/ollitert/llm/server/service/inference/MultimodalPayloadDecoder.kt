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

internal const val MAX_MEDIA_ITEMS_PER_REQUEST = 16
internal const val MAX_REQUEST_MEDIA_BYTES = MAX_FILE_SIZE_BYTES

/** The index of the first message that the model did not answer yet. */
internal fun currentTurnStart(messages: List<ChatMessage>): Int =
  // Some clients end with the start of the answer. The question before it is still the current turn.
  messages.dropLastWhile { it.role == "assistant" }.indexOfLast { it.role == "assistant" } + 1

/**
 * Result of validating/sanitizing historical multimodal turns along with the already-decoded
 * payloads, so valid historical media does not have to be base64-decoded a second time.
 */
internal data class PreparedMultimodalMessages(
  val messages: List<ChatMessage>,
  val decodedImages: Map<String, ByteArray> = emptyMap(),
  val decodedAudio: Map<String, ByteArray> = emptyMap(),
)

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
  private val maxMediaBytes: Long = MAX_REQUEST_MEDIA_BYTES,
  private val maxMediaItems: Int = MAX_MEDIA_ITEMS_PER_REQUEST,
  private val base64Decoder: (String) -> ByteArray = { Base64.decode(it, Base64.DEFAULT) },
) {

  /**
   * Decodes base64 image data URIs from chat messages into raw byte arrays for multimodal
   * inference. The LiteRT SDK's Content.ImageBytes accepts raw bytes and detects the format
   * (JPEG, PNG, WebP) from magic bytes in the native layer — no Bitmap intermediate needed.
   * Expected format: `data:image/jpeg;base64,/9j/4AAQ...`
   */
  @Throws(InvalidMediaException::class)
  fun decodeImageDataUris(
    messages: List<ChatMessage>,
    cachedImages: Map<String, ByteArray> = emptyMap(),
  ): List<ByteArray> = decodeMediaPayloads(
    messages = messages,
    includeImages = true,
    includeAudio = false,
    prepared = if (cachedImages.isEmpty()) null else PreparedMultimodalMessages(messages, decodedImages = cachedImages),
  ).first

  /**
   * Decodes both images and audio for [messages] in a single pass, reusing any valid payloads
   * already decoded by [prepareUnusableOldMedia] and enforcing shared count and total-byte caps.
   */
  @Throws(InvalidMediaException::class)
  fun decodeMediaPayloads(
    messages: List<ChatMessage>,
    includeImages: Boolean,
    includeAudio: Boolean,
    prepared: PreparedMultimodalMessages? = null,
  ): Pair<List<ByteArray>, List<ByteArray>> {
    val imageUris = if (includeImages) PromptBuilder.extractImageDataUris(messages) else emptyList()
    val audioData = if (includeAudio) PromptBuilder.extractAudioData(messages) else emptyList()
    val totalItems = imageUris.size + audioData.size
    if (totalItems > maxMediaItems) {
      throw InvalidMediaException(
        "Too many media attachments ($totalItems). Maximum allowed per request: $maxMediaItems.",
      )
    }

    var remainingBytes = maxMediaBytes
    val images = imageUris.map { uri ->
      decodeMedia("image") {
        val bytes = prepared?.decodedImages?.get(uri) ?: imageBytes(uri, remainingBytes)
        consumeMediaBudget(bytes.size.toLong(), remainingBytes)
        remainingBytes -= bytes.size.toLong()
        bytes
      }
    }
    val audioClips = audioData.map { data ->
      decodeMedia("audio") {
        val bytes = prepared?.decodedAudio?.get(data) ?: audioBytes(data, remainingBytes)
        consumeMediaBudget(bytes.size.toLong(), remainingBytes)
        remainingBytes -= bytes.size.toLong()
        bytes
      }
    }
    return images to audioClips
  }

  private fun imageBytes(uri: String, maxAllowedBytes: Long): ByteArray {
    val trimmed = uri.trim()
    // The decoder skips characters that are not base64, so a link would become random bytes.
    if (!trimmed.startsWith("data:", ignoreCase = true) && ':' in trimmed) {
      throw InvalidMediaException("Image links are not supported. Send the image as a base64 data URI (data:image/jpeg;base64,...)")
    }
    val payload = trimmed.substringAfter(',')
    checkEncodedSizeEstimate(payload, maxAllowedBytes)
    return base64Decoder(toStandardBase64(payload)).also { bytes ->
      requireData(bytes)
      consumeMediaBudget(bytes.size.toLong(), maxAllowedBytes)
    }
  }

  /**
   * Decodes base64 audio data strings from `input_audio` content parts into raw byte arrays,
   * then ensures each clip is mono PCM (required by the LiteRT audio API).
   */
  @Throws(InvalidMediaException::class)
  fun decodeAudioData(
    dataStrings: List<String>,
    cachedAudio: Map<String, ByteArray> = emptyMap(),
  ): List<ByteArray> {
    if (dataStrings.size > maxMediaItems) {
      throw InvalidMediaException(
        "Too many media attachments (${dataStrings.size}). Maximum allowed per request: $maxMediaItems.",
      )
    }
    var remainingBytes = maxMediaBytes
    return dataStrings.map { data ->
      decodeMedia("audio") {
        val bytes = cachedAudio[data] ?: audioBytes(data, remainingBytes)
        consumeMediaBudget(bytes.size.toLong(), remainingBytes)
        remainingBytes -= bytes.size.toLong()
        bytes
      }
    }
  }

  private fun audioBytes(data: String, maxAllowedBytes: Long): ByteArray {
    checkEncodedSizeEstimate(data, maxAllowedBytes)
    val bytes = base64Decoder(toStandardBase64(data))
    consumeMediaBudget(bytes.size.toLong(), maxAllowedBytes)
    return AudioPreprocessor.ensureMono(bytes, AudioPreprocessor.detectFormat(bytes)).also { mono ->
      requireData(mono)
      consumeMediaBudget(mono.size.toLong(), maxAllowedBytes)
    }
  }

  /** Rejects oversized base64 payloads before allocating the decoded ByteArray. */
  private fun checkEncodedSizeEstimate(base64: String, maxAllowedBytes: Long) {
    // Count only significant base64 symbols (ignoring MIME whitespace and '=' padding)
    // so wrapped base64 near the limit is never falsely rejected while giant payloads fail fast.
    var significant = 0L
    for (ch in base64) {
      if (!ch.isWhitespace() && ch != '=') significant++
    }
    val estimatedBytes = (significant * 3L) / 4L
    if (estimatedBytes > maxAllowedBytes) {
      throw InvalidMediaException(
        "Media payload exceeds ${maxMediaBytes / 1_000_000}MB per-request limit.",
      )
    }
  }

  private fun consumeMediaBudget(sizeBytes: Long, remainingBytes: Long) {
    if (sizeBytes > remainingBytes) {
      throw InvalidMediaException(
        "Total media payload exceeds ${maxMediaBytes / 1_000_000}MB per-request limit.",
      )
    }
  }

  private fun toStandardBase64(data: String): String =
    if ('-' in data || '_' in data) data.replace('-', '+').replace('_', '/') else data

  private fun requireData(bytes: ByteArray) = require(bytes.isNotEmpty()) { "no data" }

  /**
   * Replaces unusable images and audio of earlier turns with a note, also when the model or the
   * endpoint cannot read them ([hasImages], [hasAudio]), or when there are too many for one request.
   * Caches valid decoded payloads so subsequent decoding in the same request avoids
   * base64-decoding them again.
   */
  fun prepareUnusableOldMedia(
    messages: List<ChatMessage>,
    hasImages: Boolean,
    hasAudio: Boolean,
  ): PreparedMultimodalMessages {
    val currentTurn = currentTurnStart(messages)
    val decodedImages = mutableMapOf<String, ByteArray>()
    val decodedAudio = mutableMapOf<String, ByteArray>()
    var cachedBytes = 0L
    fun canRead(part: ContentPart) = (part.type == "image_url" && hasImages) || (part.type == "input_audio" && hasAudio)
    // The newest images and audio matter most, so the oldest ones above the limit are not sent.
    val tooMany = messages.sumOf { it.content.parts.count(::canRead) } - maxMediaItems
    var oldMedia = 0

    val sanitized = messages.mapIndexed { index, message ->
      if (index >= currentTurn) return@mapIndexed message
      val parts = message.content.parts.map { part ->
        val isUsable = try {
          when {
            canRead(part) && oldMedia++ < tooMany -> false
            part.type == "image_url" && hasImages -> {
              val uri = part.image_url?.url.orEmpty()
              val bytes = decodedImages[uri] ?: imageBytes(uri, maxMediaBytes)
              if (uri !in decodedImages && cachedBytes + bytes.size <= maxMediaBytes) {
                decodedImages[uri] = bytes
                cachedBytes += bytes.size
              }
              true
            }
            part.type == "input_audio" && hasAudio -> {
              val data = part.input_audio?.data.orEmpty()
              val bytes = decodedAudio[data] ?: audioBytes(data, maxMediaBytes)
              if (data !in decodedAudio && cachedBytes + bytes.size <= maxMediaBytes) {
                decodedAudio[data] = bytes
                cachedBytes += bytes.size
              }
              true
            }
            else -> part.type != "image_url" && part.type != "input_audio"
          }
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
    if (tooMany > 0) Log.w(TAG, "The request has more than $maxMediaItems images and audio clips: $tooMany above the limit")
    return PreparedMultimodalMessages(sanitized, decodedImages, decodedAudio)
  }

  /**
   * Replaces unusable images and audio of earlier turns with a note. Clients send the complete
   * history with each request, so an error for old media would end the conversation.
   */
  fun replaceUnusableOldMedia(messages: List<ChatMessage>, hasImages: Boolean, hasAudio: Boolean): List<ChatMessage> =
    prepareUnusableOldMedia(messages, hasImages, hasAudio).messages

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
