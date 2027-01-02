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

import com.ollitert.llm.server.data.model.CancelSource
import com.ollitert.llm.server.data.model.ErrorKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter

class StreamingFormatsTest {

  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

  private fun createWriter(): Pair<StringWriter, KtorSseWriterImpl> {
    val sw = StringWriter()
    return sw to KtorSseWriterImpl().apply { open(sw) }
  }

  // ── ChatCompletionsFormat ───────────────────────────────────────────────

  @Test
  fun chatCompletionsFormat_emitHeaderAndDeltas() = runBlocking {
    val (sw, writer) = createWriter()
    val format = ChatCompletionsFormat(
      modelName = "test-model",
      now = 1234567890L,
      stopSequences = null,
      tools = null,
      json = json,
      includeUsage = true,
    )

    format.emitHeader(writer)
    format.emitContentDelta(writer, "Hello ")
    format.emitThinkingDelta(writer, "Thinking ")
    format.emitThinkingClose(writer)

    val output = sw.toString()
    assertTrue(output.contains("chatcmpl-"))
    assertTrue(output.contains("test-model"))
    assertTrue(output.contains("Hello "))
    assertTrue(output.contains("Thinking "))
    assertTrue(output.contains("</think>"))
  }

  @Test
  fun chatCompletionsFormat_emitCompletionWithUsage() = runBlocking {
    val (sw, writer) = createWriter()
    val format = ChatCompletionsFormat(
      modelName = "test-model",
      now = 1234567890L,
      stopSequences = null,
      tools = null,
      json = json,
      includeUsage = true,
    )

    val toolCalls = format.emitCompletion(
      writer = writer,
      fullText = "Complete text",
      fullThinking = "",
      promptTokens = 10,
      completionTokens = 5,
      ttfbMs = 100L,
      totalLatencyMs = 250L,
      reachedMaxTokens = false,
    )

    assertTrue(toolCalls.isEmpty())
    val output = sw.toString()
    assertTrue(output.contains("\"finish_reason\":\"stop\""))
    assertTrue(output.contains("\"prompt_tokens\":10"))
    assertTrue(output.contains("\"completion_tokens\":5"))
    assertTrue(output.contains("data: [DONE]"))
  }

  @Test
  fun everyFormatTellsClientAndLogThatTheAnswerWasCut() = runBlocking {
    val formats = mapOf(
      "\"finish_reason\":\"length\"" to listOf(
        ChatCompletionsFormat("m", 1L, stopSequences = null, tools = null, json = json, includeUsage = false),
        CompletionsFormat("m", 1L, stopSequences = null, json = json, includeUsage = false),
      ),
      "\"status\":\"incomplete\"" to listOf(ResponsesApiFormat("m", 1L, json = json, tools = null)),
      "\"stop_reason\":\"max_tokens\"" to listOf(
        AnthropicMessagesFormat("m", "m", stopSequences = null, tools = null, hasSchemaInjection = false),
      ),
    )
    for ((marker, group) in formats) for (format in group) {
      val (sw, writer) = createWriter()
      format.emitHeader(writer)
      format.emitCompletion(writer, "cut", "", 1, 1, 1L, 2L, reachedMaxTokens = true)
      assertTrue("${format.sourceTag}: $sw", sw.toString().contains(marker))
      val log = format.buildLogResponseJson("cut", 1, 1, 1, 1L, 2L, emptyList(), reachedMaxTokens = true)
      assertTrue("${format.sourceTag} log: $log", log.contains(marker))
    }
  }

  @Test
  fun chatCompletionsFormat_buildAssistantTextIncludesThinking() {
    val format = ChatCompletionsFormat(
      modelName = "test-model",
      now = 1234567890L,
      stopSequences = null,
      tools = null,
      json = json,
      includeUsage = false,
    )

    val text = format.buildAssistantText("Hello", "Let me think")
    assertEquals("<think>Let me think</think>Hello", text)
  }

  // ── ResponsesApiFormat ──────────────────────────────────────────────────

