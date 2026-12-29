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

import com.ollitert.llm.server.diagnostics.Log
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolProvider
import com.google.ai.edge.litertlm.tool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private const val TAG = "OlliteRT.SchemaInjectionBridge"

/** Enough to tell calls apart. The complete arguments, such as the text of a file, are already in the history. */
private const val MAX_SHOWN_ARGUMENTS_CHARS = 200

/**
 * Bridge for SDK-based schema injection tool calling.
 *
 * When the "Schema Injection" toggle is ON, tools are registered with the SDK
 * via ToolProvider and the SDK injects schemas into the model context natively
 * (instead of PromptBuilder injecting them as text).
 *
 * This entire file is removable once the SDK's native tool calling is fully
 * stable and the toggle is removed.
 *
 * **Known issue — Gemma-4 native tool calling is unreliable on LiteRT-LM 0.11.0
 * / 0.12.0.** When a tool argument is a string that itself contains quoted
 * content (a Bash command, an Edit `old_string`/`new_string`, a WebFetch URL,
 * any JSON-in-a-string param), Gemma-4 emits its trained `<|"|>` quote
 * delimiter for the inner quotes. The SDK's ANTLR-based function-call parser
 * does not understand `<|"|>` and throws `INVALID_ARGUMENT: Failed to parse
 * FC tool calls`, surfacing as a 500 to the API client. This affects every
 * Anthropic /v1/messages request from Claude Code (Bash/Edit/Read/etc are
 * always sent), every OAI /v1/chat/completions request with similar tools,
 * and every /v1/responses request with tools. Tracking upstream:
 *   https://github.com/google-ai-edge/LiteRT-LM/issues/2418
 *
 * Until the SDK ships a parser fix, callers should be prepared for the
 * surfaced error. Disabling this toggle (set `schema_injection_tool_calling`
 * to false in Settings) routes through PromptBuilder + [ToolCallParser] text
 * mode, which avoids the SDK parser entirely at the cost of less precise
 * tool-call detection.
 */
object SchemaInjectionBridge {

  private val json = Json { ignoreUnknownKeys = true }

  internal fun toolSpecDescriptionJson(spec: ToolSpec): String =
    buildJsonObject {
      put("name", JsonPrimitive(spec.function.name))
      put("description", JsonPrimitive(spec.function.description ?: ""))
      spec.function.parameters?.let { put("parameters", it) }
    }.toString()

  // See the file-level KDoc for the LiteRT-LM #2418 known issue. Until the
  // SDK fixes its FC parser to handle Gemma-4's `<|"|>` quote tokens, every
  // ToolProvider registered here can trigger an INVALID_ARGUMENT error on
  // string args that contain quoted content. Issue:
  //   https://github.com/google-ai-edge/LiteRT-LM/issues/2418
  fun toolSpecsToProviders(specs: List<ToolSpec>): List<ToolProvider> =
    specs.map { spec ->
      val descriptionJson = toolSpecDescriptionJson(spec)

      tool(object : OpenApiTool {
        override fun getToolDescriptionJsonString(): String = descriptionJson
        override fun execute(paramsJsonString: String): String {
          throw UnsupportedOperationException("Server does not execute tools")
        }
      })
    }

  fun convertNativeToolCalls(
    nativeCalls: List<com.google.ai.edge.litertlm.ToolCall>,
  ): List<ToolCall> =
    nativeCalls.mapIndexed { index, native ->
      ToolCall(
        id = "call_${System.nanoTime()}_$index",
        type = "function",
        function = ToolCallFunction(
          name = native.name,
          arguments = mapToJsonString(native.arguments),
        ),
      )
    }

  internal fun isInstruction(message: ChatMessage): Boolean =
    message.role == "system" || message.role == "developer"

  internal fun systemInstructionText(perModelPrompt: String, messages: List<ChatMessage>): String? =
    (listOf(perModelPrompt) + messages.filter(::isInstruction).map(::renderHistoricalText))
      .filter { it.isNotBlank() }
      .joinToString("\n\n")
      .takeIf { it.isNotEmpty() }

