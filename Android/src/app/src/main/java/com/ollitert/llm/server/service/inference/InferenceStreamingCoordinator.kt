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

import com.ollitert.llm.server.service.http.httpThermalPause
import com.ollitert.llm.server.service.thermal.refusalMessage

import com.ollitert.llm.server.common.ServerMetrics
import android.content.Context
import android.os.SystemClock
import com.ollitert.llm.server.diagnostics.Log
import com.google.ai.edge.litertlm.Contents
import com.ollitert.llm.server.data.model.CancelSource
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.prefs.SSE_PING_INTERVAL_MS
import com.ollitert.llm.server.data.prefs.STREAM_OUTER_TIMEOUT_SAFETY_BUFFER_SECONDS
import com.ollitert.llm.server.data.prefs.STREAM_START_LIMIT_MS
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.model.llmSupportAudio
import com.ollitert.llm.server.data.model.llmSupportImage
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.service.formats.StreamingFormat
import com.ollitert.llm.server.service.http.HttpResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicReference
import com.ollitert.llm.server.data.prefs.isStreamLogsPreview
private const val TAG = "OlliteRT.InferenceStream"
private const val WATCHDOG_INTERVAL_MS = 1_000L
// Bounded buffer between native callback thread and SSE writer coroutine to prevent
// unbounded memory growth when a remote client stops draining the socket.
internal const val STREAM_EVENT_CHANNEL_CAPACITY = 4096
internal const val STREAM_OVERFLOW_ERROR =
  "The client read the answer too slowly, so the server stopped before the answer was complete. Send the request again."

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // onTimeout
internal class InferenceStreamingCoordinator(
  private val context: Context,
  private val executor: ExecutorService,
  private val inferenceLock: Any,
  private val logEvent: (String) -> Unit,
  private val emitDebugStackTrace: (Throwable, source: String, modelName: String?) -> Unit,
  private val buildSystemInstruction: (modelName: String) -> Contents?,
  private val runtimeHealth: InferenceRuntimeHealth,
  private val startLimitMs: Long = STREAM_START_LIMIT_MS,
) {

  fun streamInference(
    model: Model,
    prompt: String,
    // For token counts, when the runtime gets a part of the prompt separately.
    countedPrompt: String = prompt,
    requestId: String,
    endpoint: String,
    format: StreamingFormat,
    timeoutSeconds: Long,
    images: List<ByteArray>,
    audioClips: List<ByteArray>,
    logId: String?,
    configSnapshot: Map<String, Any>?,
    prefs: RequestPrefsSnapshot? = null,
    schemaInjectionProviders: List<com.google.ai.edge.litertlm.ToolProvider> = emptyList(),
    schemaInjectionMessages: List<com.google.ai.edge.litertlm.Message> = emptyList(),
    suppressPerModelSystem: Boolean = false,
    enableThinkingOverride: Boolean? = null,
    incrementalUserText: String? = null,
    conversationCacheGeneration: Long? = null,
    prepareConversation: (() -> ConversationPreparation)? = null,
    onConversationFinished: ConversationFinishedListener = { _, _, _ -> },
    // Non-null = natively constrain the response to this JSON schema (constrained decoding).
    // No defaults from here on: a caller that forgets a request limit must not compile.
    responseFormatSchema: String?,
    thinkingBudgetTokens: Int?,
    frequencyPenalty: Double?,
    presencePenalty: Double?,
    maxOutputToken: Int?,
  ): HttpResponse {
    val thermal = runtimeHealth.thermalGuard.state.value
    if (thermal?.pause != null) return httpThermalPause(thermal.refusalMessage())
    val streamStartMs = SystemClock.elapsedRealtime()
    ServerMetrics.addTokensIn(estimateTokensLong(countedPrompt))
    ServerMetrics.recordModality(hasImages = images.isNotEmpty(), hasAudio = audioClips.isNotEmpty())

    val eagerVision = prefs?.eagerVisionInit ?: ServerPrefs.isEagerVisionInit(context)
    val supportImage = model.llmSupportImage && (images.isNotEmpty() || eagerVision)
    val supportAudio = model.llmSupportAudio

    val cancellationBridge = RequestCancellationBridge()
    val cancelSource = AtomicReference<CancelSource?>(null)
    val channelRef = AtomicReference<Channel<StreamEvent>?>(null)
    val inferenceControl = AtomicReference<InferenceGateway.InferenceControl?>(null)
    if (logId != null) {
      RequestLogStore.registerCancellation(logId) { source ->
        cancelSource.compareAndSet(null, source)
        when (cancellationBridge.request()) {
          CancellationRequestStatus.PENDING,
          CancellationRequestStatus.ACCEPTED -> {
            channelRef.get()?.close()
            true
          }
          CancellationRequestStatus.REJECTED -> false
        }
      }
    }

    val session = ConversationDispatchSession(
      context = context,
      debugLogTag = TAG,
      incrementalReuseLabel = "INCREMENTAL_REUSE",
      model = model,
      requestId = requestId,
      images = images,
      audioClips = audioClips,
      supportImage = supportImage,
      supportAudio = supportAudio,
      enableThinkingOverride = enableThinkingOverride,
      suppressPerModelSystem = suppressPerModelSystem,
      buildSystemInstruction = buildSystemInstruction,
      configSnapshot = configSnapshot,
      incrementalUserText = incrementalUserText,
      conversationCacheGeneration = conversationCacheGeneration,
      prepareConversation = prepareConversation,
      schemaInjectionProviders = schemaInjectionProviders,
      schemaInjectionMessages = schemaInjectionMessages,
      reinitIfNeeded = {
        InferenceModelPreparer.reinitIfNeeded(
          context = context,
          model = model,
          supportImage = supportImage,
          supportAudio = supportAudio,
          buildSystemInstruction = buildSystemInstruction,
        )
      },
      logId = logId,
      responseFormatSchema = responseFormatSchema,
      thinkingBudgetTokens = thinkingBudgetTokens,
      frequencyPenalty = frequencyPenalty,
      presencePenalty = presencePenalty,
      maxOutputToken = maxOutputToken,
    )

    val streamPreview = prefs?.streamLogsPreview ?: ServerPrefs.isStreamLogsPreview(context)
    val keepPartial = prefs?.keepPartialResponse ?: ServerPrefs.isKeepPartialResponse(context)

    return HttpResponse.Sse { writer ->
      val channel = Channel<StreamEvent>(STREAM_EVENT_CHANNEL_CAPACITY)
      channelRef.set(channel)
      val state = StreamState(
        context,
        model,
        requestId,
        endpoint,
        logId,
        streamStartMs,
        keepPartial,
        inferenceControl,
        onConversationFinished,
        onLogEvent = { msg -> logEvent(msg) },
        enableThinking = session.enableThinking,
      )

      val capturedNativeToolCalls = session.capturedNativeToolCalls

      /** From here on, an error can only go into the stream. */
      suspend fun startResponse() {
        if (writer.isStarted) return
        writer.start()
        if (!format.emitsHeaderEarly || writer.isCancelled) return
        try {
          format.emitHeader(writer, format.estimateInputTokensInt(countedPrompt))
          state.headerWritten = true
        } catch (e: Exception) {
          Log.w(TAG, "Pre-emit header failed for $requestId", e)
        }
      }

      // The writer has its own job (see respondStream), so its helper
      // coroutines need an own scope that the finally below cancels.
      val helperScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
      try {
        if (format.emitsHeaderEarly) {
          helperScope.launch {
            while (isActive) {
              delay(SSE_PING_INTERVAL_MS)
              // Until the generation completes, not only until the first token. Clients
              // with an idle timeout need it, and Anthropic allows pings between events.
              if (writer.isCancelled || state.inferenceCompleted) break
              if (!state.headerWritten) continue
              try {
                format.emitPing(writer)
              } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
              } catch (e: Exception) {
                Log.w(TAG, "Heartbeat ping failed for $requestId", e)
                break
              }
            }
          }
        }

        // The last event when the buffer has no space for it. Without it, an answer that was cut
        // off ends like a complete one.
        val eventAfterBuffer = AtomicReference<StreamEvent?>(null)

        fun send(event: StreamEvent) {
          val sendResult = channel.trySend(event)
          if (!sendResult.isFailure || sendResult.isClosed) return
          Log.w(TAG, "Stream event buffer overflow for $requestId; ending stalled stream")
          val isLastEvent = event is StreamEvent.Error || (event is StreamEvent.Token && event.done)
          val last = if (isLastEvent) event else StreamEvent.Error(STREAM_OVERFLOW_ERROR, ErrorKind.UNKNOWN)
          eventAfterBuffer.compareAndSet(null, last)
          channel.close()
          inferenceControl.get()?.cancel(InferenceGateway.CancellationReason.CALLER)
        }

        fun sendError(event: StreamEvent.Error) {
          // A cancel closes the channel and has its own ending. Its error can arrive before the close.
          if (!cancellationBridge.cancellationWasAccepted()) send(event)
        }

        // The gateway limits the time of each generation, and a request can wait behind others
        // for longer than that. Only a runtime that hangs ends the stream from here.
        helperScope.launch {
          var quarantinedMs = 0L
          while (isActive && !state.inferenceCompleted) {
            delay(WATCHDOG_INTERVAL_MS)
            // A runtime that only ends slowly recovers, and the queue continues.
            quarantinedMs = if (runtimeHealth.isQuarantined()) quarantinedMs + WATCHDOG_INTERVAL_MS else 0L
            if (quarantinedMs <= STREAM_OUTER_TIMEOUT_SAFETY_BUFFER_SECONDS * 1000) continue
            sendError(StreamEvent.Error(INFERENCE_RUNTIME_QUARANTINED_ERROR))
            inferenceControl.get()?.cancel(InferenceGateway.CancellationReason.CALLER)
            break
          }
        }

        writer.onClientDisconnected {
          channel.close()
          inferenceControl.get()?.cancel(InferenceGateway.CancellationReason.CALLER)
        }

        InferenceGateway.executeStreaming(
          prompt = prompt,
          timeoutSeconds = timeoutSeconds,
          executor = executor,
          inferenceLock = inferenceLock,
          resetConversation = {
            session.resetConversation(cancellationBridge.cancellationWasAccepted()) {
              state.markStarted()
            }
          },
          runInference = session::runInference,
          cancelInference = { ServerLlmModelHelper.stopResponse(model) },
          recoverConversation = session::recoverConversation,
          onToken = { partial, done, thought -> send(StreamEvent.Token(partial, done, thought)) },
          onError = { sendError(StreamEvent.Error(it)) },
          onThermalPause = { sendError(StreamEvent.Error(it.refusalMessage(), ErrorKind.THERMAL)) },
          onInferenceFinished = {
            state.markMetricsCompleted()
          },
          onCaughtThrowable = { t -> emitDebugStackTrace(t, format.sourceTag, model.name) },
          onExecutionReady = { control ->
            inferenceControl.set(control)
            cancellationBridge.attach(control)
            if (cancellationBridge.cancellationWasAccepted()) channel.close()
            if (writer.isCancelled) {
              channel.close()
              control.cancel(InferenceGateway.CancellationReason.CALLER)
            }
          },
          runtimeHealth = runtimeHealth,
        )

        suspend fun handle(event: StreamEvent) {
          try {
            when (event) {
              is StreamEvent.Token -> {
                startResponse()
                state.handleToken(event, format, writer, countedPrompt, maxOutputToken, prefs, streamPreview, channel, capturedNativeToolCalls, session.answerEnd)
              }
              is StreamEvent.Error -> state.handleError(event.error, writer, channel, format, event.kind)
            }
          } catch (t: Throwable) {
            // Also an OutOfMemoryError, because the text of a long answer needs much memory.
            if (t is OutOfMemoryError) System.gc()
            // Nobody reads the rest of the answer, and the next request waits for the runtime.
            inferenceControl.get()?.cancel(InferenceGateway.CancellationReason.CALLER)
            state.handleError(if (t is OutOfMemoryError) "out of memory" else "stream_write_failed", writer, channel, format)
            emitDebugStackTrace(t, format.sourceTag, model.name)
          }
        }

        // Null at the end of the channel.
        suspend fun nextEvent(): StreamEvent? {
          if (!writer.isStarted) {
            // A timeout around a receive can lose an event, but a select cannot.
            val result = select<ChannelResult<StreamEvent>?> {
              channel.onReceiveCatching { it }
              onTimeout(startLimitMs) { null }
            }
            if (result != null) return result.getOrNull()
            startResponse()
          }
          return channel.receiveCatching().getOrNull()
        }

        while (true) {
          val event = nextEvent() ?: break
          // The channel still delivers what it had when it was closed.
          if (state.inferenceCompleted) continue
          if (writer.isCancelled) {
            val elapsedMs = state.elapsedMs()
            Log.i(TAG, "STREAM_DISCONNECT requestId=$requestId endpoint=$endpoint elapsedMs=$elapsedMs " +
              "firstTokenMs=${state.firstTokenMs} headerWritten=${state.headerWritten} " +
              "fullText.len=${state.fullText.length} fullThinking.len=${state.fullThinking.length}")
            state.markCompleted()
            state.logCancellation()
            format.emitCancellation(writer, state.headerWritten)
            channel.close()
            inferenceControl.get()?.cancel(InferenceGateway.CancellationReason.CALLER)
            break
          }

          handle(event)
        }
        val isEndedByOthers = writer.isCancelled || cancellationBridge.cancellationWasAccepted()
        if (!state.inferenceCompleted && !isEndedByOthers) eventAfterBuffer.get()?.let { handle(it) }
        if (!state.inferenceCompleted) {
          state.markCompleted()
          state.logCancellation()
          try {
            format.emitCutOff(writer, state.headerWritten, cancelSource.get())
          } catch (e: Exception) {
            Log.w(TAG, "The end of a cancelled stream was not sent", e)
          }
        }
      } finally {
        state.markCompleted()
        state.markMetricsCompleted()
        if (state.inferenceStarted) state.finishConversation(isReusable = false)
        helperScope.cancel()
      }
    }
  }
}
