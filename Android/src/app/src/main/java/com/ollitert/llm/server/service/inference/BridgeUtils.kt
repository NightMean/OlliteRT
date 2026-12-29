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

import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*
import com.ollitert.llm.server.service.http.*

import com.ollitert.llm.server.common.humanReadableSize
import com.ollitert.llm.server.data.prefs.BASE64_COMPACT_THRESHOLD_CHARS
import com.ollitert.llm.server.diagnostics.removeSecrets

object BridgeUtils {
  private val NON_ALPHANUMERIC_REGEX = Regex("[^a-z0-9]")
  private const val MAX_CLIENT_PROGRAM_CHARS = 200
  private val CLIENT_LABEL = Regex("[A-Za-z0-9._:/-]{1,100}")

  /** A client can send its key in the wrong place: a long random part, a UUID, or a known start. */
  private val KEY_IN_LABEL =
    Regex("(?=[A-Za-z]{0,23}[0-9])[A-Za-z0-9]{24}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-|(?:^|[^\\w.-])(?:sk-|AIza)")

  /** An email address or a login, also with an encoded @. */
  private val ADDRESS = Regex("@|%40")
  private val WORD = Regex("[^\\s/]+")

  fun normalizeModelKey(value: String): String =
    value.lowercase().replace(NON_ALPHANUMERIC_REGEX, "")

  /**
   * The diagnostic log is shared in public, and a client can send any text as a name. [normalizeModelKey]
   * ignores most characters, so also a model name that the server accepts can contain other text.
   */
  fun safeClientLabel(text: String?): String =
    if (text == null || (CLIENT_LABEL.matches(text) && KEY_IN_LABEL !in text)) text.toString() else "unknown (${text.length} characters)"

  /** What a client says about itself (User-Agent): its programs and versions, without the words that can be private. */
  fun safeClientProgram(userAgent: String?): String =
    // The links and tokens first, because the removal of a word can hide where they start.
    WORD.replace(removeSecrets(userAgent.orEmpty())) { if (ADDRESS in it.value || KEY_IN_LABEL in it.value) "…" else it.value }
      .take(MAX_CLIENT_PROGRAM_CHARS)

  fun resolveRequestedModelId(requested: String?): String {
    if (requested.isNullOrBlank()) return "local"
    return requested.trim()
  }

  fun isBearerAuthorized(expectedToken: String, authorizationHeader: String?): Boolean {
    if (expectedToken.isBlank()) return true
    // Constant-time comparison prevents timing attacks that could reveal the token byte-by-byte.
    val expected = "Bearer $expectedToken".toByteArray(Charsets.UTF_8)
    val actual = (authorizationHeader ?: "").toByteArray(Charsets.UTF_8)
    return java.security.MessageDigest.isEqual(expected, actual)
  }

  /**
   * Verify the value of an `x-api-key` header against the configured token.
   *
   * Distinct from [isBearerAuthorized] because Anthropic clients (Claude Code,
   * the official SDKs) send the raw token in `x-api-key` with no `Bearer` prefix.
   * Mixing in a `Bearer` literal here would silently break every Anthropic request.
   */
  fun isApiKeyAuthorized(expectedToken: String, apiKeyHeader: String?): Boolean {
    if (expectedToken.isBlank()) return true
    val expected = expectedToken.toByteArray(Charsets.UTF_8)
    val actual = (apiKeyHeader ?: "").toByteArray(Charsets.UTF_8)
    return java.security.MessageDigest.isEqual(expected, actual)
  }

  fun escapeSseText(value: String): String = buildString(value.length) {
    for (ch in value) {
      when (ch) {
        '\\' -> append("\\\\")
        '"' -> append("\\\"")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        '\b' -> append("\\b")
        '' -> append("\\f")
        else -> if (ch.code in 0x00..0x1F) {
          append("\\u")
          append(ch.code.toString(16).padStart(4, '0'))
        } else {
          append(ch)
        }
      }
    }
  }

  // ── ID generation ──────────────────────────────────────────────────────
  // OpenAI-compatible IDs use specific prefixes per object type.

  fun generateCompletionId(): String = "cmpl-${java.util.UUID.randomUUID()}"
  fun generateChatCompletionId(): String = "chatcmpl-${java.util.UUID.randomUUID()}"
  fun generateResponseId(): String = "resp-${java.util.UUID.randomUUID()}"
  fun generateMessageId(): String = "msg-${java.util.UUID.randomUUID()}"
  fun generateToolCallId(): String = "call_${java.util.UUID.randomUUID().toString().replace("-", "").take(24)}"
  fun generateFunctionCallId(): String = "fc-${java.util.UUID.randomUUID()}"
  fun generateBearerToken(): String = java.util.UUID.randomUUID().toString().replace("-", "")
  fun epochSeconds(): Long = System.currentTimeMillis() / 1000

