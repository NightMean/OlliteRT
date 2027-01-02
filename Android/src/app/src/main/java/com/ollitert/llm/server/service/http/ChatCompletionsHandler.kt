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
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.service.inference.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Result of the shared chat pipeline, including protocol-neutral completion metadata. */
internal data class ChatCompletionExecution(
  val response: HttpResponse,
  val matchedStopSequence: String? = null,
  val requestId: String = "",
)

internal class ChatCompletionsHandler(
  private val context: Context,
  private val json: Json,
  private val inferenceRunner: InferenceRunner,
  private val modelLifecycle: ModelLifecycle,
  private val logEvent: (String) -> Unit,
  private val nextRequestId: () -> String,
) {

  suspend fun handleChatCompletion(
    body: String,
    captureBody: (String) -> Unit = {},
    captureResponse: (String) -> Unit = {},
    logId: String? = null,
    prefs: RequestPrefsSnapshot = RequestPrefsSnapshot(),
  ): HttpResponse {
    captureBody(body)
    val req = try {
      json.decodeFromString<ChatRequest>(body)
    } catch (e: IllegalArgumentException) {
      return httpBadRequest("Invalid JSON: ${e.message}", e)
    }
    return runChatCompletion(
      req = req,
      captureResponse = captureResponse,
      logId = logId,
      prefs = prefs,
      suppressPerModelSystem = false,
      bodyLength = body.length,
      endpoint = "/v1/chat/completions",
    ).response
  }

  /**
   * Core chat-completion pipeline. Extracted so the Anthropic /v1/messages handler can
   * convert its request to ChatRequest and reuse the entire prompt-compaction →
   * inference → response-shaping flow without duplicating logic.
   *
   * Body capture is the caller's responsibility — the captured string is endpoint-specific
   * (raw OAI body for /v1/chat/completions, raw Anthropic body for /v1/messages).
   */
  suspend fun runChatCompletion(
    req: ChatRequest,
    captureResponse: (String) -> Unit = {},
    logId: String? = null,
    prefs: RequestPrefsSnapshot = RequestPrefsSnapshot(),
    suppressPerModelSystem: Boolean = false,
    bodyLength: Int = 0,
    endpoint: String = "/v1/chat/completions",
    // When true the streaming branch returns an Anthropic SSE response built by
    // streamMessagesLlm instead of the OAI streamChatLlm. The non-stream branch
    // is unaffected — the Anthropic handler re-shapes the OAI JSON response itself.
    useAnthropicStream: Boolean = false,
    // Per-request thinking override (null falls back to model.isThinkingEnabled).
    enableThinkingOverride: Boolean? = null,
    // Reasoning token budget override (Anthropic thinking.budget_tokens) applied
    // via the native thinking channel. Implies thinking enabled for this turn.
    thinkingBudgetTokens: Int? = null,
  ): ChatCompletionExecution {
    val requestId = nextRequestId()
    validateNParam(req.n)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=$endpoint param=$param value=${req.n}")
      return ChatCompletionExecution(httpBadRequest(msg), requestId = requestId)
    }
    validateMaxTokensParam("max_tokens", req.max_tokens)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=$endpoint param=$param value=${req.max_tokens}")
      return ChatCompletionExecution(httpBadRequest(msg), requestId = requestId)
    }
    validateMaxTokensParam("max_completion_tokens", req.max_completion_tokens)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=$endpoint param=$param value=${req.max_completion_tokens}")
      return ChatCompletionExecution(httpBadRequest(msg), requestId = requestId)
    }
    val toolChoiceStr = PromptBuilder.resolveToolChoice(req.tool_choice)
    PromptBuilder.validateToolChoice(req.tools.orEmpty(), toolChoiceStr)?.let { errMsg ->
      logEvent("request_rejected id=$requestId endpoint=$endpoint param=tool_choice value=${BridgeUtils.safeClientLabel(toolChoiceStr)}")
      return ChatCompletionExecution(httpBadRequest(errMsg).copy(loggableError = "tool_choice '${BridgeUtils.safeClientLabel(toolChoiceStr)}' does not match the tools"), requestId = requestId)
    }
    validateTemplateValues(req.chat_template_kwargs)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=$endpoint param=$param")
      return ChatCompletionExecution(httpBadRequest(msg), requestId = requestId)
    }
    val templateValues = templateValuesOf(req.chat_template_kwargs)
    val requestedId = BridgeUtils.resolveRequestedModelId(req.model)
    val model = when (val sel = modelLifecycle.selectModel(req.model)) {
      is ModelLifecycle.ModelSelection.Ok -> sel.model
      is ModelLifecycle.ModelSelection.Error -> return ChatCompletionExecution(sel.toHttpResponse(), requestId = requestId)
    }
    unsupportedMediaError(model, req.messages)?.let { errMsg ->
      return ChatCompletionExecution(httpBadRequest(errMsg), requestId = requestId)
    }
    // Build prompt with progressive compaction if context window is exceeded.
    // Two independent toggles: "Truncate History" (drop older messages) and
    // "Trim Prompt" (hard-cut as last resort).
    val tools = req.tools.orEmpty()
    val hasTools = tools.isNotEmpty() && toolChoiceStr != "none"
    val useSchemaInjection = hasTools && prefs.schemaInjectionToolCalling
    val schemaInjectionProviders = if (useSchemaInjection) SchemaInjectionBridge.toolSpecsToProviders(tools) else emptyList()
    val preparedMedia = modelLifecycle.prepareUnusableOldMedia(req.messages, model.llmSupportImage, model.llmSupportAudio)
    val messages = preparedMedia.messages
    // A template that needs values also needs to see each message. In one joined text, a translation
    // model would translate the role names and the earlier messages too. Not with media, because the
    // runtime gets images and audio only with the last turn.
    val needsMessages = templateValues.values.isNotEmpty() && !hasTools &&
      messages.none { msg -> msg.content.parts.any { it.type == "image_url" || it.type == "input_audio" } }
    val sendsHistoryAsMessages = useSchemaInjection || needsMessages
    // To cut text from the start of such a conversation, whole messages must go first.
    val truncateHistory = prefs.autoTruncateHistory || (sendsHistoryAsMessages && prefs.autoTrimPrompts)
    val trimPrompts = prefs.autoTrimPrompts
    val maxContext = model.maxContextTokens

    // Insert image placeholder tokens in the prompt when the model supports vision and the
    // request contains image_url parts. This allows the inference layer to interleave
    // Content.Text and Content.ImageBytes at the correct conversation positions.
    val hasImageParts = model.llmSupportImage && messages.any { msg ->
      msg.content.parts.any { it.type == "image_url" }
    }

    val perModelSystemChars = if (suppressPerModelSystem) 0 else customSystemPromptChars(context, model)
    val compactionResult = PromptCompactor.compactChatPrompt(
      messages = messages,
      tools = if (hasTools) tools else null,
      toolChoice = toolChoiceStr,
      chatTemplate = null,
      maxContext = maxContext,
      truncateHistory = truncateHistory,
      // With a history of messages, only the last input can be trimmed. That happens below.
      trimPrompts = trimPrompts && !sendsHistoryAsMessages,
      interleaveImagePlaceholders = hasImageParts && !useSchemaInjection,
      reservedChars = perModelSystemChars,
      separateImageChars = { if (hasImageParts && useSchemaInjection) SchemaInjectionBridge.imageChars(it) else 0 },
    )

    // Keep instruction-only requests usable while sending normal instructions separately.
    val schemaConversationMessages =
      if (sendsHistoryAsMessages) SchemaInjectionBridge.conversationMessages(compactionResult.messages) else emptyList()
    val schemaInjectionMessages = if (sendsHistoryAsMessages) SchemaInjectionBridge.buildInitialMessages(schemaConversationMessages) else emptyList()
    // In a history of messages, earlier turns go into initialMessages as text (with media notes);
    // only the last turn's media should be attached to the final sendMessageStream call.
    val mediaSourceMessages =
      if (sendsHistoryAsMessages) SchemaInjectionBridge.lastTurnMessages(schemaConversationMessages) else compactionResult.messages
    val hasLastTurnImageParts = model.llmSupportImage && mediaSourceMessages.any { msg ->
      msg.content.parts.any { it.type == "image_url" }
    }
    val hasLastTurnAudioParts = model.llmSupportAudio && mediaSourceMessages.any { msg ->
      msg.content.parts.any { it.type == "input_audio" }
    }

    // json_schema requests with an actual schema use native constrained decoding
    // (engine enforces valid JSON) — the prompt hint is skipped for them since it
    // would only fight the grammar constraint.
    val responseFormatSchema = req.response_format?.constrainedJsonSchema()
    // OpenAI penalties → native RepetitionPenaltyConfig. Honors the "ignore client
    // sampler params" setting; clamped to the OpenAI spec range [-2, 2].
    val frequencyPenalty = resolvePenalty(prefs, req.frequency_penalty)
    val presencePenalty = resolvePenalty(prefs, req.presence_penalty)
    // Apply response_format JSON mode prompt injection
    val isJsonResponseFormat = req.response_format?.type == "json_object" || req.response_format?.type == "json_schema"
    var sentCompaction = compactionResult
    val prompt = if (sendsHistoryAsMessages) {
      val rawLastInput = SchemaInjectionBridge.buildLastUserInput(
        schemaConversationMessages,
        interleaveImagePlaceholders = hasLastTurnImageParts,
      )
      val reservedChars = perModelSystemChars +
        compactionResult.messages.filter { SchemaInjectionBridge.isInstruction(it) }.sumOf { it.content.text.length } +
        (if (useSchemaInjection) tools.sumOf { SchemaInjectionBridge.toolSpecDescriptionJson(it).length } else 0) +
        schemaInjectionMessages.sumOf { it.toString().length }
      val lastInput = compactionResult.trimmed(rawLastInput, maxContext, reservedChars, trimPrompts, hasLastTurnImageParts)
      sentCompaction = compactionResult.withTrimmedInput(rawLastInput, lastInput)
      val hasMedia = hasLastTurnImageParts || hasLastTurnAudioParts
      InferenceRunner.applyResponseFormat(
        PromptBuilder.withForcedCall(lastInput, tools, toolChoiceStr, hasMedia),
        req.response_format,
      )
    } else {
      InferenceRunner.applyResponseFormat(compactionResult.prompt, req.response_format)
    }
    logCompactionResult(sentCompaction, requestId, endpoint, logId, maxContext, logEvent, compactionLogUpdater(logId))
    // The runtime can get the tools and the history separately. The token counts must include them.
    val sentPrompt = if (sendsHistoryAsMessages) sentCompaction.prompt else prompt
    val countedPrompt = if (suppressPerModelSystem) sentPrompt else promptToCount(context, model, sentPrompt)
    // Store context utilization data in the log entry for per-request display
    recordContextUtilization(logId, countedPrompt, maxContext)
    // Decode multimodal payloads once, reusing any already-decoded historical turns and
    // enforcing shared count/size caps.
    val (decodedImages, audioClips) = try {
      modelLifecycle.decodeMediaPayloads(
        messages = mediaSourceMessages,
        includeImages = model.llmSupportImage,
        includeAudio = model.llmSupportAudio,
        prepared = preparedMedia,
      )
    } catch (e: InvalidMediaException) {
      return ChatCompletionExecution(httpBadRequest(e.message.orEmpty(), e), requestId = requestId)
    }
    val images = if (model.llmSupportImage) {
      sentCompaction.remainingImages(decodedImages, sentText = prompt)
    } else {
      emptyList()
    }

    // Read once: the saved setting can change before the conversation is prepared.
    val effectiveThinkingEnabled = model.llmSupportThinking && (
      enableThinkingOverride
        ?: templateValues.enableThinking
        ?: if (thinkingBudgetTokens != null && thinkingBudgetTokens > 0) true else model.isThinkingEnabled
    )
    val effectiveThinkingBudget = if (effectiveThinkingEnabled) {
      thinkingBudgetTokens?.takeIf { it > 0 }
        ?: model.configValues.thinkingBudgetTokens()?.takeIf { it > 0 }
    } else null

    logEvent("request_start id=$requestId logId=$logId endpoint=$endpoint bodyLength=$bodyLength promptChars=${prompt.length} images=${images.size} audio=${audioClips.size} model=${BridgeUtils.safeClientLabel(requestedId)} resolved=${model.name}" +
      (effectiveThinkingBudget?.let { " thinkBudget=$it" } ?: "") +
      // The names show what the template got. The values can be text of the user, such as a glossary.
      (templateValues.values.keys.takeIf { it.isNotEmpty() }?.joinToString(",", " templateValues=") { BridgeUtils.safeClientLabel(it) } ?: ""))

    if (prompt.isBlank() && images.isEmpty() && audioClips.isEmpty()) {
      logEvent("request_empty id=$requestId endpoint=$endpoint")
      // The Anthropic API also rejects this, and an empty answer is not valid in its format.
      if (endpoint == "/v1/messages") return ChatCompletionExecution(httpBadRequest("messages: text content must not be empty"), requestId = requestId)
      return ChatCompletionExecution(
        emptyChatResponse(model.name, stream = req.stream == true, logId = logId),
        requestId = requestId,
      )
    }

    // KV-cache reuse detection. LiteRT's Conversation API renders the prompt
    // template incrementally — when we keep the same Conversation alive and
    // append the new user turn via Message.user(text), the SDK only prefills
    // the new portion. We detect "this request extends the previous conversation"
    // by comparing the request's history (all but the last user message) to the
    // server's cached state, then log and dispatch the safe incremental path.
    // The prepared messages, because the model saw a note in place of old media that it cannot read.
    val requestSystemPrompt = if (sendsHistoryAsMessages) {
      SchemaInjectionBridge.systemInstructionText("", messages).orEmpty()
    } else {
      messages.filter { it.role == "system" }.joinToString("\u0000") { it.content.text }
    }
    // Not for tool_choice "none": the runtime then does not get the tools.
    val nativeTools = if (useSchemaInjection) tools.map(SchemaInjectionBridge::toolSpecDescriptionJson) else emptyList()
    // The text that forces a tool call is for one turn. It must not stay in the history.
    val hasForcedCall = useSchemaInjection && PromptBuilder.forcedCallInstruction(tools, toolChoiceStr) != null
    val promptWasTransformed = sentCompaction.compacted || req.response_format != null || hasForcedCall
    // Always emit usage chunk when the user has enabled the Metrics setting so clients
    // like Open WebUI / llama.cpp that never set stream_options.include_usage still see
    // tokens/sec stats.
    val includeUsage = req.stream_options?.include_usage == true ||
      ServerPrefs.isForceStreamUsage(context)
    val requestedMaxTokens = req.max_completion_tokens ?: req.max_tokens
    val maxOutputTokens = resolveMaxOutputTokens(prefs, requestedMaxTokens)

    val sampler = resolveSamplerOverrides(
      model = model,
      prefs = prefs,
      temperature = req.temperature,
      topP = req.top_p,
      topK = req.top_k,
      maxTokens = requestedMaxTokens,
      seed = req.seed?.toSamplerSeed(),
      logId = logId,
      frequencyPenalty = req.frequency_penalty,
      presencePenalty = req.presence_penalty,
    )

    val stopSeqs = req.stop.ifEmpty { null }
    // Stage the user turns now, but publish them only after inference and response
    // processing succeed. Errors, cancellation, and stop-sequence truncation invalidate
    // the cache because native Conversation state is no longer safe to extend.
    val sentTurns = conversationTurns(messages.filter { it.role != "system" })
    val stagedCacheEntry = ServerLlmModelHelper.ConversationCacheEntry(
      turns = sentTurns,
      tools = nativeTools,
    )
    val cachePublication = ConversationCachePublication(
      modelName = model.name,
      entry = stagedCacheEntry,
      isIncrementalReuseEligible = (!hasTools || useSchemaInjection) && images.isEmpty() &&
        audioClips.isEmpty() && !promptWasTransformed,
    )
    // Claim reusable state inside the serialized native preparation step. This keeps
    // cache-claim order identical to inference order even when concurrent Ktor requests
    // begin writing their response bodies in a different order.
    val prepareConversation = {
      val perModelSystemPrompt = if (
        !suppressPerModelSystem && ServerPrefs.isCustomPromptsEnabled(context)
      ) {
        ServerPrefs.getSystemPrompt(context, model.prefsKey)
      } else {
        ""
      }
      val systemPrompts = listOf(perModelSystemPrompt, requestSystemPrompt)
      // Thinking also changes the start of the conversation, which the runtime has already read.
      val samplerConfig = (sampler ?: model.configValues) + ("enable_thinking" to effectiveThinkingEnabled)
      val decision = decideIncrementalReuse(
        modelName = model.name,
        messages = messages,
        systemPrompts = systemPrompts,
        tools = nativeTools,
        samplerConfig = samplerConfig,
        hasToolsInPrompt = hasTools && !useSchemaInjection,
        hasImages = images.isNotEmpty(),
        hasAudio = audioClips.isNotEmpty(),
        promptWasTransformed = promptWasTransformed,
        nativeInput = prompt.takeIf { sendsHistoryAsMessages },
        templateValues = templateValues.values,
      )
      cachePublication.attachGeneration(
        decision.cacheGeneration,
        stagedCacheEntry.copy(
          systemPrompts = systemPrompts,
          samplerConfig = samplerConfig,
          templateValues = templateValues.values,
        ),
      )
      logEvent("request_incremental id=$requestId endpoint=$endpoint decision=${decision.kind} reason=${decision.reason}")
      ConversationPreparation(
        incrementalUserText = decision.newUserText.takeIf { decision.kind == IncrementalDecision.Kind.EXTEND },
        cacheGeneration = decision.cacheGeneration,
        systemInstruction = (if (sendsHistoryAsMessages) {
          SchemaInjectionBridge.systemInstructionText(perModelSystemPrompt, messages)
        } else {
          perModelSystemPrompt.takeIf { it.isNotBlank() }
        })?.let { Contents.of(listOf(Content.Text(it))) },
        samplerConfig = samplerConfig,
        templateValues = templateValues.values,
      )
    }
    return if (req.stream == true) {
      if (useAnthropicStream) {
        ChatCompletionExecution(
          response = inferenceRunner.streamMessagesLlm(
            model = model,
            prompt = prompt,
            countedPrompt = countedPrompt,
            requestId = requestId,
            endpoint = endpoint,
            timeoutSeconds = ServerPrefs.getTimeoutChatCompletions(context),
            images = images,
            audioClips = audioClips,
            logId = logId,
            stopSequences = stopSeqs,
            tools = if (hasTools) tools else null,
            configSnapshot = sampler,
            prefs = prefs,
            schemaInjectionProviders = schemaInjectionProviders,
            schemaInjectionMessages = schemaInjectionMessages,
            suppressPerModelSystem = suppressPerModelSystem,
            enableThinkingOverride = effectiveThinkingEnabled,
            thinkingBudgetTokens = thinkingBudgetTokens,
            frequencyPenalty = frequencyPenalty,
            presencePenalty = presencePenalty,
            maxOutputToken = maxOutputTokens,
            requestModelId = requestedId,
            prepareConversation = prepareConversation,
            onConversationFinished = cachePublication::finish,
          ),
          requestId = requestId,
        )
      } else {
        ChatCompletionExecution(
          response = inferenceRunner.streamChatLlm(
            model = model,
            prompt = prompt,
            countedPrompt = countedPrompt,
            requestId = requestId,
            endpoint = endpoint,
            timeoutSeconds = ServerPrefs.getTimeoutChatCompletions(context),
            images = images,
            audioClips = audioClips,
            logId = logId,
            includeUsage = includeUsage,
            stopSequences = stopSeqs,
            tools = if (hasTools) tools else null,
            configSnapshot = sampler,
            json = json,
            prefs = prefs,
            schemaInjectionProviders = schemaInjectionProviders,
            schemaInjectionMessages = schemaInjectionMessages,
            suppressPerModelSystem = suppressPerModelSystem,
            enableThinkingOverride = effectiveThinkingEnabled,
            thinkingBudgetTokens = thinkingBudgetTokens,
            frequencyPenalty = frequencyPenalty,
            presencePenalty = presencePenalty,
            maxOutputToken = maxOutputTokens,
            prepareConversation = prepareConversation,
            onConversationFinished = cachePublication::finish,
            responseFormatSchema = responseFormatSchema,
            suppressThinkingOutput = isJsonResponseFormat,
          ),
          requestId = requestId,
        )
      }
    } else {
      var schemaInjectionToolCalls: List<ToolCall> = emptyList()
      val result = inferenceRunner.runLlm(
        model = model,
        prompt = prompt,
        countedPrompt = countedPrompt,
        requestId = requestId,
        endpoint = endpoint,
        timeoutSeconds = ServerPrefs.getTimeoutChatCompletions(context),
        images = images,
        audioClips = audioClips,
        logId = logId,
        configSnapshot = sampler,
        prefs = prefs,
        schemaInjectionProviders = schemaInjectionProviders,
        schemaInjectionMessages = schemaInjectionMessages,
        onNativeToolCalls = if (useSchemaInjection) {
          { calls -> schemaInjectionToolCalls = calls }
        } else null,
        suppressPerModelSystem = suppressPerModelSystem,
        enableThinkingOverride = effectiveThinkingEnabled,
        thinkingBudgetTokens = thinkingBudgetTokens,
        frequencyPenalty = frequencyPenalty,
        presencePenalty = presencePenalty,
        maxOutputToken = maxOutputTokens,
        prepareConversation = prepareConversation,
        responseFormatSchema = responseFormatSchema,
      )
      if (result.text == null) {
        cachePublication.finish(isConversationReusable = false)
        return ChatCompletionExecution(handleBlockingInferenceError(result, logId, context), requestId = requestId)
      }
      val (answer, stopSequenceTriggered, matchedStopSequence) = InferenceRunner.applyStopSequences(result.text, stopSeqs)
      // Never prepend <think> tags into JSON-formatted responses; clients expect valid JSON in content.
      val text = if (isJsonResponseFormat) answer else result.withThinking(answer)
      // Anthropic clients do not send thinking back, also when the model wrote the tags into its answer.
      val reusableText = if (endpoint == "/v1/messages") AnthropicConverter.splitThinkingAndText(text).second else text
      val completionStopSequence = matchedStopSequence.takeIf { stopSequenceTriggered }

      val promptTokens = estimateTokens(countedPrompt)
      val answerFinishReason = result.finishReason(answer, maxOutputTokens, model)
      // The runtime then has no end of the answer, so the next message would continue it.
      val reachedLimit = answerFinishReason == FinishReason.LENGTH

      // Check if the model output contains tool call(s) — supports parallel calls
      if (hasTools) {
        val toolCalls = if (useSchemaInjection) {
          schemaInjectionToolCalls.ifEmpty { ToolCallParser.parseAll(answer, tools) }
        } else {
          ToolCallParser.parseAll(answer, tools)
        }
        if (toolCalls.isNotEmpty()) {
          if (logId != null) RequestLogStore.update(logId) { it.copy(hasToolCalls = true) }
          val isNativeCall = useSchemaInjection && schemaInjectionToolCalls.isNotEmpty()
          val source = if (isNativeCall) "schema_injection" else "text_parse"
          // Text before a native call is an answer. Text with a parsed call contains the call itself,
          // so drop the raw call text but keep any native thinking block so clients still receive it.
          val answerText = when {
            isNativeCall -> text
            !result.thinking.isNullOrEmpty() && !isJsonResponseFormat -> "<think>${result.thinking}</think>"
            else -> ""
          }
          logEvent("request_tool_calls id=$requestId endpoint=$endpoint tools=${toolCalls.joinToString(",") { BridgeUtils.safeClientLabel(it.function.name) }} count=${toolCalls.size} source=$source")
          val completionTokens = estimateTokens(answerText) + estimateTokens(toolCalls.joinToString("") { it.function.arguments })
          val timings = PayloadBuilders.buildTimingsFromValues(promptTokens, completionTokens, result.ttfbMs, result.totalMs)
          val responseJson = json.encodeToString(PayloadBuilders.chatResponseWithToolCalls(model.name, toolCalls, promptLen = countedPrompt.length, timings = timings, text = answerText))
          captureResponse(responseJson)
          cachePublication.finish(
            isConversationReusable = !stopSequenceTriggered && !reachedLimit &&
              isRecordedByRuntime(answer, toolCalls, schemaInjectionToolCalls),
            assistantText = reusableText,
            toolCalls = toolCalls,
          )
          return ChatCompletionExecution(httpOkJson(responseJson), completionStopSequence, requestId = requestId)
        }
      }

      val completionTokens = estimateTokens(text) +
        if (isJsonResponseFormat) estimateTokens(result.thinking.orEmpty()) else 0
      val finishReason =
        if (stopSequenceTriggered) FinishReason.STOP else answerFinishReason
      val timings = PayloadBuilders.buildTimingsFromValues(promptTokens, completionTokens, result.ttfbMs, result.totalMs)
      val responseJson = json.encodeToString(
        PayloadBuilders.chatResponseWithText(
          model.name,
          text,
          promptLen = countedPrompt.length,
          finishReason = finishReason,
          timings = timings,
          completionTokensOverride = completionTokens,
        )
      )
      captureResponse(responseJson)
      cachePublication.finish(
        isConversationReusable = !stopSequenceTriggered && !reachedLimit &&
          isRecordedByRuntime(answer, calls = emptyList(), nativeCalls = emptyList()),
        assistantText = reusableText,
      )
      ChatCompletionExecution(httpOkJson(responseJson), completionStopSequence, requestId = requestId)
    }
  }

  /** Empty response for /v1/chat/completions — returns SSE or JSON depending on stream flag. */
  private fun emptyChatResponse(modelId: String, stream: Boolean, logId: String?): HttpResponse {
    return if (stream) {
      val chatId = "chatcmpl-${java.util.UUID.randomUUID()}"
      val now = System.currentTimeMillis() / 1000
      val payload = ResponseRenderer.buildChatStreamFirstChunk(chatId, modelId, now) +
        ResponseRenderer.buildChatStreamFinalChunk(chatId, modelId, now) +
        ResponseRenderer.SSE_DONE
      HttpResponse.Sse { writer ->
        writer.emit(payload)
        writer.finish()
        if (logId != null) RequestLogStore.update(logId) { it.copy(isPending = false) }
      }
    } else {
      httpOkJson(json.encodeToString(PayloadBuilders.emptyChatResponse(modelId)))
    }
  }
}

