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

import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Wire-up for the Anthropic Messages API endpoints.
 *
 * The actual chat-completion machinery lives in [EndpointHandlers.runChatCompletion];
 * this class converts the Anthropic body, captures the raw Anthropic body for the
 * request log, and re-shapes the OAI response to the Anthropic envelope before it
 * reaches the captured-response sink.
 *
 * Streaming requests (`stream:true`) reuse the same pipeline: pre-stream failures
 * come back as JSON and are re-shaped into Anthropic error envelopes below, while
 * successful streams dispatch to `streamMessagesLlm` and emit Anthropic SSE events
 * directly.
 */
class AnthropicEndpointHandlers(
  private val json: Json,
  private val endpointHandlers: EndpointHandlers,
  @Suppress("unused") private val nextRequestId: () -> String,
) {

  /** Non-streaming `POST /v1/messages` handler. Streaming branch added in P6+. */
  suspend fun handleMessages(
    body: String,
    captureBody: (String) -> Unit = {},
    captureResponse: (String) -> Unit = {},
    logId: String? = null,
    prefs: RequestPrefsSnapshot = RequestPrefsSnapshot(),
  ): HttpResponse {
    captureBody(body)
    val anthropicReq = try {
      AnthropicConverter.parseRequest(json, body)
    } catch (e: AnthropicConversionError) {
      return httpAnthropicError(400, e.errorType, e.message)
    }

    val convertedReq = try {
      AnthropicConverter.toInternalChatRequest(anthropicReq)
    } catch (e: AnthropicConversionError) {
      return httpAnthropicError(400, e.errorType, e.message)
    } catch (e: IllegalArgumentException) {
      return httpAnthropicError(400, "invalid_request_error", "Invalid request: ${e.message}")
    }
    ServerMetrics.incrementMessagesRequests()

    val execution = endpointHandlers.runChatCompletion(
      req = convertedReq,
      logId = logId,
      prefs = prefs,
      suppressPerModelSystem = anthropicReq.system != null,
      bodyLength = body.length,
      endpoint = "/v1/messages",
      useAnthropicStream = anthropicReq.stream == true,
      enableThinkingOverride = resolveThinkingOverride(anthropicReq.thinking),
      thinkingBudgetTokens = resolveThinkingBudget(anthropicReq.thinking),
    )

    return when (val response = execution.response) {
      is HttpResponse.Json -> {
        // Non-streaming success AND pre-stream failures both land here. Success
        // bodies are re-shaped OAI chat responses; non-200 bodies are OAI-shaped
        // errors from runChatCompletion (model selection, validation, busy server)
        // that must be converted even when the client asked for streaming —
        // Anthropic SDKs reject the OpenAI envelope on /v1/messages.
        val reshaped = reshapeAnthropicJsonResponse(
          json,
          response,
          anthropicReq.model ?: "local",
          execution.requestId.ifBlank { null },
          execution.matchedStopSequence,
        )
        captureResponse(reshaped.body)
        reshaped
      }
      // SSE responses already carry Anthropic-shaped events because runChatCompletion
      // dispatched to streamMessagesLlm when useAnthropicStream was true.
      else -> response
    }
  }

  /**
   * Map the Anthropic `thinking` config to the per-request override threaded into
   * the inference runner. `{type:"disabled"}` forces thinking off; `{type:"enabled"}`
   * or any non-disabled config with a positive `budget_tokens` forces thinking on
   * (consistent with [resolveThinkingBudget]); `{type:"adaptive"}` without a budget
   * or an absent config leaves the model's persisted setting in charge.
   */
  internal fun resolveThinkingOverride(config: AnthropicThinkingConfig?): Boolean? = when {
    config == null -> null
    config.type == "disabled" -> false
    config.type == "enabled" -> true
    config.budget_tokens != null && config.budget_tokens > 0 -> true
    else -> null
  }

  /**
   * Extract the reasoning token budget for the native thinking channel. A budget
   * implies enabled thinking for this turn; null keeps model-default behavior.
   */
  internal fun resolveThinkingBudget(config: AnthropicThinkingConfig?): Int? {
    if (config == null || config.type == "disabled") return null
    return config.budget_tokens?.takeIf { it > 0 }
  }

  /**
   * `POST /v1/messages/count_tokens` — estimate input tokens for a request body.
   *
   * Intentionally skips model selection: the Anthropic spec lets clients call this
   * with no model loaded, and Claude Code does so before the first inference. The
   * estimate uses the same charLen/4 heuristic as the rest of the server.
   */
  suspend fun handleCountTokens(
    body: String,
    captureBody: (String) -> Unit = {},
    captureResponse: (String) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") logId: String? = null,
    @Suppress("UNUSED_PARAMETER") prefs: RequestPrefsSnapshot = RequestPrefsSnapshot(),
  ): HttpResponse {
    captureBody(body)
    val anthropicReq = try {
      AnthropicConverter.parseRequest(json, body)
    } catch (e: AnthropicConversionError) {
      return httpAnthropicError(400, e.errorType, e.message)
    }
    // count_tokens accepts the same body as /v1/messages but max_tokens is not required.
    val converted = try {
      AnthropicConverter.toInternalChatRequest(
        anthropicReq.copy(max_tokens = anthropicReq.max_tokens ?: 1)
      )
    } catch (e: AnthropicConversionError) {
      return httpAnthropicError(400, e.errorType, e.message)
    } catch (e: IllegalArgumentException) {
      return httpAnthropicError(400, "invalid_request_error", "Invalid request: ${e.message}")
    }

    val tools = converted.tools.orEmpty()
    val toolChoiceStr = PromptBuilder.resolveToolChoice(converted.tool_choice)
    val imageCount = converted.messages.sumOf { msg ->
      msg.content.parts.count { it.type == "image_url" }
    }
    val prompt = if (tools.isNotEmpty() && toolChoiceStr != "none") {
      PromptBuilder.buildToolAwarePrompt(
        converted.messages,
        tools,
        toolChoiceStr,
        chatTemplate = null,
        interleaveImagePlaceholders = true,
      )
    } else {
      PromptBuilder.buildChatPrompt(
        converted.messages,
        chatTemplate = null,
        interleaveImagePlaceholders = true,
      )
    }

    val textTokens = estimateTokens(prompt.replace(PromptBuilder.IMAGE_PLACEHOLDER, ""))
    // Vision encoders (e.g. SigLIP/Gemma) expand each image to roughly 256 tokens.
    val tokens = textTokens + imageCount * ESTIMATED_TOKENS_PER_IMAGE
    val responseJson = """{"input_tokens":$tokens}"""
    captureResponse(responseJson)
    return httpOkJson(responseJson)
  }

  companion object {
    private const val ESTIMATED_TOKENS_PER_IMAGE = 256
  }
}

