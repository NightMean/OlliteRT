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

import com.ollitert.llm.server.service.http.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the /v1/messages response-envelope contract: every JSON body leaving the
 * endpoint must be Anthropic-shaped — including pre-stream failures on
 * `stream:true` requests, which previously leaked the OpenAI error envelope.
 */
class AnthropicEndpointReshapeTest {

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  private fun reshape(statusCode: Int, body: String) =
    reshapeAnthropicJsonResponse(
      json = json,
      response = HttpResponse.Json(statusCode, body),
      requestedModelId = "requested-model",
      requestId = "abc",
      matchedStopSequence = null,
    )

  @Test
  fun oaiErrorEnvelopesBecomeAnthropicEnvelopes() {
    val cases = mapOf(
      400 to "invalid_request_error",
      401 to "authentication_error",
      404 to "not_found_error",
      413 to "request_too_large",
      503 to "overloaded_error",
      500 to "api_error",
    )
    for ((status, expectedType) in cases) {
      val oaiBody =
        """{"error":{"message":"boom","type":"server_error","param":null,"code":null}}"""
      val resp = reshape(status, oaiBody)
      assertEquals(status, resp.statusCode)
      val root = json.parseToJsonElement(resp.body).jsonObject
      assertEquals("error", root["type"]!!.jsonPrimitive.content)
      val err = root["error"]!!.jsonObject
      assertEquals(expectedType, err["type"]!!.jsonPrimitive.content)
      assertEquals("boom", err["message"]!!.jsonPrimitive.content)
    }
  }

  @Test
  fun errorMessageContainsTheAdviceExactlyOnce() {
    for (message in listOf("out_of_memory", "out_of_memory — Send less.")) {
      val resp = toAnthropicError(json, httpInternalError(message, suggestion = "Send less."))
      val err = json.parseToJsonElement(resp.body).jsonObject["error"]!!.jsonObject
      assertEquals("out_of_memory — Send less.", err["message"]!!.jsonPrimitive.content)
    }
  }

  @Test
  fun successBodyIsReshapedToMessageEnvelope() {
    val oai =
      """{"id":"chatcmpl-1","model":"resolved","choices":[{"index":0,"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}"""
    val resp = reshape(200, oai)
    assertEquals(200, resp.statusCode)
    val root = json.parseToJsonElement(resp.body).jsonObject
    assertEquals("message", root["type"]!!.jsonPrimitive.content)
    assertEquals("end_turn", root["stop_reason"]!!.jsonPrimitive.content)
  }

  @Test
  fun matchedStopSequenceYieldsStopSequenceReasonAndEcho() {
    val oai =
      """{"id":"chatcmpl-1","model":"resolved","choices":[{"index":0,"message":{"role":"assistant","content":"hello "},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}"""
    val resp = reshapeAnthropicJsonResponse(
      json = json,
      response = HttpResponse.Json(200, oai),
      requestedModelId = "requested-model",
      requestId = "abc",
      matchedStopSequence = "END",
    )
    assertEquals(200, resp.statusCode)
    val root = json.parseToJsonElement(resp.body).jsonObject
    assertEquals("stop_sequence", root["stop_reason"]!!.jsonPrimitive.content)
    assertEquals("END", root["stop_sequence"]!!.jsonPrimitive.content)
  }

  @Test
  fun messagesThinkingBudgetReachesChatPipeline() = runTest {
    val endpointHandlers = mockk<EndpointHandlers>(relaxed = true)
    coEvery {
      endpointHandlers.runChatCompletion(
        req = any(),
        captureResponse = any(),
        logId = any(),
        prefs = any(),
        suppressPerModelSystem = any(),
        bodyLength = any(),
        endpoint = any(),
        useAnthropicStream = any(),
        enableThinkingOverride = any(),
        thinkingBudgetTokens = any(),
      )
    } returns ChatCompletionExecution(httpBadRequest("test"))
    val handler = AnthropicEndpointHandlers(json, endpointHandlers) { "request-1" }

    handler.handleMessages(
      body = """{"model":"local","max_tokens":64,"messages":[{"role":"user","content":"hello"}],"thinking":{"type":"enabled","budget_tokens":1024}}""",
    )

    coVerify(exactly = 1) {
      endpointHandlers.runChatCompletion(
        req = any(),
        captureResponse = any(),
        logId = null,
        prefs = any(),
        suppressPerModelSystem = false,
        bodyLength = any(),
        endpoint = "/v1/messages",
        useAnthropicStream = false,
        enableThinkingOverride = true,
        thinkingBudgetTokens = 1024,
      )
    }
  }

