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

import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.embeddingSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** The limit of the OpenAI API. */
internal const val MAX_EMBEDDING_INPUTS = 2048

private const val FLOAT_FORMAT = "float"
private const val BASE64_FORMAT = "base64"

/** About the length of one number of a vector in JSON, with its comma. */
private const val NUMBER_CHARS = 13

/** A checked request to /v1/embeddings. */
internal class EmbeddingRequest(
  val texts: List<String>,
  val model: String?,
  /** How many numbers the client wants in each vector. */
  val dimensions: Int?,
  /** The OpenAI library for Python asks for this if its user does not choose a format. */
  val isBase64: Boolean,
)

/** Its text does not quote the request, so the diagnostic log can have it. */
internal class InvalidEmbeddingRequestException(message: String) : IllegalArgumentException(message)

/** Throws an [IllegalArgumentException] with a text for the client. */
internal fun parseEmbeddingRequest(json: Json, body: String): EmbeddingRequest {
  val root = json.parseToJsonElement(body) as? JsonObject ?: invalid("The request body must be a JSON object.")
  val texts = parseTexts(root.valueOf("input") ?: invalid("'input' is missing. Send a text or a list of texts."))
  val dimensions = root.valueOf("dimensions")?.let { value ->
    (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
      ?: invalid("'dimensions' must be a whole number greater than 0.")
  }
  val format = root.textOf("encoding_format") ?: FLOAT_FORMAT
  if (format != FLOAT_FORMAT && format != BASE64_FORMAT) {
    invalid("'encoding_format' must be '$FLOAT_FORMAT' or '$BASE64_FORMAT'.")
  }
  return EmbeddingRequest(texts, root.textOf("model"), dimensions, isBase64 = format == BASE64_FORMAT)
}

private fun parseTexts(input: JsonElement): List<String> {
  val items = input as? JsonArray ?: listOf(input)
  if (items.isEmpty()) invalid("'input' must have at least one text.")
  if (items.size > MAX_EMBEDDING_INPUTS) {
    invalid("'input' has ${items.size} texts. The limit is $MAX_EMBEDDING_INPUTS texts in one request.")
  }
  return items.mapIndexed { index, item ->
    // The OpenAI API also takes token numbers, but they belong to the tokenizer of another model.
    val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
      ?: invalid("'input' must be a text or a list of texts. This server does not take token numbers.")
    if (text.isEmpty()) invalid(if (input is JsonArray) "Text $index in 'input' is empty." else "'input' is empty.")
    text
  }
}

private fun JsonObject.valueOf(key: String): JsonElement? = get(key)?.takeUnless { it is JsonNull }

private fun JsonObject.textOf(key: String): String? = valueOf(key)?.let { value ->
  (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid("'$key' must be a text.")
}

private fun invalid(message: String): Nothing = throw InvalidEmbeddingRequestException(message)

/**
 * The size for the runtime, or null for the full vector. The runtime also cuts a vector to a size for
 * which the model was not trained. Such a vector looks correct but finds the wrong texts.
 */
internal fun resolveVectorSize(requested: Int?, model: Model, fullSize: Int): Int? {
  // Vectors of different sizes cannot be compared, so the setting of the user applies to all requests.
  if (requested == null) return model.embeddingSettings?.vectorSize?.takeIf { it < fullSize }
  if (requested == fullSize) return null
  val sizes = model.embeddingSizes.vectorSizes.filter { it <= fullSize }
  if (sizes.isEmpty() && requested < fullSize) return requested
  if (requested in sizes) return requested
  val allowed = (sizes + fullSize).distinct().sorted()
  invalid("'dimensions' is $requested, but '${model.name}' supports ${allowed.joinToString(" or ")}.")
}

/** Written directly, because the numbers of a large request would need many objects otherwise. */
internal fun renderEmbeddingResponse(
  vectors: List<FloatArray>,
  isBase64: Boolean,
  modelName: String,
  promptTokens: Long,
): String = buildString((if (isBase64) 0 else vectors.sumOf { it.size } * NUMBER_CHARS) + modelName.length + 256) {
  append("""{"object":"list","data":[""")
  vectors.forEachIndexed { index, vector ->
    if (index > 0) append(',')
    append("""{"object":"embedding","index":""").append(index).append(""","embedding":""")
    if (isBase64) append('"').append(encodeBase64(vector)).append('"')
    else vector.joinTo(this, separator = ",", prefix = "[", postfix = "]")
    append('}')
  }
  append("""],"model":""").append(JsonPrimitive(modelName))
  append(""","usage":{"prompt_tokens":""").append(promptTokens)
  append(""","total_tokens":""").append(promptTokens).append("}}")
}

/** 32-bit numbers in little-endian order, as in the OpenAI API. */
private fun encodeBase64(vector: FloatArray): String {
  val bytes = ByteBuffer.allocate(vector.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
  bytes.asFloatBuffer().put(vector)
  return Base64.getEncoder().encodeToString(bytes.array())
}