  // ── Compact Image Data ──────────────────────────────────────────────────

  private const val MARKER = ";base64,"

  private const val DATA_KEY = "\"data\""

  /**
   * Replaces long base64 values of a JSON `data` key. Anthropic images and OpenAI `input_audio`
   * send the payload this way, without the `data:` prefix of a URI.
   */
  private fun compactBareBase64(body: String): String {
    var sb: StringBuilder? = null
    var copied = 0
    var keyIdx = body.indexOf(DATA_KEY)
    while (keyIdx >= 0) {
      var start = skipJsonWhitespace(body, keyIdx + DATA_KEY.length)
      if (body.getOrNull(start) == ':') start = skipJsonWhitespace(body, start + 1)
      var end = start
      if (body.getOrNull(start) == '"') {
        start++
        end = start
        while (end < body.length && isBase64Char(body[end])) end++
        if (body.getOrNull(end) == '"' && end - start >= BASE64_COMPACT_THRESHOLD_CHARS) {
          val out = sb ?: StringBuilder(body.length / 4).also { sb = it }
          out.append(body, copied, start)
          out.append("▌ PLACEHOLDER — ${decodedBase64Size(body, start, end)} base64 data ▌")
          copied = end
        }
      }
      keyIdx = body.indexOf(DATA_KEY, maxOf(end, keyIdx + DATA_KEY.length))
    }
    return sb?.append(body, copied, body.length)?.toString() ?: body
  }

  private fun skipJsonWhitespace(body: String, from: Int): Int {
    var i = from
    while (i < body.length && body[i].isWhitespace()) i++
    return i
  }

  /** The backslash is included because JSON can escape "/" as "\/". */
  private fun isBase64Char(ch: Char): Boolean =
    ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/' || ch == '=' || ch == '\\'

  private fun decodedBase64Size(body: String, start: Int, end: Int): String {
    var chars = 0L
    for (i in start until end) if (body[i] != '=' && body[i] != '\\') chars++
    return (chars * 3L / 4L).humanReadableSize()
  }

  /**
   * Replaces long base64 data URIs with a placeholder showing the MIME type and decoded size.
   *
   * Uses manual string scanning instead of regex because Android's java.util.regex engine
   * stack-overflows on quantifiers matching 100K+ characters (typical for image payloads).
   *
   * Example:
   * ```
   * "data:image/png;base64,iVBORw0KGgo..." (5 MB of base64)
   * → "data:image/png;base64,▌ PLACEHOLDER — 3.2 MB image data ▌"
   * ```
   */
  fun compactBase64DataUris(rawBody: String): String {
    val body = compactBareBase64(rawBody)
    if (!body.contains(MARKER)) return body

    val sb = StringBuilder(body.length / 4)
    var cursor = 0

    while (cursor < body.length) {
      val markerIdx = body.indexOf(MARKER, cursor)
      if (markerIdx < 0) {
        sb.append(body, cursor, body.length)
        break
      }

      // Walk backward from marker to find "data:" prefix and extract MIME type
      val dataIdx = body.lastIndexOf("data:", markerIdx)
      if (dataIdx < 0 || dataIdx < cursor) {
        // No valid data: prefix — copy up to and including marker, continue
        sb.append(body, cursor, markerIdx + MARKER.length)
        cursor = markerIdx + MARKER.length
        continue
      }

      // Extract MIME type between "data:" and ";base64,"
      val mimeType = body.substring(dataIdx + 5, markerIdx)
      if (mimeType.contains('"') || mimeType.length > 50) {
        // Invalid MIME (crossed a JSON boundary) — skip
        sb.append(body, cursor, markerIdx + MARKER.length)
        cursor = markerIdx + MARKER.length
        continue
      }

      // Scan forward to find end of base64 payload
      val payloadStart = markerIdx + MARKER.length
      var payloadEnd = payloadStart
      while (payloadEnd < body.length && isBase64Char(body[payloadEnd])) payloadEnd++

      val payloadLen = payloadEnd - payloadStart
      if (payloadLen < BASE64_COMPACT_THRESHOLD_CHARS) {
        // Below threshold — copy as-is
        sb.append(body, cursor, payloadEnd)
        cursor = payloadEnd
        continue
      }

      // Replace with placeholder
      val sizeLabel = decodedBase64Size(body, payloadStart, payloadEnd)
      val cleanMime = mimeType.replace("\\/", "/")
      val category = cleanMime.substringBefore('/')

      sb.append(body, cursor, dataIdx)
      sb.append("data:$cleanMime;base64,▌ PLACEHOLDER — $sizeLabel $category data ▌")
      cursor = payloadEnd
    }

    return sb.toString()
  }

}
