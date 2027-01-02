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

import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.service.formats.ChatCompletionsFormat
import com.ollitert.llm.server.service.http.KtorSseWriterImpl
import io.mockk.mockk
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicReference

class StreamStopSequenceTest {
  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

  /** The text that a client receives when the model generates [tokens]. */
  private fun streamedText(
    stops: List<String>,
    vararg tokens: String,
    maxOutputToken: Int? = null,
    onFinished: (isReusable: Boolean) -> Unit = {},
  ): String = runBlocking {
    val output = StringWriter()
    val writer = KtorSseWriterImpl().apply { open(output) }
    val format = ChatCompletionsFormat("m", 1L, stopSequences = stops, tools = null, json = json, includeUsage = false)
    val state = StreamState(
      context = mockk(relaxed = true), model = Model(name = "m"), requestId = "r", endpoint = "/v1/chat/completions",
      logId = null, streamStartMs = 0L, keepPartial = false, inferenceControl = AtomicReference(null),
      onConversationFinished = { isReusable, _, _ -> onFinished(isReusable) },
    )
    for ((index, token) in tokens.withIndex()) {
      state.handleToken(
        StreamEvent.Token(token, done = index == tokens.lastIndex, thought = null), format, writer, prompt = "p",
        maxOutputToken = maxOutputToken, prefs = RequestPrefsSnapshot(), streamPreview = false,
        channel = Channel(Channel.UNLIMITED), capturedNativeToolCalls = AtomicReference(null), answerEnd = AtomicReference(null),
      )
    }
    output.toString().lines().filter { it.startsWith("data: {") }.joinToString("") { line ->
      json.parseToJsonElement(line.removePrefix("data: ")).jsonObject.getValue("choices").jsonArray
        .firstOrNull()?.jsonObject?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.content.orEmpty()
    }
  }

  @Test
  fun stopSequenceInSeveralTokensNeverReachesTheClient() {
    assertEquals("Hi", streamedText(listOf("\n\nUser:"), "Hi", "\n", "\nUs", "er: more", " text", ""))
  }

  /** The runtime then has no end of the answer, so the next message would continue it. */
  @Test
  fun anAnswerCutAtTheTokenLimitIsNotContinued() {
    val isReusable = mutableListOf<Boolean>()
    for (limit in listOf(2, 50)) streamedText(emptyList(), "Hi", " you", "", maxOutputToken = limit) { isReusable += it }
    streamedText(emptyList(), "<|tool_call>call:turn_on{na", "", maxOutputToken = 50) { isReusable += it }
    assertEquals(listOf(false, true, false), isReusable)
  }

  @Test
  fun textThatOnlyLooksLikeAStopSequenceIsNotLost() {
    assertEquals("Hi\n\nUsual text\n", streamedText(listOf("\n\nUser:"), "Hi", "\n\nUs", "ual text", "\n", ""))
  }
}
