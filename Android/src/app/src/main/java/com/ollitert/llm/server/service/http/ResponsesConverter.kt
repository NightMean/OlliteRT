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

import com.ollitert.llm.server.service.inference.InvalidInputException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Converts an OpenAI Responses request into the message and tool types that the other endpoints use.
 *
 * All functions throw [IllegalArgumentException] for input that the server cannot use. The handler
 * reports it as a 400 error, so that no part of a request is lost without a message.
 */
internal object ResponsesConverter {

  fun toChatMessages(request: ResponsesRequest): List<ChatMessage> = buildList {
    request.instructions?.takeIf { it.isNotBlank() }?.let { add(ChatMessage("system", ChatContent(it))) }
    when (val items = request.messages ?: request.input) {
      null -> Unit
      is JsonPrimitive -> add(ChatMessage("user", ChatContent(items.content)))
      is JsonArray -> items.forEach { addItem(it) }
      is JsonObject -> throw InvalidInputException("input: expected a string or an array")
    }
  }

  /** Tools that run at OpenAI, such as web search, have no function definition and are left out. */
  fun toToolSpecs(tools: List<JsonObject>?): List<ToolSpec> = tools.orEmpty().mapNotNull { tool ->
    if (tool.string("type") != "function") return@mapNotNull null
    // The Responses API has the function fields in the tool itself; Chat Completions nests them.
    val function = tool["function"] as? JsonObject ?: tool
    ToolSpec(
      function = ToolFunctionDef(
        name = function.required("name", "tools"),
        description = function.string("description"),
        parameters = function["parameters"].takeUnless { it is JsonNull },
      ),
    )
  }

  private fun MutableList<ChatMessage>.addItem(element: JsonElement) {
    val item = element as? JsonObject ?: throw InvalidInputException("input: each item must be an object")
    when (val type = item.string("type") ?: "message") {
      "message" -> add(ChatMessage(item.required("role", type), content(item["content"])))
      "function_call" -> {
        val call = ToolCall(
          id = item.required("call_id", type),
          function = ToolCallFunction(item.required("name", type), item.string("arguments") ?: "{}"),
        )
        // The calls of one model turn are separate items here, but one assistant message in a chat.
        val turn = lastOrNull()?.takeIf { it.role == "assistant" }
        if (turn != null) removeAt(lastIndex)
        add((turn ?: ChatMessage("assistant")).let { it.copy(tool_calls = it.tool_calls.orEmpty() + call) })
      }
      "function_call_output" -> add(
        ChatMessage("tool", content(item["output"]), tool_call_id = item.required("call_id", type)),
      )
      // Clients send the reasoning of earlier turns back. The model does not need it again.
      "reasoning" -> Unit
      else -> throw InvalidInputException(type) { "input: item type '$it' is not supported" }
    }
  }

  private fun content(element: JsonElement?): ChatContent = when (element) {
    null, is JsonNull -> ChatContent("")
    is JsonPrimitive -> ChatContent(element.content)
    is JsonArray -> {
      val parts = element.map(::contentPart)
      ChatContent(parts.mapNotNull { it.text }.joinToString(" ").trim(), parts)
    }
    is JsonObject -> throw InvalidInputException("content: expected a string or an array")
  }

  private fun contentPart(element: JsonElement): ContentPart {
    val part = element as? JsonObject ?: throw InvalidInputException("content: each part must be an object")
    return when (val type = part.string("type")) {
      "text", "input_text", "output_text" -> ContentPart("text", text = part.string("text").orEmpty())
      "refusal" -> ContentPart("text", text = part.string("refusal").orEmpty())
      "input_audio" -> {
        val audio = part["input_audio"] as? JsonObject ?: throw InvalidInputException("$type: expected an object")
        ContentPart(type, input_audio = InputAudio(audio.required("data", type), audio.string("format")))
      }
      "input_image" -> ContentPart("image_url", image_url = ImageUrl(part.required("image_url", type)))
      else -> throw InvalidInputException(type) { "content: part type '$it' is not supported" }
    }
  }

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

  private fun JsonObject.required(key: String, owner: String): String =
    string(key) ?: throw InvalidInputException("$owner: '$key' is required")
}