  /** The messages without instructions. Tool results have the order of their calls, also their images. */
  internal fun conversationMessages(messages: List<ChatMessage>): List<ChatMessage> {
    val conversation = messages.filterNot(::isInstruction).ifEmpty { messages.takeLast(1) }
    var calls = emptyList<ToolCall>()
    var groupStart = 0
    // The sort is stable, so only the results of one group can change their places.
    return conversation.mapIndexed { index, msg ->
      if (msg.role != "tool") {
        calls = msg.tool_calls.orEmpty()
        groupStart = index
      }
      // A result without a call goes last.
      val callIndex = calls.indexOfFirst { it.id == msg.tool_call_id }.takeIf { it >= 0 } ?: calls.size
      Triple(groupStart, if (msg.role == "tool") callIndex else -1, msg)
    }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
  }

  /** The tool results that the model did not answer yet. A new user text can follow them. */
  private fun openToolResults(msgs: List<ChatMessage>): List<ChatMessage> =
    (if (msgs.last().role == "tool") msgs else msgs.dropLast(1)).takeLastWhile { it.role == "tool" }

  /** How many of the last messages have their text in [buildLastUserInput]. The others are the history. */
  internal fun lastInputSize(msgs: List<ChatMessage>): Int =
    openToolResults(msgs).size + if (msgs.last().role == "tool") 0 else 1

  /** The messages whose images and audio go with [buildLastUserInput]. The history has only text. */
  internal fun lastTurnMessages(msgs: List<ChatMessage>): List<ChatMessage> = msgs.drop(currentTurnStart(msgs))

  /** The room for the images that the runtime gets. The earlier ones are only a note in the history. */
  internal fun imageChars(msgs: List<ChatMessage>): Int =
    PromptCompactor.imageChars(lastTurnMessages(conversationMessages(msgs)).sumOf { msg -> msg.content.parts.count { it.type == "image_url" } })

  /** Replaces media parts in earlier turns with text placeholders so they are not detached onto the last turn. */
  internal fun renderHistoricalText(msg: ChatMessage): String {
    if (msg.content.parts.isEmpty()) return msg.content.text
    val hasMedia = msg.content.parts.any { it.type == "image_url" || it.type == "input_audio" }
    if (!hasMedia) return msg.content.text
    return msg.content.parts.mapNotNull { part ->
      when (part.type) {
        "image_url" -> "[image]"
        "input_audio" -> "[audio]"
        "text" -> part.text?.takeIf { it.isNotBlank() }
        else -> null
      }
    }.joinToString(" ")
  }

  /**
   * The history for the runtime: all messages that are not in [buildLastUserInput]. It reads like the
   * live conversation: tool results as the text that the model got, and answers without thinking.
   */
  fun buildInitialMessages(msgs: List<ChatMessage>): List<Message> {
    if (msgs.size <= 1) return emptyList()
    val history = msgs.dropLast(lastInputSize(msgs))
      .filter { msg ->
        // System messages are handled separately via systemInstruction; drop here.
        if (msg.role == "system") return@filter false
        // Drop empty assistant turns. OpenWebUI and Claude Code both insert placeholder
        // assistant entries with empty content + no tool_calls when a prior response was
        // empty or cancelled. Feeding those into LiteRT initialMessages tells the SDK
        // "the model already finished its turn with nothing to say", which conditions
        // the next sample to emit immediate EOS. Verified to produce 0-token completions
        // on otherwise valid prompts when the dead turn was retained.
        if (msg.role == "assistant" &&
            answerText(msg).isBlank() &&
            msg.content.parts.isEmpty() &&
            msg.tool_calls.isNullOrEmpty()) {
          return@filter false
        }
        true
      }
    var inputStart = 0
    return history.mapIndexedNotNull { index, msg ->
      val precedingMessages = history.subList(inputStart, index)
      // Tool results also need the message before them, which has the names of the tools.
      if (msg.role != "tool") inputStart = index
      when (msg.role) {
        "user", "tool" -> {
          val nextRole = history.getOrNull(index + 1)?.role
          val isInputOver = msg.role == "user" || (nextRole != "tool" && nextRole != "user")
          val input = (precedingMessages + msg).map { it.copy(content = ChatContent(renderHistoricalText(it))) }
          if (isInputOver) Message.user(buildLastUserInput(input)) else null
        }
        "assistant" -> {
          val toolCalls = msg.tool_calls?.map { tc ->
            val argsMap = try {
              json.decodeFromString<JsonObject>(tc.function.arguments)
                .let { jsonObjectToMap(it) }
            } catch (e: IllegalArgumentException) {
              // Not only its subclass SerializationException: a missing value, as in {"a": }, gives this class.
              Log.w(TAG, "tool_call.arguments not valid JSON; treating as empty args", e)
              emptyMap()
            }
            com.google.ai.edge.litertlm.ToolCall(name = tc.function.name, arguments = argsMap)
          } ?: emptyList()
          Message.model(Contents.of(answerText(msg)), toolCalls)
        }
        else -> null
      }
    }
  }