/**
 * Pure re-shaper for OAI JSON bodies on /v1/messages — success bodies become
 * Anthropic message envelopes, non-200 OAI error envelopes become Anthropic error
 * envelopes. Top-level and internal so the protocol contract is unit-testable
 * without Android dependencies ([AnthropicEndpointHandlers] needs a Context-backed
 * [EndpointHandlers]).
 */
internal fun reshapeAnthropicJsonResponse(
  json: Json,
  response: HttpResponse.Json,
  requestedModelId: String,
  requestId: String?,
  matchedStopSequence: String?,
): HttpResponse.Json {
  if (response.statusCode == 200) {
    val body = try {
      AnthropicConverter.toAnthropicResponse(
        json = json,
        oaiResponseBody = response.body,
        requestedModelId = requestedModelId,
        requestId = requestId,
        matchedStopSequence = matchedStopSequence,
      )
    } catch (e: AnthropicConversionError) {
      return httpAnthropicError(500, e.errorType, e.message)
    } catch (e: Exception) {
      return httpAnthropicError(
        500,
        "api_error",
        "Failed to re-shape upstream response: ${e.message ?: e.javaClass.simpleName}",
      )
    }
    return response.copy(body = body)
  }
  return toAnthropicError(json, response)
}

/** Changes an OpenAI error answer to the Anthropic format and keeps its headers, such as Retry-After. */
internal fun toAnthropicError(json: Json, response: HttpResponse.Json): HttpResponse.Json {
  val message = try {
    val error = json.parseToJsonElement(response.body).jsonObject.getValue("error").jsonObject
    val text = error.getValue("message").jsonPrimitive.content
    val suggestion = error["suggestion"]?.jsonPrimitive?.content
    // The Anthropic format has no field for the advice. Model errors already have it in the message.
    if (suggestion == null || suggestion in text) text else "$text — $suggestion"
  } catch (_: Exception) {
    response.body
  }
  val errorType = when (response.statusCode) {
    400, 405, 408, 415 -> "invalid_request_error"
    401 -> "authentication_error"
    403 -> "permission_error"
    404 -> "not_found_error"
    413 -> "request_too_large"
    503 -> "overloaded_error"
    else -> "api_error"
  }
  return response.copy(body = ResponseRenderer.renderAnthropicError(errorType, message))
}
