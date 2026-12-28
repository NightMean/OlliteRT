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
import kotlinx.serialization.json.jsonArray

internal class CompletionsHandler(
  private val context: Context,
  private val json: Json,
  private val inferenceRunner: InferenceRunner,
  private val modelLifecycle: ModelLifecycle,
  private val logEvent: (String) -> Unit,
  private val nextRequestId: () -> String,
) {

  suspend fun handleCompletions(
    body: String,
    captureBody: (String) -> Unit = {},
    captureResponse: (String) -> Unit = {},
    logId: String? = null,
    prefs: RequestPrefsSnapshot = RequestPrefsSnapshot(),
  ): HttpResponse {
    val requestId = nextRequestId()
    captureBody(body)
    val req = try {
      json.decodeFromString<CompletionRequest>(body)
    } catch (e: IllegalArgumentException) {
      return httpBadRequest("Invalid JSON: ${e.message}", e)
    }
    validateNParam(req.n)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=/v1/completions param=$param value=${req.n}")
      return httpBadRequest(msg)
    }
    validateBestOfParam(req.best_of)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=/v1/completions param=$param value=${req.best_of}")
      return httpBadRequest(msg)
    }
    validateMaxTokensParam("max_tokens", req.max_tokens)?.let { (param, msg) ->
      logEvent("request_rejected id=$requestId endpoint=/v1/completions param=$param value=${req.max_tokens}")
      return httpBadRequest(msg)
    }
    val model = when (val sel = modelLifecycle.selectModel(req.model)) {
      is ModelLifecycle.ModelSelection.Ok -> sel.model
      is ModelLifecycle.ModelSelection.Error -> return sel.toHttpResponse()
    }
    // Raw prompts have no message structure, so history truncation and tool schema compaction
    // aren't possible — only hard string trimming can reduce the prompt size.
    val trimPromptsCompl = prefs.autoTrimPrompts
    val maxContextCompl = model.maxContextTokens
    val compactionResultCompl = PromptCompactor.compactRawPrompt(req.prompt, maxContextCompl, trimPromptsCompl, customSystemPromptChars(context, model))
    logCompactionResult(compactionResultCompl, requestId, "/v1/completions", logId, maxContextCompl, logEvent, compactionLogUpdater(logId))
    val prompt = compactionResultCompl.prompt
    // Store context utilization data in the log entry for per-request display
    val countedPrompt = promptToCount(context, model, prompt)
    recordContextUtilization(logId, countedPrompt, maxContextCompl)
    val requestedIdCompl = BridgeUtils.resolveRequestedModelId(req.model)
    logEvent("request_start id=$requestId logId=$logId endpoint=/v1/completions bodyLength=${body.length} promptChars=${prompt.length} model=${BridgeUtils.safeClientLabel(requestedIdCompl)} resolved=${model.name}")

    if (prompt.isBlank()) {
      logEvent("request_empty id=$requestId endpoint=/v1/completions")
      return emptyCompletionResponse(model.name, stream = req.stream == true, logId = logId)
    }

    val sampler = resolveSamplerOverrides(
      model = model,
      prefs = prefs,
      temperature = req.temperature,
      topP = req.top_p,
      topK = null,
      maxTokens = req.max_tokens,
      seed = req.seed?.toSamplerSeed(),
      logId = logId,
      frequencyPenalty = req.frequency_penalty,
      presencePenalty = req.presence_penalty,
    )
    val maxOutputTokens = resolveMaxOutputTokens(prefs, req.max_tokens)
    val frequencyPenalty = resolvePenalty(prefs, req.frequency_penalty)
    val presencePenalty = resolvePenalty(prefs, req.presence_penalty)
    val includeUsage = req.stream_options?.include_usage == true ||
      ServerPrefs.isForceStreamUsage(context)
    val stopSeqs = req.stop.ifEmpty { null }

    return if (req.stream == true) {
      inferenceRunner.streamCompletions(
        model = model,
        prompt = prompt,
        countedPrompt = countedPrompt,
        requestId = requestId,
        endpoint = "/v1/completions",
        timeoutSeconds = ServerPrefs.getTimeoutChatCompletions(context),
        logId = logId,
        includeUsage = includeUsage,
        stopSequences = stopSeqs,
        configSnapshot = sampler,
        json = json,
        prefs = prefs,
        frequencyPenalty = frequencyPenalty,
        presencePenalty = presencePenalty,
        maxOutputToken = maxOutputTokens,
      )
    } else {
      val result = inferenceRunner.runLlm(
        model = model,
        prompt = prompt,
        countedPrompt = countedPrompt,
        requestId = requestId,
        endpoint = "/v1/completions",
        timeoutSeconds = ServerPrefs.getTimeoutChatCompletions(context),
        logId = logId,
        configSnapshot = sampler,
        prefs = prefs,
        frequencyPenalty = frequencyPenalty,
        presencePenalty = presencePenalty,
        maxOutputToken = maxOutputTokens,
      )
      if (result.text == null) return handleBlockingInferenceError(result.error, logId, context)

      val (answer, stopSequenceTriggered) = InferenceRunner.applyStopSequences(result.text, stopSeqs)
      val text = result.withThinking(answer)
      val promptTokens = estimateTokens(countedPrompt)
      val completionTokens = estimateTokens(text)
      val finishReasonCompl =
        if (stopSequenceTriggered) FinishReason.STOP else result.finishReason(answer, maxOutputTokens, model, promptTokens)
      val timings = PayloadBuilders.buildTimingsFromValues(promptTokens, completionTokens, result.ttfbMs, result.totalMs)
      val responseJson = json.encodeToString(
        CompletionResponse(
          id = BridgeUtils.generateCompletionId(),
          created = BridgeUtils.epochSeconds(),
          model = model.name,
          choices = listOf(CompletionChoice(text = text, index = 0, finish_reason = finishReasonCompl)),
          usage = Usage(promptTokens, completionTokens),
          timings = timings,
        )
      )
      captureResponse(responseJson)
      httpOkJson(responseJson)
    }
  }

  /** Empty response for /v1/completions — returns SSE or JSON depending on stream flag. */
  private fun emptyCompletionResponse(modelId: String, stream: Boolean, logId: String?): HttpResponse {
    return if (stream) {
      val cmplId = BridgeUtils.generateCompletionId()
      val now = System.currentTimeMillis() / 1000
      val payload = ResponseRenderer.buildCompletionStreamFinalChunk(cmplId, modelId, now) +
        ResponseRenderer.SSE_DONE
      HttpResponse.Sse { writer ->
        writer.emit(payload)
        writer.finish()
        if (logId != null) RequestLogStore.update(logId) { it.copy(isPending = false) }
      }
    } else {
      httpOkJson(
        json.encodeToString(
          CompletionResponse(
            id = BridgeUtils.generateCompletionId(),
            created = BridgeUtils.epochSeconds(),
            model = modelId,
            choices = listOf(CompletionChoice(text = "", index = 0, finish_reason = FinishReason.STOP)),
            usage = Usage(0, 0),
          )
        )
      )
    }
  }
}