  @Test
  fun responsesApiFormat_emitHeaderAndFooter() = runBlocking {
    val (sw, writer) = createWriter()
    val format = ResponsesApiFormat(
      modelName = "test-model",
      now = 1234567890L,
      json = json,
      tools = null,
    )

    assertFalse(format.bufferAllTokens)
    format.emitHeader(writer)
    format.emitContentDelta(writer, "Hello world")
    format.emitCompletion(
      writer = writer,
      fullText = "Hello world",
      fullThinking = "",
      promptTokens = 5,
      completionTokens = 2,
      ttfbMs = 50L,
      totalLatencyMs = 120L,
      reachedMaxTokens = false,
    )

    val output = sw.toString()
    assertTrue(output.contains("response.created"))
    assertTrue(output.contains("response.output_item.added"))
    assertTrue(output.contains("response.completed"))
  }

  @Test
  fun responsesStreamSendsToolCallsAfterTheTextInOneResponse() = runBlocking {
    val (sw, writer) = createWriter()
    val tools = listOf(ToolSpec(function = ToolFunctionDef("lookup")))
    val format = ResponsesApiFormat("m", 1L, json = json, tools = tools, hasSchemaInjection = true)
    format.emitHeader(writer)
    format.emitContentDelta(writer, "One moment")
    format.emitCompletion(
      writer, "One moment", "", 1, 1, 1L, 2L, reachedMaxTokens = false,
      nativeToolCalls = listOf(ToolCall("call-1", function = ToolCallFunction("lookup", "{}"))),
    )

    val events = sw.toString().lines().filter { it.startsWith("data: {") }.map { json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
    assertEquals(1, events.count { it["type"]?.jsonPrimitive?.content == "response.created" })
    val added = events.filter { it["type"]?.jsonPrimitive?.content == "response.output_item.added" }
    assertEquals(
      listOf("0 message", "1 function_call"),
      added.map { "${it["output_index"]} ${it.getValue("item").jsonObject["type"]?.jsonPrimitive?.content}" },
    )
    val output = events.last().getValue("response").jsonObject.getValue("output").jsonArray
    assertEquals(listOf("message", "function_call"), output.map { it.jsonObject["type"]?.jsonPrimitive?.content })
  }

  @Test
  fun stoppedResponsesStreamKeepsItsTextInTheFinalEvents() = runBlocking {
    val (sw, writer) = createWriter()
    val format = ResponsesApiFormat("m", 1L, json = json, tools = null)
    format.emitHeader(writer)
    format.emitContentDelta(writer, "One \"mo")
    format.emitContentDelta(writer, "ment")
    format.emitCancellation(writer, headerWritten = true)

    val events = sw.toString().lines().filter { it.startsWith("data: {") }.map { json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
    val done = events.single { it["type"]?.jsonPrimitive?.content == "response.output_text.done" }
    assertEquals("One \"moment", done.getValue("text").jsonPrimitive.content)
  }

  // ── CompletionsFormat ───────────────────────────────────────────────────

  @Test
  fun completionsFormat_emitDeltasAndCompletion() = runBlocking {
    val (sw, writer) = createWriter()
    val format = CompletionsFormat(
      modelName = "test-model",
      now = 1234567890L,
      stopSequences = null,
      json = json,
      includeUsage = true,
    )

    format.emitHeader(writer) // No-op
    format.emitContentDelta(writer, "Line 1")
    format.emitCompletion(
      writer = writer,
      fullText = "Line 1",
      fullThinking = "",
      promptTokens = 8,
      completionTokens = 3,
      ttfbMs = 40L,
      totalLatencyMs = 90L,
      reachedMaxTokens = false,
    )

    val output = sw.toString()
    assertTrue(output.contains("cmpl-"))
    assertTrue(output.contains("Line 1"))
    assertTrue(output.contains("data: [DONE]"))
  }

  // ── AnthropicMessagesFormat ─────────────────────────────────────────────

  @Test
  fun anthropicMessagesFormat_emitsHeaderEarlyAndPing() = runBlocking {
    val (sw, writer) = createWriter()
    val format = AnthropicMessagesFormat(
      modelName = "claude-3-opus",
      requestModelId = "claude-3-opus-20240229",
      stopSequences = null,
      tools = null,
      hasSchemaInjection = false,
    )

    assertTrue(format.emitsHeaderEarly)
    format.emitHeader(writer)
    format.emitPing(writer)

    val output = sw.toString()
    assertTrue(output.contains("event: message_start"))
    assertTrue(output.contains("claude-3-opus-20240229"))
    assertTrue(output.contains("event: ping"))
  }

  @Test
  fun anthropicMessagesFormat_transitionsThinkingToTextBlock() = runBlocking {
    val (sw, writer) = createWriter()
    val format = AnthropicMessagesFormat(
      modelName = "claude-3-opus",
      requestModelId = "claude-3-opus-20240229",
      stopSequences = null,
      tools = null,
      hasSchemaInjection = false,
    )

    format.emitThinkingDelta(writer, "<think>Let me reason")
    format.emitContentDelta(writer, "</think>Here is the answer")

    val output = sw.toString()
    assertTrue(output.contains("content_block_start"))
    assertTrue(output.contains("\"type\":\"thinking\""))
    assertTrue(output.contains("thinking_delta"))
    assertTrue(output.contains("content_block_stop"))
    assertTrue(output.contains("\"type\":\"text\""))
    assertTrue(output.contains("text_delta"))
  }

  @Test
  fun anthropicMessagesFormat_emitsSignatureDeltaBeforeClosingThinkingBlock() = runBlocking {
    val (sw, writer) = createWriter()
    val format = AnthropicMessagesFormat(
      modelName = "claude-3-opus",
      requestModelId = "claude-3-opus-20240229",
      stopSequences = null,
      tools = null,
      hasSchemaInjection = false,
    )

    format.emitHeader(writer)
    format.emitThinkingDelta(writer, "<think>Let me reason")
    // Closing the thinking block directly (e.g. cancellation path).
    format.emitThinkingClose(writer)

    val output = sw.toString()
    val startIdx = output.indexOf("content_block_start")
    val sigIdx = output.indexOf("\"type\":\"signature_delta\"")
    val stopIdx = output.indexOf("content_block_stop")
    assertTrue(output.contains("signature_delta"))
    assertTrue("signature_delta must follow content_block_start", sigIdx > startIdx)
    assertTrue("signature_delta must precede content_block_stop", sigIdx in 0 until stopIdx)
    val signature = Regex("""\"signature\":\"([^\"]+)\"""").find(output)?.groupValues?.get(1)
    assertTrue("Signature must be non-empty", !signature.isNullOrEmpty())
  }

  @Test
  fun anthropicMessagesFormat_emitErrorFormat() = runBlocking {
    val (sw, writer) = createWriter()
    val format = AnthropicMessagesFormat(
      modelName = "claude-3-opus",
      requestModelId = "claude-3-opus-20240229",
      stopSequences = null,
      tools = null,
      hasSchemaInjection = false,
    )

    format.emitError(
      writer = writer,
      enrichedMessage = "Context length exceeded",
      suggestion = "Reduce tokens",
      kind = ErrorKind.CONTEXT_OVERFLOW,
      oaiErrorJson = "{}",
      headerWritten = true,
    )

    val output = sw.toString()
    assertTrue(output.contains("event: error"))
    assertTrue(output.contains("invalid_request_error"))
    assertTrue(output.contains("Context length exceeded"))
  }

  @Test
  fun onlyAServerStopEndsTheStreamWithAnError() = runBlocking {
    val (chatOutput, chatWriter) = createWriter()
    val chat = ChatCompletionsFormat(
      modelName = "test-model",
      now = 1234567890L,
      stopSequences = null,
      tools = null,
      json = json,
      includeUsage = false,
    )
    chat.emitHeader(chatWriter)
    chat.emitContentDelta(chatWriter, "Partial")
    chat.emitCutOff(chatWriter, headerWritten = true, source = CancelSource.SERVER)

    assertTrue(chatOutput.toString().contains("data: {\"error\":{"))
    assertFalse(chatOutput.toString().contains("\"finish_reason\":\"stop\""))

    val (userStopOutput, userStopWriter) = createWriter()
    chat.emitCutOff(userStopWriter, headerWritten = true, source = CancelSource.USER)

    assertTrue(userStopOutput.toString().contains("\"finish_reason\":\"stop\""))
    assertFalse(userStopOutput.toString().contains("\"error\""))

    val (anthropicOutput, anthropicWriter) = createWriter()
    val anthropic = AnthropicMessagesFormat(
      modelName = "test-model",
      requestModelId = "test-model",
      stopSequences = null,
      tools = null,
      hasSchemaInjection = false,
    )
    anthropic.emitHeader(anthropicWriter)
    anthropic.emitContentDelta(anthropicWriter, "Partial")
    anthropic.emitCutOff(anthropicWriter, headerWritten = true, source = CancelSource.SERVER)

    assertTrue(anthropicOutput.toString().contains("event: error"))
    assertFalse(anthropicOutput.toString().contains("event: message_stop"))
  }

  @Test
  fun anthropicMessagesFormat_buildAssistantTextExcludesThinking() {
    val format = AnthropicMessagesFormat(
      modelName = "claude-3-opus",
      requestModelId = "claude-3-opus-20240229",
      stopSequences = null,
      tools = null,
      hasSchemaInjection = false,
    )

    val text = format.buildAssistantText("Visible reply", "Hidden internal reasoning")
    assertEquals("Visible reply", text)
  }

  @Test
  fun anthropicMessagesFormat_messageStartReportsInputTokens() = runBlocking {
    val (sw, writer) = createWriter()
    val format = AnthropicMessagesFormat(
      modelName = "claude-3-opus",
      requestModelId = "claude-3-opus",
      stopSequences = null,
      tools = null,
      hasSchemaInjection = false,
      estimatedInputTokens = 19,
    )
    format.emitHeader(writer, promptTokens = 42)
    assertTrue(sw.toString().contains(""""input_tokens":42"""))

    val (sw2, writer2) = createWriter()
    format.emitHeader(writer2, promptTokens = 0)
    assertTrue(sw2.toString().contains(""""input_tokens":19"""))
  }

  @Test
  fun chatCompletionsFormat_schemaInjectionToolCallsDoNotDuplicateAssistantRole() = runBlocking {
    val (sw, writer) = createWriter()
    val tools = listOf(ToolSpec(function = ToolFunctionDef("lookup")))
    val format = ChatCompletionsFormat(
      modelName = "test-model",
      now = 1000L,
      stopSequences = null,
      tools = tools,
      json = json,
      includeUsage = false,
      hasSchemaInjection = true,
    )
    assertFalse(format.bufferAllTokens)
    format.emitHeader(writer)
    format.emitCompletion(
      writer = writer,
      fullText = "",
      fullThinking = "",
      promptTokens = 5,
      completionTokens = 3,
      ttfbMs = 10L,
      totalLatencyMs = 20L,
      reachedMaxTokens = false,
      nativeToolCalls = listOf(ToolCall("call-1", function = ToolCallFunction("lookup", """{"q":"a"}"""))),
    )

    val sse = sw.toString()
    val roleCount = Regex(""""role":"assistant"""").findAll(sse).count()
    assertEquals("role=assistant must appear only once across header + tool call chunks: $sse", 1, roleCount)
    assertTrue(sse.contains(""""name":"lookup""""))
  }

  @Test
  fun chatCompletionsFormat_suppressThinkingOutputOmitsThinkTagsFromBufferedAndAssistantText() = runBlocking {
    val (sw, writer) = createWriter()
    val tools = listOf(ToolSpec(function = ToolFunctionDef("lookup")))
    val format = ChatCompletionsFormat(
      modelName = "test-model",
      now = 1000L,
      stopSequences = null,
      tools = tools,
      json = json,
      includeUsage = false,
      hasSchemaInjection = false,
      suppressThinkingOutput = true,
    )
    assertTrue(format.bufferAllTokens)
    assertTrue(format.suppressThinkingOutput)
    format.emitCompletion(
      writer = writer,
      fullText = """{"ok":true}""",
      fullThinking = "secret reasoning",
      promptTokens = 5,
      completionTokens = 10,
      ttfbMs = 10L,
      totalLatencyMs = 20L,
      reachedMaxTokens = false,
    )

    val sse = sw.toString()
    assertFalse("JSON stream must not include <think> tags: $sse", sse.contains("<think>"))
    assertFalse("JSON stream must not leak thinking text: $sse", sse.contains("secret reasoning"))
    assertTrue(sse.contains("""\"ok\":true"""))
    assertEquals("""{"ok":true}""", format.buildAssistantText("""{"ok":true}""", "secret reasoning"))
  }
}