  private fun answerText(msg: ChatMessage): String = AnthropicConverter.splitThinkingAndText(msg.content.text).second

  fun buildLastUserInput(
    msgs: List<ChatMessage>,
    interleaveImagePlaceholders: Boolean = false,
  ): String {
    if (msgs.isEmpty()) return ""
    // Native tool-response messages are not yet reliable in the LiteRT SDK, so
    // open tool results are re-rendered into a plain-text instruction block.
    val toolResults = openToolResults(msgs)
    val lastUserMsg = msgs.last().takeIf { it.role != "tool" }
    val newUserText = lastUserMsg?.let { PromptBuilder.extractChatContent(it, interleaveImagePlaceholders) }
    // Only prefix images sent separately from the question. Each tool result has its own marks.
    val earlier = lastTurnMessages(msgs).dropLast(toolResults.size + if (lastUserMsg == null) 0 else 1)
    val earlierImages = earlier.sumOf { msg -> msg.content.parts.count { it.type == "image_url" } }
    val earlierMarks = if (interleaveImagePlaceholders) PromptBuilder.IMAGE_PLACEHOLDER.repeat(earlierImages) else ""
    if (toolResults.isEmpty()) return earlierMarks + newUserText.orEmpty()

    val firstResult = msgs.indexOfFirst { it === toolResults.first() }
    val calls = msgs.getOrNull(firstResult - 1)?.tool_calls.orEmpty()
    val sb = StringBuilder()
    sb.appendLine("After the tool is invoked, it can now answer the user's question.")
    sb.appendLine("Below is the function's return value.")
    var audioCount = earlier.sumOf { it.audioClipCount }
    for (toolMsg in toolResults) {
      val callId = toolMsg.tool_call_id ?: "unknown"
      val content = PromptBuilder.toolResultContent(toolMsg, interleaveImagePlaceholders, audioCount)
      audioCount += toolMsg.audioClipCount
      sb.appendLine("$callId:${callLabel(calls, callId) ?: callId}: $content")
    }
    if (!newUserText.isNullOrBlank()) sb.appendLine().appendLine(newUserText)
    return earlierMarks + sb.toString().trim()
  }

  /** The runtime does not show the IDs of the calls to the model, so calls of the same function need their arguments. */
  private fun callLabel(calls: List<ToolCall>, callId: String): String? {
    val function = calls.firstOrNull { it.id == callId }?.function ?: return null
    if (calls.count { it.function.name == function.name } == 1) return function.name
    val arguments = function.arguments
    if (arguments.length <= MAX_SHOWN_ARGUMENTS_CHARS) return "${function.name} $arguments"
    // Half of an emoji is not valid text.
    val shown = arguments.take(MAX_SHOWN_ARGUMENTS_CHARS).dropLastWhile { it.isHighSurrogate() }
    return "${function.name} $shown…"
  }

  private fun mapToJsonString(map: Map<String, Any?>): String {
    if (map.isEmpty()) return "{}"
    return buildJsonObject {
      for ((key, value) in map) {
        put(key, anyToJsonElement(value))
      }
    }.toString()
  }

  private fun anyToJsonElement(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> buildJsonObject {
      @Suppress("UNCHECKED_CAST")
      for ((k, v) in value as Map<String, Any?>) {
        put(k, anyToJsonElement(v))
      }
    }
    is List<*> -> JsonArray(value.map { anyToJsonElement(it) })
    else -> JsonPrimitive(value.toString())
  }

  private fun jsonObjectToMap(obj: JsonObject): Map<String, Any?> =
    obj.entries.associate { (key, element) -> key to jsonElementToAny(element) }

  private fun jsonElementToAny(element: JsonElement): Any? = when (element) {
    is JsonNull -> null
    is JsonPrimitive -> when {
      element.isString -> element.content
      element.content == "true" || element.content == "false" -> element.content.toBoolean()
      element.content.contains('.') -> element.content.toDoubleOrNull() ?: element.content
      else -> element.content.toLongOrNull() ?: element.content
    }
    is JsonObject -> jsonObjectToMap(element)
    is JsonArray -> element.map { jsonElementToAny(it) }
  }
}
