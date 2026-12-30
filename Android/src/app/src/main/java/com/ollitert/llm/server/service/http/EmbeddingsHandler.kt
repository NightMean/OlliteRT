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
import com.ollitert.llm.server.data.model.EMBEDDINGS_PATH
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.describeError
import com.ollitert.llm.server.diagnostics.recordInferenceFailure
import com.ollitert.llm.server.runtime.EmbeddingEngineFactory
import com.ollitert.llm.server.runtime.EmbeddingInputTooLongException
import com.ollitert.llm.server.runtime.EmbeddingModelClosedException
import com.ollitert.llm.server.runtime.EmbeddingModelInstance
import com.ollitert.llm.server.runtime.EmbeddingTimeoutException
import com.ollitert.llm.server.service.inference.BridgeUtils
import com.ollitert.llm.server.service.inference.EmbeddingModelAccess
import com.ollitert.llm.server.service.inference.InferenceMetricsCollector
import com.ollitert.llm.server.service.inference.InferenceRunner
import com.ollitert.llm.server.service.inference.estimateTokensLong
import com.ollitert.llm.server.service.thermal.ThermalGuard
import com.ollitert.llm.server.service.thermal.refusalMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val TAG = "OlliteRT.Embeddings"

/** The model gave numbers that cannot be compared. Some GPUs do this for single texts. */
private class UnusableVectorException : IllegalStateException("The model returned no usable vector")

