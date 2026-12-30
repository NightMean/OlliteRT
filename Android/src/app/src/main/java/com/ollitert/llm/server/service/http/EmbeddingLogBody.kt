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
package com.ollitert.llm.server.service.http

private const val VECTOR_KEY = "\"embedding\""
private const val VISIBLE_NUMBERS = 3
private const val FLOAT_BYTES = 4L

/**
 * Shortens every vector of an embeddings [response] for the log, and keeps the result valid JSON.
 *
 * One vector is about 9 kB of numbers that nobody reads, and indexing documents sends hundreds of
 * requests. In full, they would fill the memory and the log database.
 *
 * It scans the text instead of parsing it, because a response with many vectors has several MB.
 */
internal fun shortenEmbeddingVectors(response: String): String {
  val result = StringBuilder()
  var copied = 0
  var search = 0
  while (true) {
    val key = response.indexOf(VECTOR_KEY, search)
    if (key < 0) break
    search = key + VECTOR_KEY.length
    val colon = skipSpaces(response, search)
    // `"object": "embedding"` has no colon after it.
    if (response.getOrNull(colon) != ':') continue
    val start = skipSpaces(response, colon + 1)
    val (end, short) = when (response.getOrNull(start)) {
      '[' -> shortenNumbers(response, start)
      '"' -> shortenBase64(response, start)
      else -> null
    } ?: continue
    result.append(response, copied, start).append(short)
    copied = end
    search = end
  }
  if (copied == 0) return response
  return result.append(response, copied, response.length).toString()
}

/** The end of the array that starts at [start] and its short form, or null if it is short already. */
private fun shortenNumbers(text: String, start: Int): Pair<Int, String>? {
  val close = text.indexOf(']', start)
  if (close < 0) return null
  var commas = 0
  var visibleEnd = close
  for (i in start until close) {
    if (text[i] == ',' && ++commas == VISIBLE_NUMBERS) visibleEnd = i
  }
  val hidden = commas + 1 - VISIBLE_NUMBERS
  if (hidden <= 0) return null
  return close + 1 to "${text.substring(start, visibleEnd)},\"… $hidden more\"]"
}

/** With `encoding_format: base64`, a vector is one string of 32-bit numbers. */
private fun shortenBase64(text: String, start: Int): Pair<Int, String>? {
  val close = text.indexOf('"', start + 1)
  if (close < 0) return null
  val characters = (start + 1 until close).count { text[it] != '=' }
  return close + 1 to "\"… ${characters * 3L / 4L / FLOAT_BYTES} numbers as base64\""
}

private fun skipSpaces(text: String, from: Int): Int {
  var i = from
  while (i < text.length && text[i].isWhitespace()) i++
  return i
}
