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

import com.ollitert.llm.server.service.inference.BridgeUtils
import com.ollitert.llm.server.service.inference.SchemaInjectionBridge
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val ENABLE_THINKING = "enable_thinking"

/**
 * The runtime gives these to the template itself and lets a client replace them. The model then
 * answers another text than the request has, or writes random characters until the limit.
 */
private val RUNTIME_VALUES = setOf("messages", "tools", "add_generation_prompt")

/** What a client sends in `chat_template_kwargs`, for example the languages of a translation model. */
internal data class TemplateValues(
  val values: Map<String, Any> = emptyMap(),
  /** Separate, because it also controls the thinking channel, and only for models that can think. */
  val enableThinking: Boolean? = null,
) {
  /**
   * A template that needs values also needs to see each message. In one joined text, a translation
   * model would translate the role names and the earlier messages too. Not with media, because the
   * runtime gets images and audio only with the last turn.
   */
  fun needMessages(messages: List<ChatMessage>, hasTools: Boolean): Boolean = values.isNotEmpty() && !hasTools &&
    messages.none { msg -> msg.content.parts.any { it.type == "image_url" || it.type == "input_audio" } }

  /** For the diagnostic log. The names show what the template got. The values can be text of the user, such as a glossary. */
  fun logSuffix(): String = values.keys.takeIf { it.isNotEmpty() }
    ?.joinToString(",", " templateValues=") { BridgeUtils.safeClientLabel(it) }.orEmpty()
}

/** Returns (paramName, errorMessage) if a value cannot be used, null if all are valid. */
internal fun validateTemplateValues(kwargs: JsonObject?): Pair<String, String>? {
  if (kwargs == null) return null
  RUNTIME_VALUES.firstOrNull { it in kwargs }?.let { name ->
    return "chat_template_kwargs" to "chat_template_kwargs cannot contain '$name', because the server sets it."
  }
  val thinking = kwargs[ENABLE_THINKING] ?: return null
  if (thinking is JsonNull || thinking.asBoolean() != null) return null
  return "chat_template_kwargs" to "Invalid value for $ENABLE_THINKING in chat_template_kwargs: must be true or false."
}

/** For [kwargs] without an error in [validateTemplateValues]. A null value is the same as no value. */
internal fun templateValuesOf(kwargs: JsonObject?): TemplateValues {
  if (kwargs == null) return TemplateValues()
  val values = SchemaInjectionBridge.jsonObjectToMap(JsonObject(kwargs - ENABLE_THINKING))
  return TemplateValues(
    values = buildMap { values.forEach { (name, value) -> if (value != null) put(name, value) } },
    enableThinking = kwargs[ENABLE_THINKING]?.asBoolean(),
  )
}

/** Home Assistant sends the text "false", which a template would read as true. */
private fun JsonElement.asBoolean(): Boolean? =
  (this as? JsonPrimitive)?.content?.lowercase()?.toBooleanStrictOrNull()
