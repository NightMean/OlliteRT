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
import android.os.SystemClock
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.cleanUpLiteRtErrorMessage
import com.ollitert.llm.server.data.model.CancelSource
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.describeError
import com.ollitert.llm.server.diagnostics.recordInferenceFailure
import com.ollitert.llm.server.runtime.ModelClosedException
import com.ollitert.llm.server.runtime.ModelTimeoutException
import com.ollitert.llm.server.service.inference.BridgeUtils
import com.ollitert.llm.server.service.inference.InferenceMetricsCollector
import com.ollitert.llm.server.service.inference.InferenceRunner
import com.ollitert.llm.server.service.inference.ModelAccess
import com.ollitert.llm.server.service.inference.label
import com.ollitert.llm.server.service.thermal.ThermalGuard
import com.ollitert.llm.server.service.thermal.refusalMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

private const val TAG = "OlliteRT.NonChatRequest"
private const val CLIENT_CLOSED_REQUEST = 499

/** The OpenAI libraries would send the same request up to two more times. */
private val NO_RETRY = mapOf("x-should-retry" to "false")

/** Runs a request that needs a model of another type than chat, until its answer, a stop, or an error. */
internal class NonChatRequestRunner(
  private val context: Context,
  private val thermalGuard: ThermalGuard,
  /** Can wait until a model is loaded. */
  private val acquireModel: (type: ModelType, requestedModel: String?) -> ModelAccess,
  /** Also counts the request. A handler calls it first, because refused requests count too. */
  val nextRequestId: () -> String,
  private val logEvent: (String) -> Unit,
) {
  /**
   * @param details for the diagnostic log, so without text of the client
   * @param answer can throw an [InvalidRequestException] with a text for the client
   */
  suspend fun run(
    type: ModelType,
    endpoint: String,
    logId: String,
    requestId: String,
    requestedModel: String?,
    details: String,
    answer: suspend (model: Model, timeoutMs: Long) -> HttpResponse,
  ): HttpResponse {
    // The answer if something ends the request before its result. The first reason counts.
    val stop = CompletableDeferred<HttpResponse>()
    try {
      thermalGuard.admit(stop) { stop.complete(httpThermalPause(it.refusalMessage())) }
        ?.let { return httpThermalPause(it.refusalMessage()) }
      RequestLogStore.registerCancellation(logId) { source ->
        stop.complete(stoppedResponse(source)).also { isStopped -> if (isStopped) markCancelled(logId) }
      }
      // In one block with the use of the model. Otherwise the model would stay reserved if the client
      // leaves while it loads.
      return withContext(Dispatchers.IO) {
        when (val access = acquireModel(type, requestedModel)) {
          is ModelAccess.Refused -> access.error.toHttpResponse()
          is ModelAccess.Ready -> access.use {
            RequestLogStore.update(logId) { it.copy(modelName = access.model.name) }
            logEvent(
              "request_start id=$requestId logId=$logId endpoint=$endpoint $details " +
                "model=${BridgeUtils.safeClientLabel(requestedModel)} resolved=${access.model.name}",
            )
            work(type, access, stop, answer).also {
              logEvent("request_done id=$requestId endpoint=$endpoint status=${it.statusCode}")
            }
          }
        }
      }
    } finally {
      thermalGuard.release(stop)
      RequestLogStore.unregisterCancellation(logId)
    }
  }

  private suspend fun work(
    type: ModelType,
    access: ModelAccess.Ready,
    stop: CompletableDeferred<HttpResponse>,
    answer: suspend (model: Model, timeoutMs: Long) -> HttpResponse,
  ): HttpResponse {
    val model = access.model
    val timeoutSeconds = ServerPrefs.getTimeoutBlocking(context)
    val startMs = SystemClock.elapsedRealtime()
    return try {
      coroutineScope {
        val result = async { answer(model, timeoutSeconds * 1000) }
        select {
          stop.onAwait {
            result.cancel()
            it
          }
          result.onAwait {
            // Next to another model, this value is about the main one.
            if (access.isMainModel && it.statusCode in 200..299) ServerMetrics.recordLatency(SystemClock.elapsedRealtime() - startMs)
            // A stop at the same moment has already marked the request as cancelled.
            if (stop.complete(it)) it else stop.await()
          }
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: InvalidRequestException) {
      httpBadRequest(e.message.orEmpty(), e)
    } catch (_: ModelClosedException) {
      httpServiceUnavailable("The ${type.label} model was unloaded. Send the request again.")
    } catch (_: ModelTimeoutException) {
      failedResponse(
        500, ErrorKind.TIMEOUT,
        "The ${type.label} model gave no result for $timeoutSeconds seconds. ${shorterRequestHint(type)}, or increase " +
          "\"Blocking timeout\" in the settings of OlliteRT.",
      ).copy(extraHeaders = NO_RETRY)
    } catch (e: Exception) {
      val summary = "'${model.name}' (${type.label}) could not process a request on ${model.loadedAccelerator}"
      Log.e(TAG, summary, e)
      recordInferenceFailure(type.label, summary, e)
      val message = cleanUpLiteRtErrorMessage(e.message.orEmpty()).trim()
      failedResponse(500, InferenceMetricsCollector.classifyLlmError(message), "The ${type.label} model failed: $message")
        .copy(loggableError = describeError(e))
    }
  }

  private fun markCancelled(logId: String) = RequestLogStore.update(logId) {
    it.copy(
      isPending = false, isCancelled = true, statusCode = CLIENT_CLOSED_REQUEST,
      latencyMs = SystemClock.elapsedRealtime() - it.createdAtElapsedMs,
    )
  }

  private fun stoppedResponse(source: CancelSource): HttpResponse.Json {
    val message = when (source) {
      CancelSource.USER -> InferenceRunner.USER_STOPPED_MESSAGE
      CancelSource.SERVER -> InferenceRunner.SERVER_STOPPED_MESSAGE
    }
    return httpInternalError(message).copy(extraHeaders = NO_RETRY)
  }
}

/** What the client can change if the request was too large for the phone. */
internal fun shorterRequestHint(type: ModelType): String = when (type) {
  ModelType.CHAT -> "Send a smaller image or audio file, or a shorter prompt"
  ModelType.EMBEDDING -> "Send fewer or shorter texts"
  ModelType.SPEECH_TO_TEXT -> "Send a shorter recording"
  ModelType.TEXT_TO_SPEECH -> "Send a shorter text"
}

/** Also counts the error. */
internal fun failedResponse(statusCode: Int, kind: ErrorKind, message: String): HttpResponse.Json {
  ServerMetrics.incrementErrorCount(kind.category)
  return httpJsonError(statusCode, message, kind = kind).copy(errorKind = kind)
}
