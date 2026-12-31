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

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Its text does not quote the request, so the diagnostic log can have it. */
internal class InvalidRequestException(message: String) : IllegalArgumentException(message)

internal fun invalidRequest(message: String): Nothing = throw InvalidRequestException(message)

/** Null also for a JSON null, because some clients send it for a value that their user did not set. */
internal fun JsonObject.valueOf(key: String): JsonElement? = get(key)?.takeUnless { it is JsonNull }

internal fun JsonObject.textOf(key: String): String? = valueOf(key)?.let { value ->
  (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalidRequest("'$key' must be a text.")
}
