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

import com.ollitert.llm.server.data.prefs.SAMPLER_SEED_CONFIG_KEY
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.runtime.ConversationCacheTracker.CalledTool
import com.ollitert.llm.server.runtime.ConversationCacheTracker.ConversationTurn
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.service.inference.BridgeUtils
import com.ollitert.llm.server.service.inference.SchemaInjectionBridge
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

private const val TAG = "OlliteRT.Incremental"

/**
 * Outcome of the cache-reuse decision for a chat-completion request.
 *
 * - [kind] = `EXTEND` means the request's history matches the server's cached
 *   conversation state and we can append only [newUserText] via the SDK's
 *   incremental path (KV cache reused, fast TTFB).
 * - [kind] = `RESET` means the conversation must be (re)built from scratch:
 *   different conversation, edited history, system prompt or tool change,
 *   first request, tools that are part of the prompt text, or multimodal
 *   input that the incremental path doesn't support yet.
 *
 * [reason] is a short tag for logging.
 */
internal data class IncrementalDecision(
  val kind: Kind,
  val reason: String,
  val cacheGeneration: Long,
  val newUserText: String? = null,
) {
  enum class Kind { EXTEND, RESET }
}

/** What the cache compares for the messages of the history. */
internal fun conversationTurns(messages: List<ChatMessage>): List<ConversationTurn> {
  var calls = emptyList<ToolCall>()
  return messages.map { message ->
    if (message.role != "tool" && !SchemaInjectionBridge.isInstruction(message)) calls = message.tool_calls.orEmpty()
    ConversationTurn(
      role = message.role,
      text = SchemaInjectionBridge.renderHistoricalText(message),
      toolCalls = calledTools(message.tool_calls.orEmpty()),
      toolCallId = message.tool_call_id,
      answeredCall = message.tool_call_id?.let { id -> calls.indexOfFirst { it.id == id } },
    )
  }
}

internal fun calledTools(calls: List<ToolCall>): List<CalledTool> = calls.map { call ->
  val arguments = try {
    Json.parseToJsonElement(call.function.arguments)
  } catch (e: SerializationException) {
    Log.w(TAG, "Arguments of '${BridgeUtils.safeClientLabel(call.function.name)}' are not JSON: ${e.javaClass.simpleName}")
    JsonPrimitive(call.function.arguments)
  }
  CalledTool(call.function.name, arguments)
}

/** How the models start a tool call. The runtime removes it from the text of a complete call. */
private val callStart = Regex("<\\|?\\w*call>")

/**
 * Whether the runtime has [calls] as tool calls in its history. A call that the server found in
 * the text is only text there, and the model would continue from that. The same is true for a
 * call in [answer] that has no end, because the answer was cut at the token limit.
 */
internal fun isRecordedByRuntime(answer: String, calls: List<ToolCall>, nativeCalls: List<ToolCall>): Boolean =
  (calls.isEmpty() || nativeCalls.isNotEmpty()) && !callStart.containsMatchIn(answer)

/**
 * @param tools descriptions of the tools that the runtime gets separately from the prompt
 * @param hasToolsInPrompt the prompt text contains the tools, so only a complete prompt works
 * @param nativeInput when the runtime gets the history as messages, the text for the last turn, which can be tool results
 */
internal fun decideIncrementalReuse(
  modelName: String,
  messages: List<ChatMessage>,
  systemPrompts: List<String> = emptyList(),
  tools: List<String> = emptyList(),
  hasToolsInPrompt: Boolean = false,
  hasImages: Boolean,
  hasAudio: Boolean,
  samplerConfig: Map<String, Any> = emptyMap(),
  promptWasTransformed: Boolean = false,
  nativeInput: String? = null,
  templateValues: Map<String, Any> = emptyMap(),
): IncrementalDecision {
  // Claim the published state atomically. While this request is pending, concurrent
  // requests must rebuild rather than extending the same native Conversation snapshot.
  val claim = ServerLlmModelHelper.claimCachedTurns(modelName)
  val cached = claim.entry
  fun reset(reason: String) = IncrementalDecision(
    kind = IncrementalDecision.Kind.RESET,
    reason = reason,
    cacheGeneration = claim.generation,
  )

  // Disable incremental for known-incompatible cases up-front.
  if (hasImages || hasAudio) return reset("multimodal_unsupported")
  if (hasToolsInPrompt) return reset("tools_unsupported")
  if (promptWasTransformed) return reset("prompt_transformed")
  // The random sequence goes on in a live conversation, so the same request could get another answer.
  if (nativeInput != null && samplerConfig[SAMPLER_SEED_CONFIG_KEY] != null) return reset("fixed_seed")
  if (messages.isEmpty()) return reset("empty_messages")

  // The new part must be a user turn, or tool results that the runtime gets as one.
  val last = messages.last()
  val newText = nativeInput ?: last.content.text
  val isNewInput = last.role == "user" || (nativeInput != null && last.role == "tool")
  if (!isNewInput || newText.isBlank()) {
    return reset("last_not_user_text")
  }

  cached ?: return reset("no_cache")

  if (cached.systemPrompts != systemPrompts) {
    return reset("system_prompt_changed")
  }
  if (cached.tools != tools) {
    return reset("tools_changed")
  }
  if (cached.samplerConfig != samplerConfig) {
    return reset("sampler_changed")
  }
  if (cached.templateValues != templateValues) {
    return reset("template_values_changed")
  }

  // Reuse is safe only when the complete client-supplied history matches the native
  // Conversation represented by the published cache, including assistant turns.
  val conversation = messages.filter { it.role != "system" }
  val newTurns = if (nativeInput != null) SchemaInjectionBridge.lastInputSize(conversation) else 1
  val requestHistory = conversationTurns(conversation.dropLast(newTurns))
  if (requestHistory != cached.turns) {
    return reset("history_changed")
  }

  return IncrementalDecision(
    kind = IncrementalDecision.Kind.EXTEND,
    reason = "history_matches",
    newUserText = newText,
    cacheGeneration = claim.generation,
  )
}
