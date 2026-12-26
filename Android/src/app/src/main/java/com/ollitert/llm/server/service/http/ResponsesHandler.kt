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

import android.content.Context
import com.ollitert.llm.server.data.model.*
import com.ollitert.llm.server.data.allowlist.*
import com.ollitert.llm.server.data.storage.*
import com.ollitert.llm.server.data.repository.*
import com.ollitert.llm.server.data.prefs.*
import com.ollitert.llm.server.service.inference.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class ResponsesHandler(
  private val context: Context,
  private val json: Json,
  private val inferenceRunner: InferenceRunner,
  private val modelLifecycle: ModelLifecycle,
  private val logEvent: (String) -> Unit,
  private val nextRequestId: () -> String,
) {

  suspend fun handleResponses(
    body: String,
    captureBody: (String) -> Unit = {},
    captureResponse: (String) -> Unit = {},
    logId: String? = null,
    prefs: RequestPrefsSnapshot = RequestPrefsSnapshot(),
  ): HttpResponse {
    val requestId = nextRequestId()
    captureBody(body)
    val req = try {
      json.decodeFromString<ResponsesRequest>(body)
    } catch (e: IllegalArgumentException) {
      return httpBadRequest("Invalid JSON: ${e.message}")
    }
    val (messages, tools) = try {
      ResponsesConverter.toChatMessages(req) to ResponsesConverter.toToolSpecs(req.tools)
    } catch (e: IllegalArgumentException) {
      return httpBadRequest(e.message ?: "Invalid request")
    }
    val toolChoiceStr = PromptBuilder.resolveToolChoice(req.tool_choice)
    if (tools.isEmpty() && toolChoiceStr == "required") {
      return httpBadRequest("tool_choice required but tools empty")
    }
    val requestedId = BridgeUtils.resolveRequestedModelId(req.model)
    val model = when (val sel = modelLifecycle.selectModel(req.model)) {
      is ModelLifecycle.ModelSelection.Ok -> sel.model
      is ModelLifecycle.ModelSelection.Error -> return sel.toHttpResponse()
    }
    // Build prompt with progressive compaction if context window is exceeded
    if (req.messages != null && req.input != null) {
      logEvent("request_warning id=$requestId endpoint=/v1/responses detail=input_ignored_when_messages_present")
    }
    val trimPromptsResp = prefs.autoTrimPrompts
    val maxContextResp = model.maxContextTokens
    val hasTools = tools.isNotEmpty() && toolChoiceStr != "none"
    val useSchemaInjectionResp = hasTools && prefs.schemaInjectionToolCalling
    val usableMessages = modelLifecycle.replaceUnusableOldMedia(messages, model.llmSupportImage, hasAudio = false)
    val hasImageParts = model.llmSupportImage && usableMessages.any { message ->
      message.content.parts.any { it.type == "image_url" }
    }
    val compactionResultResp = PromptCompactor.compactChatPrompt(
      messages = usableMessages,
      tools = if (hasTools) tools else null,
      toolChoice = toolChoiceStr,
      chatTemplate = null,
      maxContext = maxContextResp,
      truncateHistory = prefs.autoTruncateHistory,
      trimPrompts = trimPromptsResp,
      interleaveImagePlaceholders = hasImageParts,
    )
    logCompactionResult(compactionResultResp, requestId, "/v1/responses", logId, maxContextResp, logEvent, compactionLogUpdater(logId))
    // With schema injection the runtime puts the tools into the prompt. The token counts
    // must include them.
    val countedPrompt = compactionResultResp.prompt
    val prompt = if (useSchemaInjectionResp) {
      val conversation = compactionResultResp.trimmed(
        PromptBuilder.buildChatPrompt(compactionResultResp.messages, chatTemplate = null, interleaveImagePlaceholders = hasImageParts),
      )
      PromptBuilder.withForcedCall(conversation, tools, toolChoiceStr, hasMedia = hasImageParts)
    } else {
      countedPrompt
    }
    val images = try {
      if (model.llmSupportImage) {
        compactionResultResp.remainingImages(modelLifecycle.decodeImageDataUris(compactionResultResp.messages), prompt)
      } else {
        emptyList()
      }
    } catch (e: InvalidMediaException) {
      return httpBadRequest(e.message.orEmpty())
    }
    // Store context utilization data in the log entry for per-request display
    recordContextUtilization(logId, countedPrompt, maxContextResp)
    logEvent("request_start id=$requestId endpoint=/v1/responses bodyLength=${body.length} promptChars=${prompt.length} images=${images.size} model=$requestedId resolved=${model.name}")

    if (prompt.isBlank() && images.isEmpty()) {
      logEvent("request_empty id=$requestId endpoint=/v1/responses")
      return emptyResponse(model.name, stream = req.stream == true, logId = logId)
    }

    val schemaInjectionProvidersResp = if (useSchemaInjectionResp) SchemaInjectionBridge.toolSpecsToProviders(tools) else emptyList()

    val sampler = resolveSamplerOverrides(model, prefs, req.temperature, req.top_p, req.top_k, req.max_output_tokens, req.seed?.toSamplerSeed(), logId)

    val maxOutputTokens = resolveMaxOutputTokens(prefs, req.max_output_tokens)

    return if (req.stream == true) {
      inferenceRunner.streamLlm(
        model = model,
        prompt = prompt,
        countedPrompt = countedPrompt,
        requestId = requestId,
        endpoint = "/v1/responses",
        timeoutSeconds = ServerPrefs.getTimeoutResponses(context),
        images = images,
        logId = logId,
        configSnapshot = sampler,
        json = json,
        tools = if (hasTools) tools else null,
        prefs = prefs,
        schemaInjectionProviders = schemaInjectionProvidersResp,
        maxOutputToken = maxOutputTokens,
      )
    } else {
      var schemaInjectionToolCallsResp: List<ToolCall> = emptyList()
      val result = inferenceRunner.runLlm(
        model = model,
        prompt = prompt,
        countedPrompt = countedPrompt,
        requestId = requestId,
        endpoint = "/v1/responses",
        timeoutSeconds = ServerPrefs.getTimeoutResponses(context),
        images = images,
        logId = logId,
        configSnapshot = sampler,
        prefs = prefs,
        schemaInjectionProviders = schemaInjectionProvidersResp,
        onNativeToolCalls = if (useSchemaInjectionResp) {
          { calls -> schemaInjectionToolCallsResp = calls }
        } else null,
        maxOutputToken = maxOutputTokens,
      )
      val answer = result.text ?: return handleBlockingInferenceError(result.error, logId, context)
      val text = result.withThinking(answer)

      // Check if the model output contains tool call(s)
      if (hasTools) {
        val toolCalls = if (useSchemaInjectionResp) {
          schemaInjectionToolCallsResp.ifEmpty { ToolCallParser.parseAll(answer, tools) }
        } else {
          ToolCallParser.parseAll(answer, tools)
        }
        if (toolCalls.isNotEmpty()) {
          if (logId != null) RequestLogStore.update(logId) { it.copy(hasToolCalls = true) }
          // Text before a native call is an answer. Text with a parsed call contains the call itself.
          val answerText = if (schemaInjectionToolCallsResp.isNotEmpty()) text else ""
          val responseJson = json.encodeToString(PayloadBuilders.responsesResponseWithToolCalls(model.name, toolCalls, promptLen = countedPrompt.length, text = answerText))
          captureResponse(responseJson)
          return httpOkJson(responseJson)
        }
      }

      val reachedMaxTokens = result.finishReason(answer, maxOutputTokens, model) == FinishReason.LENGTH
      val responseJson = json.encodeToString(
        PayloadBuilders.responsesResponseWithText(model.name, text, promptLen = countedPrompt.length, reachedMaxTokens = reachedMaxTokens),
      )
      captureResponse(responseJson)
      httpOkJson(responseJson)
    }
  }

  /** Empty response for /v1/responses — returns SSE or JSON depending on stream flag. */
  private fun emptyResponse(modelId: String, stream: Boolean, logId: String?): HttpResponse {
    val body = PayloadBuilders.responsesResponseWithText(modelId, "")
    return if (stream) {
      val payload = ResponseRenderer.buildTextSsePayload(modelId, "")
      HttpResponse.Sse { writer ->
        writer.emit(payload)
        writer.finish()
        if (logId != null) RequestLogStore.update(logId) { it.copy(isPending = false) }
      }
    } else {
      httpOkJson(json.encodeToString(body))
    }
  }
}
