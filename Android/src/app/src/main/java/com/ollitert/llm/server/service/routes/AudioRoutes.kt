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

package com.ollitert.llm.server.service.routes

import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ErrorCategory
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.llmSupportAudio
import com.ollitert.llm.server.data.model.TRANSCRIPTIONS_PATH
import com.ollitert.llm.server.data.model.isChat
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import android.os.SystemClock
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.ServerPrefs
import io.ktor.http.HttpHeaders
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.routing.Routing
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException

internal fun Route.installAudioBodyLimit(maxBytes: Long = MAX_FILE_SIZE_BYTES) {
  install(RequestBodyLimit) { bodyLimit { maxBytes } }
}

/**
 * Audio transcription route definitions (/v1/audio/transcriptions).
 */
internal fun Routing.audioRoutes(server: KtorServer) {
  with(server) {
    route(TRANSCRIPTIONS_PATH) {
      post {
        if (!requireInferenceRequest(call, json = false) || refuseIfPaused(call)) return@post
        val main = modelLifecycle.currentModel
        val secondary = ServerMetrics.secondaryModels.value[ModelType.SPEECH_TO_TEXT]
        val useSpeechModel = useSpeechToTextModel(main, secondary)
        val bodyAdmission = (if (useSpeechModel) admitNonChatRequest(ModelType.SPEECH_TO_TEXT) else requestBodyAdmission.tryAcquire()) ?: run {
          withGetLogging(call) { httpServiceUnavailable("Too many in-flight requests. Retry later.") }
          return@post
        }
        try {
          val prefs = ServerPrefs.captureRequestSnapshot(serviceContext)
          val startMs = SystemClock.elapsedRealtime()
          val logId = nextLogId()
          RequestLogStore.add(
            RequestLogEntry(
              id = logId,
              method = "POST",
              path = TRANSCRIPTIONS_PATH,
              clientIp = call.clientIp(prefs.resolveClientHostnames),
              isPending = true,
            ),
          )
          call.logReceived(logId)

          fun cancelPendingAudioLog() {
            RequestLogStore.unregisterCancellation(logId)
            RequestLogStore.update(logId) {
              if (it.isPending) {
                it.copy(
                  isPending = false,
                  isCancelled = true,
                  statusCode = 499,
                  latencyMs = SystemClock.elapsedRealtime() - startMs,
                )
              } else {
                it
              }
            }
          }

          val headerValidation = validateRequestBodyHeaders(
            contentLengthHeaders = call.request.headers.getAll(HttpHeaders.ContentLength) ?: emptyList(),
            transferEncodingHeaders = call.request.headers.getAll(HttpHeaders.TransferEncoding) ?: emptyList(),
            allowTransferEncoding = true,
          )
          val contentLengthHeader = when (headerValidation) {
            is RequestBodyHeaderValidation.Valid -> headerValidation.contentLength
            is RequestBodyHeaderValidation.Invalid -> {
              val response = if (headerValidation.statusCode == 413) {
                httpPayloadTooLarge(headerValidation.message)
              } else {
                httpJsonError(headerValidation.statusCode, headerValidation.message)
              }
              finalizeLogEntry(logId, startMs, response, headerValidation.logSnapshot, response.body)
              call.response.headers.append("x-request-id", logId)
              call.respondHttpResponse(response)
              return@post
            }
          }

          val upload = try {
            val received = withTimeoutOrNull(REQUEST_BODY_READ_TIMEOUT_MS) { readAudioMultipart(call) }
            if (received == null) {
              val response = httpJsonError(408, "Request body took too long to receive")
              finalizeLogEntry(logId, startMs, response, "[Multipart body read timed out]", response.body)
              call.response.headers.append("x-request-id", logId)
              call.respondHttpResponse(response)
              return@post
            }
            received
          } catch (e: PayloadTooLargeException) {
            val response = httpPayloadTooLarge("Multipart request too large. Maximum: ${MAX_FILE_SIZE_BYTES / 1_000_000}MB.")
            finalizeLogEntry(logId, startMs, response, "[multipart audio — rejected: too large]", response.body)
            call.response.headers.append("x-request-id", logId)
            call.respondHttpResponse(response)
            return@post
          } catch (e: AudioMultipartLimitException) {
            Log.w("OlliteRT.Server", "Audio multipart request exceeded a limit", e)
            val response = httpPayloadTooLarge("Multipart request exceeds a size or part limit, or has multiple files.")
            finalizeLogEntry(logId, startMs, response, "[multipart audio — rejected: too large]", response.body)
            call.response.headers.append("x-request-id", logId)
            call.respondHttpResponse(response)
            return@post
          } catch (e: CancellationException) {
            cancelPendingAudioLog()
            throw e
          } catch (e: OutOfMemoryError) {
            System.gc()
            Log.e("OlliteRT.Server", "Audio multipart read ran out of memory", e)
            if (!useSpeechModel) unloadChatModelAfterOutOfMemory(main)
            ServerMetrics.incrementErrorCount(ErrorCategory.NETWORK)
            val response = httpInternalError("out_of_memory", "Try a shorter audio file or a smaller model")
            finalizeLogEntry(logId, startMs, response, "[multipart audio — out of memory]", response.body)
            call.response.headers.append("x-request-id", logId)
            call.respondHttpResponse(response)
            return@post
          } catch (e: Exception) {
            Log.w("OlliteRT.Server", "Failed to read audio multipart request", e)
            val response = httpBadRequest("Invalid or interrupted multipart audio request")
            finalizeLogEntry(logId, startMs, response, "[multipart audio — invalid]", response.body)
            call.response.headers.append("x-request-id", logId)
            call.respondHttpResponse(response)
            return@post
          }

          val actualSize = upload.fileBytes?.size?.toLong() ?: contentLengthHeader ?: 0L

          var requestSnapshot = "[multipart audio $actualSize bytes]"
          val captureBody = { text: String -> requestSnapshot = text }
          try {
            val current = modelLifecycle.currentModel
            val currentSecondary = ServerMetrics.secondaryModels.value[ModelType.SPEECH_TO_TEXT]
            val response = try {
              when {
                !canStillTranscribe(useSpeechModel, main, secondary, current, currentSecondary) ->
                  httpServiceUnavailable("The transcription model is not ready or has changed. Retry shortly.")
                useSpeechModel -> speechToTextHandler.handle(upload.fileBytes, upload.fields, captureBody, logId)
                else -> transcribeWithChatModel(upload, actualSize, captureBody, logId, prefs)
              }
            } catch (e: CancellationException) {
              throw e
            } catch (e: OutOfMemoryError) {
              Log.e("OlliteRT.Server", "Audio transcription ran out of memory", e)
              if (!useSpeechModel) unloadChatModelAfterOutOfMemory(current)
              ServerMetrics.incrementErrorCount(ErrorCategory.INFERENCE)
              httpInternalError("out_of_memory", "Try a shorter audio file or a smaller model")
            } catch (e: Exception) {
              Log.e("OlliteRT.Server", "Audio transcription failed", e)
              ServerMetrics.incrementErrorCount(ErrorCategory.SYSTEM)
              httpInternalError("Audio transcription failed")
            }
            finalizeLogEntry(logId, startMs, response, requestSnapshot, response.bodyText)
            call.response.headers.append("x-request-id", logId)
            call.respondHttpResponse(response)
          } catch (e: CancellationException) {
            cancelPendingAudioLog()
            throw e
          } finally {
            RequestLogStore.unregisterCancellation(logId)
          }
        } finally {
          bodyAdmission.close()
        }
      }
    }
  }
}

