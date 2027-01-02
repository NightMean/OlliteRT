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
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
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
      return httpBadRequest("Invalid JSON: ${e.message}", e)
    }
    validateMaxTokensParam("max_output_tokens", req.max_output_tokens)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=/v1/responses param=$param value=${req.max_output_tokens}")
      return httpBadRequest(msg)
    }
    validateTemplateValues(req.chat_template_kwargs)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=/v1/responses param=$param")
      return httpBadRequest(msg)
    }
    val templateValues = templateValuesOf(req.chat_template_kwargs)
    val (messages, tools) = try {
      ResponsesConverter.toChatMessages(req) to ResponsesConverter.toToolSpecs(req.tools)
    } catch (e: IllegalArgumentException) {
      return httpBadRequest(e.message ?: "Invalid request", e)
    }
    val toolChoiceStr = PromptBuilder.resolveToolChoice(req.tool_choice)
    PromptBuilder.validateToolChoice(tools, toolChoiceStr)?.let { errMsg ->
      logEvent("request_rejected id=$requestId endpoint=/v1/responses param=tool_choice value=${BridgeUtils.safeClientLabel(toolChoiceStr)}")
      return httpBadRequest(errMsg).copy(loggableError = "tool_choice '${BridgeUtils.safeClientLabel(toolChoiceStr)}' does not match the tools")
    }
    val requestedId = BridgeUtils.resolveRequestedModelId(req.model)
    val model = when (val sel = modelLifecycle.selectModel(req.model)) {
      is ModelLifecycle.ModelSelection.Ok -> sel.model
      is ModelLifecycle.ModelSelection.Error -> return sel.toHttpResponse()
    }
    unsupportedMediaError(model, messages, endpointTakesAudio = false)?.let { return httpBadRequest(it) }
    // Build prompt with progressive compaction if context window is exceeded
    if (req.messages != null && req.input != null) {
      logEvent("request_warning id=$requestId endpoint=/v1/responses detail=input_ignored_when_messages_present")
    }
    val suppressPerModelSystem = !req.instructions.isNullOrBlank()
    val trimPromptsResp = prefs.autoTrimPrompts
    val maxContextResp = model.maxContextTokens
    val hasTools = tools.isNotEmpty() && toolChoiceStr != "none"
    val useSchemaInjectionResp = hasTools && prefs.schemaInjectionToolCalling
    val preparedMedia = modelLifecycle.prepareUnusableOldMedia(messages, model.llmSupportImage, hasAudio = false)
    val usableMessages = preparedMedia.messages
    val sendsHistoryAsMessages = useSchemaInjectionResp || templateValues.needMessages(usableMessages, hasTools)
    // To cut text from the start of such a conversation, whole messages must go first.
    val truncateHistoryResp = prefs.autoTruncateHistory || (sendsHistoryAsMessages && trimPromptsResp)
    val hasImageParts = model.llmSupportImage && usableMessages.any { message ->
      message.content.parts.any { it.type == "image_url" }
    }
    val perModelSystemChars = if (suppressPerModelSystem) 0 else customSystemPromptChars(context, model)
    val compactionResultResp = PromptCompactor.compactChatPrompt(
      messages = usableMessages,
      tools = if (hasTools) tools else null,
      toolChoice = toolChoiceStr,
      chatTemplate = null,
      maxContext = maxContextResp,
      truncateHistory = truncateHistoryResp,
      // With a history of messages, only the last input can be trimmed. That happens below.
      trimPrompts = trimPromptsResp && !sendsHistoryAsMessages,
      interleaveImagePlaceholders = hasImageParts && !useSchemaInjectionResp,
      reservedChars = perModelSystemChars,
      separateImageChars = { if (hasImageParts && useSchemaInjectionResp) SchemaInjectionBridge.imageChars(it) else 0 },
    )
    val schemaConversationMessages =
      if (sendsHistoryAsMessages) SchemaInjectionBridge.conversationMessages(compactionResultResp.messages) else emptyList()
    val schemaInjectionMessagesResp =
      if (sendsHistoryAsMessages) SchemaInjectionBridge.buildInitialMessages(schemaConversationMessages) else emptyList()
    val mediaSourceMessages =
      if (sendsHistoryAsMessages) SchemaInjectionBridge.lastTurnMessages(schemaConversationMessages) else compactionResultResp.messages
    val hasLastTurnImageParts = model.llmSupportImage && mediaSourceMessages.any { msg ->
      msg.content.parts.any { it.type == "image_url" }
    }
    var sentCompaction = compactionResultResp
    val prompt = if (sendsHistoryAsMessages) {
      val rawLastInput = SchemaInjectionBridge.buildLastUserInput(
        schemaConversationMessages,
        interleaveImagePlaceholders = hasLastTurnImageParts,
      )
      val reservedChars = perModelSystemChars +
        compactionResultResp.messages.filter { SchemaInjectionBridge.isInstruction(it) }.sumOf { it.content.text.length } +
        (if (useSchemaInjectionResp) tools.sumOf { SchemaInjectionBridge.toolSpecDescriptionJson(it).length } else 0) +
        schemaInjectionMessagesResp.sumOf { it.toString().length }
      val lastInput = compactionResultResp.trimmed(rawLastInput, maxContextResp, reservedChars, trimPromptsResp, hasLastTurnImageParts)
      sentCompaction = compactionResultResp.withTrimmedInput(rawLastInput, lastInput)
      PromptBuilder.withForcedCall(lastInput, tools, toolChoiceStr, hasMedia = hasLastTurnImageParts)
    } else {
      compactionResultResp.prompt
    }
    logCompactionResult(sentCompaction, requestId, "/v1/responses", logId, maxContextResp, logEvent, compactionLogUpdater(logId))
    // The runtime can get the tools and the history separately. The token counts must include them.
    val countedPrompt =
      if (suppressPerModelSystem) sentCompaction.prompt else promptToCount(context, model, sentCompaction.prompt)
    val (decodedImages, _) = try {
      modelLifecycle.decodeMediaPayloads(
        messages = mediaSourceMessages,
        includeImages = model.llmSupportImage,
        includeAudio = false,
        prepared = preparedMedia,
      )
    } catch (e: InvalidMediaException) {
      return httpBadRequest(e.message.orEmpty(), e)
    }
    val images = if (model.llmSupportImage) {
      sentCompaction.remainingImages(decodedImages, prompt)
    } else {
      emptyList()
    }
    // Store context utilization data in the log entry for per-request display
    recordContextUtilization(logId, countedPrompt, maxContextResp)
    logEvent("request_start id=$requestId logId=$logId endpoint=/v1/responses bodyLength=${body.length} promptChars=${prompt.length} images=${images.size} model=${BridgeUtils.safeClientLabel(requestedId)} resolved=${model.name}" +
      templateValues.logSuffix())

    if (prompt.isBlank() && images.isEmpty()) {
      logEvent("request_empty id=$requestId endpoint=/v1/responses")
      return emptyResponse(model.name, stream = req.stream == true, logId = logId)
    }

    val schemaInjectionProvidersResp = if (useSchemaInjectionResp) SchemaInjectionBridge.toolSpecsToProviders(tools) else emptyList()
    val prepareConversation: (() -> ConversationPreparation)? = if (sendsHistoryAsMessages || templateValues.values.isNotEmpty()) {
      {
        // A joined text already has the instructions of the request.
        val instructionMessages = if (sendsHistoryAsMessages) compactionResultResp.messages else emptyList()
        val perModelSystemPrompt = if (!suppressPerModelSystem && ServerPrefs.isCustomPromptsEnabled(context)) {
          ServerPrefs.getSystemPrompt(context, model.prefsKey)
        } else {
          ""
        }
        val sysInstruction = SchemaInjectionBridge.systemInstructionText(perModelSystemPrompt, instructionMessages)
          ?.let { Contents.of(listOf(Content.Text(it))) }
        ConversationPreparation(
          incrementalUserText = null,
          cacheGeneration = null,
          systemInstruction = sysInstruction,
          templateValues = templateValues.values,
        )
      }
    } else {
      null
    }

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
        schemaInjectionMessages = schemaInjectionMessagesResp,
        suppressPerModelSystem = suppressPerModelSystem,
        enableThinkingOverride = templateValues.enableThinking,
        prepareConversation = prepareConversation,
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
        schemaInjectionMessages = schemaInjectionMessagesResp,
        onNativeToolCalls = if (useSchemaInjectionResp) {
          { calls -> schemaInjectionToolCallsResp = calls }
        } else null,
        suppressPerModelSystem = suppressPerModelSystem,
        enableThinkingOverride = templateValues.enableThinking,
        prepareConversation = prepareConversation,
        maxOutputToken = maxOutputTokens,
      )
      val answer = result.text ?: return handleBlockingInferenceError(result, logId, context)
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
          // Text before a native call is an answer. Text with a parsed call contains the call itself,
          // so drop the raw call text but preserve any native thinking block.
          val answerText = when {
            schemaInjectionToolCallsResp.isNotEmpty() -> text
            !result.thinking.isNullOrEmpty() -> "<think>${result.thinking}</think>"
            else -> ""
          }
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