/** Handles POST /v1/embeddings, in the format of the OpenAI API. */
internal class EmbeddingsHandler(
  private val context: Context,
  private val json: Json,
  private val thermalGuard: ThermalGuard,
  /** Can wait until a model is loaded. */
  private val acquireModel: (requestedModel: String?) -> EmbeddingModelAccess,
  private val nextRequestId: () -> String,
  private val logEvent: (String) -> Unit,
) {
  suspend fun handle(
    body: String,
    captureBody: (String) -> Unit,
    captureResponse: (String) -> Unit,
    logId: String,
  ): HttpResponse {
    val requestId = nextRequestId()
    captureBody(body)
    val request = try {
      parseEmbeddingRequest(json, body)
    } catch (e: SerializationException) {
      return httpBadRequest("Invalid JSON: ${e.message}", e)
    } catch (e: InvalidEmbeddingRequestException) {
      return httpBadRequest(e.message.orEmpty(), e)
    }
    // The answer if something ends the request before its last vector. The first reason counts.
    val stop = CompletableDeferred<HttpResponse.Json>()
    try {
      thermalGuard.admit(stop) { stop.complete(httpThermalPause(it.refusalMessage())) }
        ?.let { return httpThermalPause(it.refusalMessage()) }
      RequestLogStore.registerCancellation(logId) { source ->
        stop.complete(stoppedResponse(source)).also { isStopped -> if (isStopped) markCancelled(logId) }
      }
      // In one block with the use of the model. Otherwise the model would stay reserved if the client
      // leaves while it loads.
      return withContext(Dispatchers.IO) {
        when (val access = acquireModel(request.model)) {
          is EmbeddingModelAccess.Refused -> access.error.toHttpResponse()
          is EmbeddingModelAccess.Ready -> access.use {
            logEvent(
              "request_start id=$requestId logId=$logId endpoint=$EMBEDDINGS_PATH texts=${request.texts.size} " +
                "chars=${request.texts.sumOf { it.length }} model=${BridgeUtils.safeClientLabel(request.model)} resolved=${access.model.name}",
            )
            val response = answer(request, access, stop, logId)
            logEvent("request_done id=$requestId endpoint=$EMBEDDINGS_PATH status=${response.statusCode}")
            if (response.statusCode in 200..299) captureResponse(response.body)
            response
          }
        }
      }
    } finally {
      thermalGuard.release(stop)
      RequestLogStore.unregisterCancellation(logId)
    }
  }

  private suspend fun answer(
    request: EmbeddingRequest,
    access: EmbeddingModelAccess.Ready,
    stop: CompletableDeferred<HttpResponse.Json>,
    logId: String,
  ): HttpResponse.Json {
    val model = access.model
    // The runtime does not report the number of tokens.
    val tokens = request.texts.sumOf(::estimateTokensLong)
    RequestLogStore.update(logId) { it.copy(modelName = model.name, inputTokenEstimate = tokens) }
    val instance = model.instance as? EmbeddingModelInstance ?: return modelClosedResponse()
    val vectorSize = try {
      resolveVectorSize(request.dimensions, model, instance.vectorSize)
    } catch (e: InvalidEmbeddingRequestException) {
      return httpBadRequest(e.message.orEmpty(), e)
    }
    val timeoutSeconds = ServerPrefs.getTimeoutBlocking(context)
    val startMs = SystemClock.elapsedRealtime()
    return try {
      coroutineScope {
        val vectors = async {
          request.texts.map { text ->
            instance.embed(text, vectorSize, timeoutSeconds * 1000)
              .also { if (!EmbeddingEngineFactory.isUsable(it)) throw UnusableVectorException() }
          }
        }
        select {
          stop.onAwait {
            vectors.cancel()
            it
          }
          vectors.onAwait {
            val durationMs = SystemClock.elapsedRealtime() - startMs
            ServerMetrics.addTokensIn(tokens)
            ServerMetrics.recordEmbeddingRequest(tokens, durationMs)
            // Next to a chat model, this value is about the chat.
            if (access.isMainModel) ServerMetrics.recordLatency(durationMs)
            val response = httpOkJson(renderEmbeddingResponse(it, request.isBase64, model.name, tokens))
            // A stop at the same moment has already marked the request as cancelled.
            if (stop.complete(response)) response else stop.await()
          }
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: EmbeddingModelClosedException) {
      modelClosedResponse()
    } catch (e: EmbeddingInputTooLongException) {
      RequestLogStore.update(logId) {
        it.copy(inputTokenEstimate = e.tokens.toLong(), maxContextTokens = e.maxTokens.toLong(), isExactTokenCount = true)
      }
      failed(
        400, ErrorKind.CONTEXT_OVERFLOW,
        "A text in 'input' has ${e.tokens} tokens, but '${model.name}' takes ${e.maxTokens}. " +
          "Send shorter texts, or increase \"Max Tokens\" for the model in OlliteRT.",
      )
    } catch (_: EmbeddingTimeoutException) {
      // The OpenAI libraries would send the same texts up to two more times.
      failed(
        500, ErrorKind.TIMEOUT,
        "The embedding model needs more than $timeoutSeconds seconds for a text. Send shorter texts, or increase " +
          "\"Blocking timeout\" in the settings of OlliteRT.",
      ).copy(extraHeaders = NO_RETRY)
    } catch (e: Exception) {
      Log.e(TAG, "'${model.name}' could not process a text on ${model.loadedAccelerator}", e)
      recordInferenceFailure("embedding", "'${model.name}' could not process a text on ${model.loadedAccelerator}", e)
      val message = cleanUpLiteRtErrorMessage(e.message.orEmpty()).trim()
      failed(500, InferenceMetricsCollector.classifyLlmError(message), "The embedding model failed: $message")
        .copy(loggableError = describeError(e))
    }
  }

  private fun failed(statusCode: Int, kind: ErrorKind, message: String): HttpResponse.Json {
    ServerMetrics.incrementErrorCount(kind.category)
    return httpJsonError(statusCode, message, kind = kind).copy(errorKind = kind)
  }

  private fun modelClosedResponse() =
    httpServiceUnavailable("The embedding model was unloaded. Send the request again.")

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

  private companion object {
    const val CLIENT_CLOSED_REQUEST = 499
    val NO_RETRY = mapOf("x-should-retry" to "false")
  }
}