/** An audio chat model can transcribe while a failed secondary model waits for its next retry. */
internal fun useSpeechToTextModel(main: Model?, secondary: SecondaryModelState): Boolean = when {
  main?.isChat == false -> true
  secondary == SecondaryModelState.None -> false
  secondary is SecondaryModelState.Failed && main?.llmSupportAudio == true -> secondary.canRetry(SystemClock.elapsedRealtime())
  else -> true
}

/**
 * A model can start or stop during the upload. The request keeps its permit, so it cannot change to a
 * model of the other type. False if the client must retry, instead of an error that looks permanent.
 */
internal fun canStillTranscribe(
  useSpeechModel: Boolean,
  mainBefore: Model?,
  secondaryBefore: SecondaryModelState,
  main: Model?,
  secondary: SecondaryModelState,
): Boolean {
  fun hasSpeechToText(main: Model?, secondary: SecondaryModelState) =
    main?.type == ModelType.SPEECH_TO_TEXT || secondary != SecondaryModelState.None
  return when {
    useSpeechModel -> useSpeechToTextModel(main, secondary) &&
      (hasSpeechToText(main, secondary) || !hasSpeechToText(mainBefore, secondaryBefore))
    main == null || !main.isChat -> false
    main.llmSupportAudio -> true
    // By name, because a model that wakes from its idle time is a new object.
    else -> main.name == mainBefore?.name && secondary == SecondaryModelState.None
  }
}

private fun KtorServer.unloadChatModelAfterOutOfMemory(main: Model?) {
  // Keep the identity check and unload together so we cannot unload a replacement.
  synchronized(modelLifecycle.keepAliveLock) {
    // By name, because a model that wakes from its idle time is a new object.
    if (main == null || modelLifecycle.currentModel?.name != main.name) return
    if (!modelLifecycle.emergencyUnloadOnOom() && ServerMetrics.status.value != ServerStatus.LOADING) {
      ServerMetrics.onServerError("Out of memory")
    }
  }
}

private suspend fun KtorServer.transcribeWithChatModel(
  upload: AudioMultipart,
  actualSize: Long,
  captureBody: (String) -> Unit,
  logId: String,
  prefs: RequestPrefsSnapshot,
): HttpResponse {
  val admission = modelLifecycle.tryAcquireRequestAdmission() ?: return httpServiceUnavailable(MODEL_RECOVERY_IN_PROGRESS_MESSAGE)
  return admission.use {
    val model = when (val selection = modelLifecycle.selectModel(null)) {
      is ModelLifecycle.ModelSelection.Ok -> selection.model
      is ModelLifecycle.ModelSelection.Error -> return selection.toHttpResponse()
    }
    if (prefs.rejectWhenBusy && ServerMetrics.isInferring.value) {
      return httpServiceUnavailable(
        "Server is busy processing another request. Disable \"Reject Requests When Busy\" in settings to queue instead.",
      )
    }
    RequestLogStore.update(logId) { it.copy(modelName = model.name) }
    audioTranscriptionHandler.handle(upload.fileBytes, upload.fields, actualSize, model, captureBody, logId = logId, prefs = prefs)
  }
}
