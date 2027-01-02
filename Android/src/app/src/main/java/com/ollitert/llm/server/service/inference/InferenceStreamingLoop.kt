/*
 * Copyright 2025 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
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

import com.ollitert.llm.server.common.ServerMetrics
import android.content.Context
import android.os.SystemClock
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.prefs.LOG_STREAMING_PREVIEW_DEBOUNCE_MS
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.model.maxContextTokens
import com.ollitert.llm.server.common.ErrorSuggestions
import com.ollitert.llm.server.runtime.AnswerEnd
import com.ollitert.llm.server.service.formats.StreamingFormat
import com.ollitert.llm.server.service.http.FinishReason
import com.ollitert.llm.server.service.http.ResponseRenderer
import com.ollitert.llm.server.service.http.SseWriter
import com.ollitert.llm.server.service.http.ToolCall
import com.ollitert.llm.server.service.http.estimateGeneratedTokens
import com.ollitert.llm.server.service.http.inferenceErrorResponse
import com.ollitert.llm.server.service.http.isRecordedByRuntime
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "OlliteRT.StreamLoop"

/**
 * Channel events bridging the executor thread (producer) to the Ktor coroutine (consumer).
 * The executor's onToken/onError callbacks send events via trySend(); the Ktor coroutine
 * consumes them and calls the appropriate SseWriter/format methods.
 */
internal sealed interface StreamEvent {
  data class Token(val partial: String, val done: Boolean, val thought: String?) : StreamEvent
  data class Error(val error: String, val kind: ErrorKind? = null) : StreamEvent
}

/**
 * State coordinator for an active SSE streaming inference session.
 */
