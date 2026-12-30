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

package com.ollitert.llm.server

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ollitert.llm.server.data.allowlist.ModelAllowlistJson
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.service.http.AnthropicMessage
import com.ollitert.llm.server.service.http.AnthropicMessagesRequest
import com.ollitert.llm.server.service.http.AnthropicThinkingConfig
import com.ollitert.llm.server.service.http.AnthropicToolChoice
import com.ollitert.llm.server.service.http.AnthropicToolDef
import com.ollitert.llm.server.service.http.ChatChoice
import com.ollitert.llm.server.service.http.ChatContent
import com.ollitert.llm.server.service.http.ChatMessage
import com.ollitert.llm.server.service.http.ChatRequest
import com.ollitert.llm.server.service.http.ChatResponse
import com.ollitert.llm.server.service.http.InferenceTimings
import com.ollitert.llm.server.service.http.ResponseFormat
import com.ollitert.llm.server.service.http.StreamOptions
import com.ollitert.llm.server.service.http.ToolFunctionDef
import com.ollitert.llm.server.service.http.ToolSpec
import com.ollitert.llm.server.service.http.Usage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented test that verifies allowlist and HTTP API serialization works
 * after R8 optimization.
 *
 * kotlinx-serialization uses a compiler plugin (no reflection), so R8 is less likely
 * to break it than Gson — but this test catches any keep-rule gaps in release builds:
 *
 *   ./gradlew :app:connectedStableReleaseAndroidTest
 *
 * Gradle has this task only while `testBuildType = "release"` is set in app/build.gradle.kts.
 */
@RunWith(AndroidJUnit4::class)
class R8AllowlistSmokeTest {

  private val apiJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  @Test
  fun bundledAllowlistDeserializesAllModelsSuccessfully() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val json = context.assets.open("model_allowlist.json").bufferedReader().use { it.readText() }

    val allowlist = ModelAllowlistJson.decode(json)

    assertNotNull("Allowlist should not be null", allowlist)
    assertTrue("Allowlist should contain at least one model", allowlist.models.isNotEmpty())

    for (entry in allowlist.models) {
      assertTrue("Model name should not be blank", entry.name.isNotBlank())
      assertTrue("Model id should not be blank for ${entry.name}", entry.modelId.isNotBlank())
      assertTrue("Model file should not be blank for ${entry.name}", entry.modelFile.isNotBlank())
      assertTrue("Description should not be blank for ${entry.name}", entry.description.isNotBlank())
      assertTrue("sizeInBytes should be > 0 for ${entry.name}", entry.sizeInBytes > 0L)

      val config = entry.defaultConfig
      assertNotNull("defaultConfig should not be null for ${entry.name}", config)
      assertTrue(
        "accelerators should not be blank for ${entry.name}",
        !config.accelerators.isNullOrBlank(),
      )
      config.topK?.let { assertTrue("topK should be > 0 for ${entry.name}", it > 0) }
      config.maxTokens?.let { assertTrue("maxTokens should be > 0 for ${entry.name}", it > 0) }

      val model = entry.toModel()
      assertEquals(entry.name, model.name)
      if (entry.llmSupportImage == true) {
        assertTrue("${entry.name} should expose VISION capability", ModelCapability.VISION in model.capabilities)
      }
      if (entry.llmSupportAudio == true) {
        assertTrue("${entry.name} should expose AUDIO capability", ModelCapability.AUDIO in model.capabilities)
      }
      if (entry.llmSupportThinking == true) {
        assertTrue("${entry.name} should expose THINKING capability", ModelCapability.THINKING in model.capabilities)
      }
      if (entry.llmSupportTools == true) {
        assertTrue("${entry.name} should expose TOOLS capability", ModelCapability.TOOLS in model.capabilities)
      }
      if (entry.llmSupportSpeculativeDecoding == true) {
        assertTrue(
          "${entry.name} should expose SPECULATIVE_DECODING capability",
          ModelCapability.SPECULATIVE_DECODING in model.capabilities,
        )
      }
    }
  }

  @Test
  fun chatRequestAndResponseRoundTripUnderR8() {
    val request = ChatRequest(
      model = "Gemma-4-E2B-it",
      messages = listOf(
        ChatMessage(role = "system", content = ChatContent("You are helpful.")),
        ChatMessage(role = "user", content = ChatContent("Hello")),
      ),
      stream = true,
      stream_options = StreamOptions(include_usage = true),
      temperature = 0.7,
      top_p = 0.95,
      top_k = 64,
      max_tokens = 256,
      stop = listOf("\n", "###"),
      response_format = ResponseFormat(type = "json_object"),
      tools = listOf(
        ToolSpec(
          function = ToolFunctionDef(
            name = "get_time",
            description = "Returns the current time",
          ),
        ),
      ),
    )

    val encodedRequest = apiJson.encodeToString(request)
    val decodedRequest = apiJson.decodeFromString<ChatRequest>(encodedRequest)
    assertEquals(request, decodedRequest)

    val response = ChatResponse(
      id = "chatcmpl-r8-smoke",
      created = 1_700_000_000L,
      model = "Gemma-4-E2B-it",
      choices = listOf(
        ChatChoice(
          index = 0,
          message = ChatMessage(role = "assistant", content = ChatContent("Hi!")),
          finish_reason = "stop",
        ),
      ),
      usage = Usage(prompt_tokens = 12, completion_tokens = 4),
      timings = InferenceTimings(
        prompt_n = 12,
        prompt_ms = 24.0,
        prompt_per_token_ms = 2.0,
        prompt_per_second = 500.0,
        predicted_n = 4,
        predicted_ms = 80.0,
        predicted_per_token_ms = 20.0,
        predicted_per_second = 50.0,
      ),
    )

    val encodedResponse = apiJson.encodeToString(response)
    val decodedResponse = apiJson.decodeFromString<ChatResponse>(encodedResponse)
    assertEquals(response, decodedResponse)
  }

  @Test
  fun anthropicMessagesRequestRoundTripsUnderR8() {
    val request = AnthropicMessagesRequest(
      model = "Gemma-4-E2B-it",
      messages = listOf(
        AnthropicMessage(role = "user", content = JsonPrimitive("Summarize this.")),
      ),
      system = JsonPrimitive("Be brief."),
      max_tokens = 512,
      temperature = 0.5,
      top_p = 0.9,
      top_k = 40,
      stop_sequences = listOf("DONE"),
      stream = false,
      tools = listOf(
        AnthropicToolDef(
          name = "lookup",
          description = "Look up a value",
          input_schema = JsonObject(mapOf("type" to JsonPrimitive("object"))),
        ),
      ),
      tool_choice = AnthropicToolChoice(type = "auto"),
      thinking = AnthropicThinkingConfig(type = "enabled", budget_tokens = 128),
    )

    val encoded = apiJson.encodeToString(request)
    val decoded = apiJson.decodeFromString<AnthropicMessagesRequest>(encoded)
    assertEquals(request, decoded)
  }
}