  @Test
  fun messagesUsesCompletionStopMetadataForWireAndCapturedResponse() = runTest {
    val endpointHandlers = mockk<EndpointHandlers>()
    val oai =
      """{"id":"chatcmpl-1","model":"resolved","choices":[{"index":0,"message":{"role":"assistant","content":"hello "},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}"""
    coEvery {
      endpointHandlers.runChatCompletion(
        req = any(),
        captureResponse = any(),
        logId = any(),
        prefs = any(),
        suppressPerModelSystem = any(),
        bodyLength = any(),
        endpoint = any(),
        useAnthropicStream = any(),
        enableThinkingOverride = any(),
        thinkingBudgetTokens = any(),
      )
    } returns ChatCompletionExecution(HttpResponse.Json(200, oai), matchedStopSequence = "END")
    val handler = AnthropicEndpointHandlers(json, endpointHandlers) { "request-1" }
    var captured = ""

    val response = handler.handleMessages(
      body = """{"model":"local","max_tokens":64,"messages":[{"role":"user","content":"hello"}],"stop_sequences":["END"]}""",
      captureResponse = { captured = it },
    ) as HttpResponse.Json

    assertEquals(response.body, captured)
    val root = json.parseToJsonElement(response.body).jsonObject
    assertEquals("stop_sequence", root["stop_reason"]!!.jsonPrimitive.content)
    assertEquals("END", root["stop_sequence"]!!.jsonPrimitive.content)
  }

  @Test
  fun messagesDoesNotDoubleInvokeNextRequestIdAndUsesExecutionRequestId() = runTest {
    val endpointHandlers = mockk<EndpointHandlers>()
    val oai =
      """{"id":"chatcmpl-1","model":"resolved","choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""
    coEvery {
      endpointHandlers.runChatCompletion(
        req = any(),
        captureResponse = any(),
        logId = any(),
        prefs = any(),
        suppressPerModelSystem = any(),
        bodyLength = any(),
        endpoint = any(),
        useAnthropicStream = any(),
        enableThinkingOverride = any(),
        thinkingBudgetTokens = any(),
      )
    } returns ChatCompletionExecution(HttpResponse.Json(200, oai), requestId = "req-42")
    var outerIdCalls = 0
    val handler = AnthropicEndpointHandlers(json, endpointHandlers) {
      outerIdCalls++
      "outer-id"
    }

    val response = handler.handleMessages(
      body = """{"model":"local","max_tokens":64,"messages":[{"role":"user","content":"hello"}]}""",
    ) as HttpResponse.Json

    assertEquals(0, outerIdCalls)
    val root = json.parseToJsonElement(response.body).jsonObject
    assertEquals("msg_req-42", root["id"]!!.jsonPrimitive.content)
  }

  @Test
  fun resolveThinkingOverrideEnablesThinkingWhenPositiveBudgetPresentAndNotDisabled() {
    val handler = AnthropicEndpointHandlers(json, mockk(relaxed = true)) { "id" }
    assertEquals(true, handler.resolveThinkingOverride(AnthropicThinkingConfig(type = "adaptive", budget_tokens = 2048)))
    assertEquals(true, handler.resolveThinkingOverride(AnthropicThinkingConfig(type = "enabled", budget_tokens = null)))
    assertEquals(false, handler.resolveThinkingOverride(AnthropicThinkingConfig(type = "disabled", budget_tokens = 2048)))
    assertEquals(null, handler.resolveThinkingOverride(AnthropicThinkingConfig(type = "adaptive", budget_tokens = null)))
    assertEquals(null, handler.resolveThinkingOverride(null))
  }

  @Test
  fun countTokensIncludesImageTokenEstimate() = runTest {
    val handler = AnthropicEndpointHandlers(json, mockk(relaxed = true)) { "id" }
    val textOnly = handler.handleCountTokens(
      body = """{"model":"local","messages":[{"role":"user","content":"describe"}]}""",
    ) as HttpResponse.Json
    val withImage = handler.handleCountTokens(
      body = """{"model":"local","messages":[{"role":"user","content":[{"type":"text","text":"describe"},{"type":"image","source":{"type":"base64","media_type":"image/png","data":"AAAA"}}]}]}""",
    ) as HttpResponse.Json

    val textTokens = json.parseToJsonElement(textOnly.body).jsonObject["input_tokens"]!!.jsonPrimitive.content.toInt()
    val imageTokens = json.parseToJsonElement(withImage.body).jsonObject["input_tokens"]!!.jsonPrimitive.content.toInt()
    assertEquals(textTokens + 256, imageTokens)
  }
}