internal class StreamState(
  val context: Context,
  val model: Model,
  val requestId: String,
  val endpoint: String,
  val logId: String?,
  val streamStartMs: Long,
  val keepPartial: Boolean,
  val inferenceControl: AtomicReference<InferenceGateway.InferenceControl?>,
  val onConversationFinished: ConversationFinishedListener,
  val onLogEvent: (String) -> Unit = {},
  val enableThinking: Boolean = ServerMetrics.thinkingEnabled.value,
) {
  val fullText = StringBuilder()
  val fullThinking = StringBuilder()
  // @Volatile: written by the consumer coroutine (markCompleted) and read from the
  // heartbeat coroutine's polling loop, which lives on a different dispatcher.
  @Volatile var headerWritten = false
  var thinkingTagOpened = false
  var lastLogUpdateMs = 0L
  var firstTokenMs = 0L
  private var generatedChunks = 0
  private val inferenceStartedFlag = AtomicBoolean(false)
  val inferenceStarted: Boolean get() = inferenceStartedFlag.get()

  // @Volatile: written by the consumer coroutine and polled by the heartbeat
  // coroutine to stop sending pings. Visibility only — worst case without it is
  // one extra ping after completion.
  @Volatile var inferenceCompleted = false

  // True once ServerMetrics.onInferenceCompleted has been called for this request.
  // Tracked separately from inferenceCompleted because the metric decrement and the
  // local "we are done emitting" flag have different lifetimes — the metric pairs
  // with onInferenceStarted and must fire at most once even if both the gateway
  // callback and the safety-net finally try to clear it.
  private val metricsCompleted = AtomicBoolean(false)
  private var conversationFinished = false
  private var isAnswerSent = false
  var stopSequenceTriggered = false

  // The actual stop string that matched, set in lock-step with stopSequenceTriggered.
  // Anthropic /v1/messages echoes this back in the response `stop_sequence` field;
  // OAI-shape formats ignore it.
  var matchedStopSequence: String? = null

  /** Only the inference thread calls this. */
  fun markStarted() {
    if (inferenceStarted) return
    // Count first: a client can disconnect at any time, and the end of the stream removes
    // the count only when the flag is set.
    ServerMetrics.onInferenceStarted()
    inferenceStartedFlag.set(true)
  }

  fun markCompleted() {
    inferenceCompleted = true
  }

  /**
   * Idempotently decrement the inferring counter. Called from the gateway's
   * onInferenceFinished callback in the normal path, and from the streamInference
   * finally block as a safety net. Without the idempotent guard, an exception
   * that bypasses onInferenceFinished would leak the counter and pin the
   * "processing" pill on indefinitely.
   */
  fun markMetricsCompleted() {
    if (inferenceStarted && metricsCompleted.compareAndSet(false, true)) {
      ServerMetrics.onInferenceCompleted()
    }
  }

  fun finishConversation(
    isReusable: Boolean,
    assistantText: String? = null,
    toolCalls: List<ToolCall> = emptyList(),
  ) {
    if (conversationFinished) return
    conversationFinished = true
    onConversationFinished(isReusable, assistantText, toolCalls)
  }

  fun buildCancelledPartial(): String? {
    if (!keepPartial || (fullText.isEmpty() && fullThinking.isEmpty())) return null
    return buildString {
      if (fullThinking.isNotEmpty()) {
        append("<think>"); append(fullThinking); append("</think>")
      }
      append(fullText)
    }
  }

  fun logCancellation() {
    if (logId != null) {
      RequestLogStore.unregisterCancellation(logId)
      RequestLogStore.update(logId) {
        it.copy(
          partialText = buildCancelledPartial(),
          isPending = false,
          isCancelled = true,
          statusCode = 499,
          latencyMs = SystemClock.elapsedRealtime() - streamStartMs,
        )
      }
    }
    onLogEvent("request_cancelled id=$requestId endpoint=$endpoint streaming=true outputChars=${fullText.length}")
  }

  fun elapsedMs(): Long = SystemClock.elapsedRealtime() - streamStartMs

  // Incremental stop-sequence scanner state — see [InferenceStopCondition.IncrementalStopMatcher].
  // Re-scanning (and copying) the full generated text on every token is O(n²)
  // cumulative; this keeps per-token work proportional to the new characters only.
  private var stopMatcher: InferenceStopCondition.IncrementalStopMatcher? = null

  private fun checkStopSequence(stopSequences: List<String>?) {
    if (stopSequences.isNullOrEmpty() || stopSequenceTriggered) return
    val matcher =
      stopMatcher ?: InferenceStopCondition.IncrementalStopMatcher(stopSequences).also { stopMatcher = it }
    val match = matcher.findNewMatch(fullText) ?: return
    fullText.setLength(match.index)
    stopSequenceTriggered = true
    matchedStopSequence = match.sequence
    // The protocol response is successful, but native generation and its partial
    // Conversation must settle before another request can use the model.
    inferenceControl.get()?.stopSuccessfully()
  }

  // Length of the start of fullText that the client already has.
  private var emittedLength = 0

  /**
   * Sends the text that the client does not have yet. Until [isFinal], text that can be
   * the start of a stop sequence stays back, because a stop sequence can span tokens.
   */
  private suspend fun emitPendingText(format: StreamingFormat, writer: SseWriter, isFinal: Boolean) {
    val heldBack = if (isFinal) 0 else stopMatcher?.possibleMatchLength(fullText) ?: 0
    val end = fullText.length - heldBack
    if (end <= emittedLength) return
    val pending = fullText.substring(emittedLength, end)
    emittedLength = end
    val text = if (thinkingTagOpened) {
      thinkingTagOpened = false
      "</think>$pending"
    } else {
      pending
    }
    format.emitContentDelta(writer, text)
  }

  private suspend fun emitThinkingContent(
    thought: String?,
    format: StreamingFormat,
    writer: SseWriter,
  ) {
    if (thought.isNullOrEmpty()) return
    fullThinking.append(thought)
    if (!format.bufferAllTokens && !format.suppressThinkingOutput) {
      val thinkText = if (!thinkingTagOpened) {
        thinkingTagOpened = true
        "<think>$thought"
      } else {
        thought
      }
      format.emitThinkingDelta(writer, thinkText)
    }
  }

  private suspend fun emitContentToken(
    partial: String,
    format: StreamingFormat,
    writer: SseWriter,
  ) {
    if (partial.isEmpty() || stopSequenceTriggered) return
    fullText.append(partial)
    checkStopSequence(format.stopSequences)
    if (!format.bufferAllTokens) emitPendingText(format, writer, isFinal = stopSequenceTriggered)
  }

  private fun updateStreamPreview(streamPreview: Boolean) {
    if (!streamPreview || logId == null) return
    val nowMs = SystemClock.elapsedRealtime()
    if (nowMs - lastLogUpdateMs < LOG_STREAMING_PREVIEW_DEBOUNCE_MS) return
    lastLogUpdateMs = nowMs
    val previewText = try {
      buildString {
        if (fullThinking.isNotEmpty()) {
          append("<think>")
          append(fullThinking)
          if (!thinkingTagOpened) append("</think>")
        }
        append(fullText)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Error building thinking preview", e)
      fullText.toString()
    }
    RequestLogStore.updatePartialText(logId, previewText)
  }

  suspend fun handleToken(
    event: StreamEvent.Token,
    format: StreamingFormat,
    writer: SseWriter,
    prompt: String,
    maxOutputToken: Int?,
    prefs: RequestPrefsSnapshot?,
    streamPreview: Boolean,
    channel: Channel<StreamEvent>,
    capturedNativeToolCalls: AtomicReference<List<com.google.ai.edge.litertlm.ToolCall>?>,
    answerEnd: AtomicReference<AnswerEnd?>,
  ) {
    // After a stop sequence, tokens that were already queued still arrive here.
    if (inferenceCompleted) return
    if (event.partial.isNotEmpty() || !event.thought.isNullOrEmpty()) {
      generatedChunks++
      if (firstTokenMs == 0L) firstTokenMs = SystemClock.elapsedRealtime()
    }
    if (!format.bufferAllTokens && !headerWritten) {
      headerWritten = true
      format.emitHeader(writer, format.estimateInputTokensInt(prompt))
    }
    emitThinkingContent(event.thought, format, writer)
    emitContentToken(event.partial, format, writer)

    if (!event.done && !stopSequenceTriggered) {
      updateStreamPreview(streamPreview)
      return
    }

    // ── Completion path ──
    if (!format.bufferAllTokens) emitPendingText(format, writer, isFinal = true)
    if (logId != null) RequestLogStore.unregisterCancellation(logId)
    val outputLen = fullText.length
    val inputTokens = format.estimateInputTokens(prompt)
    val nativeCalls = capturedNativeToolCalls.get()
    val convertedNativeCalls = if (nativeCalls != null && nativeCalls.isNotEmpty()) {
      SchemaInjectionBridge.convertNativeToolCalls(nativeCalls)
    } else emptyList()
    val textTokens = estimateTokensByLength(outputLen)
    val thinkingTokens = estimateTokensByLength(fullThinking.length)
    // Include thinking tokens and native tool-call arguments (which the runtime removes from text).
    val completionTokens = textTokens + thinkingTokens +
      estimateTokens(convertedNativeCalls.joinToString("") { it.function.arguments })
    val outputTokens = completionTokens.toLong()
    val totalLatencyMs = elapsedMs()
    val ttfbMs = if (firstTokenMs > 0) firstTokenMs - streamStartMs else 0L
    val maxCtx = model.maxContextTokens?.toLong() ?: 0L
    ServerMetrics.addTokens(outputTokens)
    ServerMetrics.recordLatency(totalLatencyMs)
    ServerMetrics.recordTtfb(ttfbMs)
    if (firstTokenMs > 0) {
      ServerMetrics.recordInferenceMetrics(inputTokens, outputTokens, ttfbMs, totalLatencyMs - ttfbMs, maxCtx)
    }
    InferenceMetricsCollector.logVerboseInferenceDetails(
      context = context,
      prefs = prefs,
      modelName = model.name,
      inputTokens = inputTokens.toInt(),
      outputTokens = outputTokens.toInt(),
      ttfbMs = ttfbMs,
      generationMs = totalLatencyMs - ttfbMs,
      totalMs = totalLatencyMs,
    )
    markCompleted()
    val promptTokens = format.estimateInputTokensInt(prompt)

    if (!format.bufferAllTokens && thinkingTagOpened) {
      thinkingTagOpened = false
      format.emitThinkingClose(writer)
    }

    val reachedMaxTokens = !stopSequenceTriggered && FinishReason.isCutOff(
      answerEnd.get(),
      text = "$fullThinking$fullText",
      pieces = generatedChunks,
      estimatedTokens = estimateGeneratedTokens(model, textTokens + thinkingTokens, generatedChunks),
      maxTokens = maxOutputToken,
    )
    val parsedToolCalls = format.emitCompletion(
      writer,
      fullText.toString(),
      fullThinking.toString(),
      promptTokens,
      completionTokens,
      ttfbMs,
      totalLatencyMs,
      reachedMaxTokens,
      convertedNativeCalls,
      stopSequenceTriggered,
      matchedStopSequence,
    )
    isAnswerSent = true

    if (logId != null) {
      val combinedText = StreamingFormat.buildCombinedText(fullText, fullThinking)
      val responseJson = format.buildLogResponseJson(combinedText, prompt.length, promptTokens, completionTokens, ttfbMs, totalLatencyMs, parsedToolCalls, reachedMaxTokens)
      val generationMs = totalLatencyMs - ttfbMs
      // Without a first token there is no start time for the generation, as for an answer with only tool calls.
      val reqDecodeSpeed = if (ttfbMs > 0 && outputTokens > 0 && generationMs > 0) outputTokens.toDouble() / (generationMs / 1000.0) else 0.0
      val reqPrefillSpeed = if (inputTokens > 0 && ttfbMs > 0) inputTokens.toDouble() / (ttfbMs / 1000.0) else 0.0
      val reqItlMs = if (ttfbMs > 0 && outputTokens > 1 && generationMs > 0) generationMs.toDouble() / (outputTokens - 1) else 0.0
      RequestLogStore.update(logId) {
        it.copy(
          responseBody = responseJson,
          partialText = null,
          isPending = false,
          latencyMs = totalLatencyMs,
          isThinking = enableThinking,
          hasToolCalls = parsedToolCalls.isNotEmpty(),
          ttfbMs = ttfbMs,
          decodeSpeed = reqDecodeSpeed,
          prefillSpeed = reqPrefillSpeed,
          itlMs = reqItlMs,
        )
      }
    }
    onLogEvent("request_done id=$requestId endpoint=$endpoint streaming=true totalMs=$totalLatencyMs ttfbMs=$ttfbMs outputChars=$outputLen${format.buildLogEventSuffix(parsedToolCalls)}")
    finishConversation(
      // An answer that was cut at the limit has no end in the runtime, so the next message would continue it.
      isReusable = !stopSequenceTriggered && !reachedMaxTokens &&
        isRecordedByRuntime(fullText.toString(), parsedToolCalls, convertedNativeCalls),
      assistantText = format.buildAssistantText(fullText, fullThinking),
      toolCalls = parsedToolCalls,
    )
    channel.close()
  }

  suspend fun handleError(
    error: String,
    writer: SseWriter,
    channel: Channel<StreamEvent>,
    format: StreamingFormat,
    knownKind: ErrorKind? = null,
  ) {
    if (logId != null) RequestLogStore.unregisterCancellation(logId)
    markCompleted()
    val (enrichedError, kind) = InferenceMetricsCollector.enrichLlmError(error, context, knownKind)
    ServerMetrics.incrementErrorCount(kind.category)
    val loggableError = InferenceMetricsCollector.loggableError(error, knownKind)
    onLogEvent("request_error id=$requestId endpoint=$endpoint error=$loggableError streaming=true")
    val suggestion = ErrorSuggestions.suggest(kind, context)
    val oaiErrorJson = ResponseRenderer.renderJsonError(enrichedError, suggestion, kind)
    val errorResponse = if (writer.isStarted) null else {
      format.errorResponse(inferenceErrorResponse(error, enrichedError, suggestion, kind))
    }
    val logErrorJson = errorResponse?.body ?: format.buildLogErrorJson(enrichedError, suggestion, kind, oaiErrorJson)
    if (logId != null) {
      val actualTokens = InferenceMetricsCollector.extractActualTokenCounts(error)
      RequestLogStore.update(logId) {
        if (!it.isPending) it else it.copy(
          partialText = null,
          responseBody = logErrorJson,
          statusCode = errorResponse?.statusCode ?: it.statusCode,
          loggableError = loggableError,
          isPending = false,
          latencyMs = elapsedMs(),
          level = LogLevel.ERROR,
          errorKind = kind,
          inputTokenEstimate = actualTokens?.first ?: it.inputTokenEstimate,
          maxContextTokens = actualTokens?.second ?: it.maxContextTokens,
          isExactTokenCount = actualTokens != null || it.isExactTokenCount,
        )
      }
    }
    try {
      // After its end, a client can take an error as the failure of a complete answer.
      if (errorResponse != null) writer.respondInstead(errorResponse)
      else if (!isAnswerSent) format.emitError(writer, enrichedError, suggestion, kind, oaiErrorJson, headerWritten)
      writer.finish()
    } catch (e: Throwable) { Log.w(TAG, "writer.finish() failed during cleanup", e) }
    channel.close()
  }
}

/**
 * Encapsulates streaming text accumulation and thinking block formatting.
 */
object InferenceStreamingLoop {

}
