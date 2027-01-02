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
package com.ollitert.llm.server.service

import com.ollitert.llm.server.service.formats.ChatCompletionsFormat
import com.ollitert.llm.server.service.formats.CompletionsFormat
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for `stream_options.include_usage` deserialization and actual conditional
 * SSE usage-chunk emission in [ChatCompletionsFormat] and [CompletionsFormat].
 */
class InferenceRunnerStreamOptionsTest {

  private val json = Json { ignoreUnknownKeys = true }

  private fun recordingWriter(): Pair<StringBuilder, SseWriter> {
    val sb = StringBuilder()
    val writer = object : SseWriter {
      override val isCancelled: Boolean = false
      override val isStarted: Boolean = true
      override suspend fun start() = Unit
      override suspend fun respondInstead(response: HttpResponse.Json) = Unit
      override suspend fun emit(text: String) { sb.append(text) }
      override suspend fun finish() {}
    }
    return sb to writer
  }

  @Test
  fun includeUsageTrueEmitsUsageChunkInChatStream() = runBlocking {
    val req = json.decodeFromString<ChatRequest>(
      """{"messages":[],"stream":true,"stream_options":{"include_usage":true}}""",
    )
    val includeUsage = req.stream_options?.include_usage == true
    assertTrue(includeUsage)

    val (out, writer) = recordingWriter()
    val format = ChatCompletionsFormat("test-model", 1000L, null, null, json, includeUsage = includeUsage)
    format.emitHeader(writer)
    format.emitContentDelta(writer, "hi")
    format.emitCompletion(writer, "hi", "", promptTokens = 5, completionTokens = 2, ttfbMs = 10L, totalLatencyMs = 20L, reachedMaxTokens = false)

    val sse = out.toString()
    assertTrue("Expected usage chunk in SSE: $sse", sse.contains(""""usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}"""))
    assertTrue(sse.contains("data: [DONE]"))
  }

  @Test
  fun includeUsageFalseOmitsUsageChunkInChatStream() = runBlocking {
    val req = json.decodeFromString<ChatRequest>(
      """{"messages":[],"stream":true,"stream_options":{"include_usage":false}}""",
    )
    val includeUsage = req.stream_options?.include_usage == true
    assertFalse(includeUsage)

    val (out, writer) = recordingWriter()
    val format = ChatCompletionsFormat("test-model", 1000L, null, null, json, includeUsage = includeUsage)
    format.emitHeader(writer)
    format.emitContentDelta(writer, "hi")
    format.emitCompletion(writer, "hi", "", promptTokens = 5, completionTokens = 2, ttfbMs = 10L, totalLatencyMs = 20L, reachedMaxTokens = false)

    val sse = out.toString()
    assertFalse("Usage chunk must be omitted when include_usage=false: $sse", sse.contains(""""usage":"""))
    assertTrue(sse.contains("data: [DONE]"))
  }

  @Test
  fun missingStreamOptionsDefaultsToNoUsageChunkInCompletionsStream() = runBlocking {
    val req = json.decodeFromString<ChatRequest>(
      """{"messages":[],"stream":true}""",
    )
    assertNull(req.stream_options)
    val includeUsage = req.stream_options?.include_usage == true

    val (out, writer) = recordingWriter()
    val format = CompletionsFormat("test-model", 1000L, null, json, includeUsage = includeUsage)
    format.emitContentDelta(writer, "hello")
    format.emitCompletion(writer, "hello", "", promptTokens = 4, completionTokens = 1, ttfbMs = 10L, totalLatencyMs = 25L, reachedMaxTokens = false)

    assertFalse(out.toString().contains(""""usage":"""))
  }

  @Test
  fun includeUsageTrueEmitsUsageChunkInCompletionsStream() = runBlocking {
    val (out, writer) = recordingWriter()
    val format = CompletionsFormat("test-model", 1000L, null, json, includeUsage = true)
    format.emitContentDelta(writer, "hello")
    format.emitCompletion(writer, "hello", "", promptTokens = 4, completionTokens = 1, ttfbMs = 10L, totalLatencyMs = 25L, reachedMaxTokens = false)

    assertTrue(out.toString().contains(""""usage":{"prompt_tokens":4,"completion_tokens":1,"total_tokens":5}"""))
  }

  @Test
  fun streamOptionsWithoutIncludeUsageDefaultsToFalse() {
    val req = json.decodeFromString<ChatRequest>(
      """{"messages":[],"stream":true,"stream_options":{}}""",
    )
    assertEquals(false, req.stream_options?.include_usage)
  }

  @Test
  fun nonStreamingRequestRetainsStreamOptionsField() {
    val req = json.decodeFromString<ChatRequest>(
      """{"messages":[],"stream_options":{"include_usage":true}}""",
    )
    assertEquals(true, req.stream_options?.include_usage)
    assertNull(req.stream)
  }
}
