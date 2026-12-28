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

package com.ollitert.llm.server.service.formats

import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import com.ollitert.llm.server.service.formats.StreamingFormat.Companion.buildCombinedText
import kotlinx.serialization.json.Json

/**
 * Streaming format for `/v1/responses` endpoints.
 */
internal class ResponsesApiFormat(
  private val modelName: String,
  private val now: Long,
  private val json: Json,
  private val tools: List<ToolSpec>?,
  private val hasSchemaInjection: Boolean = false,
) : StreamingFormat {
  private val respId = BridgeUtils.generateResponseId()
  private val msgId = BridgeUtils.generateMessageId()
  override val sourceTag = "executeStreaming_responses"
  // Buffer only when tools are present AND native tool calling is not active.
  override val bufferAllTokens = tools != null && !hasSchemaInjection
  override val stopSequences: List<String>? = null

  private var started = false
  private var messageOpen = false
  private val sentText = StringBuilder()
  private var hasNativeToolCalls = false

  override suspend fun emitHeader(writer: SseWriter, promptTokens: Int) {
    if (started) return
    writer.emit(ResponseRenderer.buildResponsesStreamStart(modelName, respId, now))
    started = true
  }

  /** The message is opened with its first text, because an answer can have only tool calls. */
  private suspend fun openMessage(writer: SseWriter) {
    emitHeader(writer)
    if (messageOpen) return
    writer.emit(ResponseRenderer.buildResponsesMessageStart(msgId))
    messageOpen = true
  }

  private suspend fun emitTextDelta(writer: SseWriter, text: String) {
    openMessage(writer)
    sentText.append(text)
    writer.emit(ResponseRenderer.buildTextDeltaSseEvent(msgId, BridgeUtils.escapeSseText(text)))
  }

  override suspend fun emitThinkingDelta(writer: SseWriter, text: String) = emitTextDelta(writer, text)
  override suspend fun emitContentDelta(writer: SseWriter, text: String) = emitTextDelta(writer, text)
  override suspend fun emitThinkingClose(writer: SseWriter) = emitTextDelta(writer, "</think>")
  override suspend fun emitCancellation(writer: SseWriter, headerWritten: Boolean) {
    openMessage(writer)
    // Clients take the complete text from the final events, so it must match the deltas.
    writer.emit(ResponseRenderer.buildStreamingFooter(modelName, respId, msgId, now, BridgeUtils.escapeSseText(sentText.toString())))
    writer.finish()
  }
  override fun estimateInputTokens(prompt: String): Long = estimateTokensLongByLength(prompt.length)
  override fun estimateInputTokensInt(prompt: String): Int = estimateTokensByLength(prompt.length)
  override suspend fun emitCompletion(
    writer: SseWriter,
    fullText: String,
    fullThinking: String,
    promptTokens: Int,
    completionTokens: Int,
    ttfbMs: Long,
    totalLatencyMs: Long,
    reachedMaxTokens: Boolean,
    nativeToolCalls: List<ToolCall>,
    stopSequenceTriggered: Boolean,
    matchedStopSequence: String?,
  ): List<ToolCall> {
    hasNativeToolCalls = nativeToolCalls.isNotEmpty()
    val parsedToolCalls = nativeToolCalls.ifEmpty {
      if (tools != null) ToolCallParser.parseAll(fullText, tools) else emptyList()
    }

    val combinedText = buildCombinedText(fullText, fullThinking)
    if (parsedToolCalls.isNotEmpty()) {
      writer.emit(ResponseRenderer.buildResponsesStreamToolCallEvents(
        respId, modelName, now, parsedToolCalls, promptTokens, completionTokens,
        started = started,
        openMessage = if (messageOpen) ResponseRenderer.OpenMessage(msgId, BridgeUtils.escapeSseText(combinedText)) else null))
    } else {
      openMessage(writer)
      if (bufferAllTokens) {
        if (fullThinking.isNotEmpty()) {
          val thinkEsc = BridgeUtils.escapeSseText("<think>$fullThinking</think>")
          writer.emit(ResponseRenderer.buildTextDeltaSseEvent(msgId, thinkEsc))
        }
        if (fullText.isNotEmpty()) {
          val textEsc = BridgeUtils.escapeSseText(fullText)
          writer.emit(ResponseRenderer.buildTextDeltaSseEvent(msgId, textEsc))
        }
      }
      val esc = BridgeUtils.escapeSseText(combinedText)
      writer.emit(ResponseRenderer.buildStreamingFooter(
        modelName, respId, msgId, now, esc,
        inputTokens = promptTokens, outputTokens = completionTokens, reachedMaxTokens = reachedMaxTokens))
    }
    writer.finish()
    return parsedToolCalls
  }
  override fun buildLogResponseJson(
    combinedText: String,
    promptLen: Int,
    promptTokens: Int,
    completionTokens: Int,
    ttfbMs: Long,
    totalLatencyMs: Long,
    parsedToolCalls: List<ToolCall>,
    reachedMaxTokens: Boolean,
  ): String {
    return if (parsedToolCalls.isNotEmpty()) {
      json.encodeToString(PayloadBuilders.responsesResponseWithToolCalls(modelName, parsedToolCalls, promptLen = promptLen, text = if (hasNativeToolCalls) combinedText else ""))
    } else {
      json.encodeToString(PayloadBuilders.responsesResponseWithText(modelName, combinedText, promptLen = promptLen, reachedMaxTokens = reachedMaxTokens))
    }
  }
  override fun buildLogEventSuffix(parsedToolCalls: List<ToolCall>): String {
    if (parsedToolCalls.isEmpty()) return ""
    return " tool_calls=${parsedToolCalls.joinToString(",") { BridgeUtils.safeClientLabel(it.function.name) }} count=${parsedToolCalls.size}"
  }
}
