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

import android.os.SystemClock
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.EMBEDDINGS_PATH
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.runtime.EmbeddingEngineFactory
import com.ollitert.llm.server.runtime.EmbeddingInputTooLongException
import com.ollitert.llm.server.runtime.EmbeddingModelInstance
import com.ollitert.llm.server.runtime.ModelClosedException
import com.ollitert.llm.server.service.inference.estimateTokensLong
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** The model gave numbers that cannot be compared. Some GPUs do this for single texts. */
private class UnusableVectorException : IllegalStateException("The model returned no usable vector")

/** Handles POST /v1/embeddings, in the format of the OpenAI API. */
internal class EmbeddingsHandler(
  private val json: Json,
  private val runner: NonChatRequestRunner,
) {
  suspend fun handle(
    body: String,
    captureBody: (String) -> Unit,
    captureResponse: (String) -> Unit,
    logId: String,
  ): HttpResponse {
    val requestId = runner.nextRequestId()
    captureBody(body)
    val request = try {
      parseEmbeddingRequest(json, body)
    } catch (e: SerializationException) {
      return httpBadRequest("Invalid JSON: ${e.message}", e)
    } catch (e: InvalidRequestException) {
      return httpBadRequest(e.message.orEmpty(), e)
    }
    val details = "texts=${request.texts.size} chars=${request.texts.sumOf { it.length }}"
    val response = runner.run(ModelType.EMBEDDING, EMBEDDINGS_PATH, logId, requestId, request.model, details) { model, timeoutMs ->
      answer(request, model, timeoutMs, logId)
    }
    if (response is HttpResponse.Json && response.statusCode in 200..299) captureResponse(response.body)
    return response
  }

  private suspend fun answer(request: EmbeddingRequest, model: Model, timeoutMs: Long, logId: String): HttpResponse {
    // The runtime does not report the number of tokens.
    val tokens = request.texts.sumOf(::estimateTokensLong)
    RequestLogStore.update(logId) { it.copy(inputTokenEstimate = tokens) }
    val instance = model.instance as? EmbeddingModelInstance ?: throw ModelClosedException()
    val vectorSize = resolveVectorSize(request.dimensions, model, instance.vectorSize)
    val startMs = SystemClock.elapsedRealtime()
    val vectors = try {
      request.texts.map { text ->
        instance.embed(text, vectorSize, timeoutMs).also { if (!EmbeddingEngineFactory.isUsable(it)) throw UnusableVectorException() }
      }
    } catch (e: EmbeddingInputTooLongException) {
      RequestLogStore.update(logId) {
        it.copy(inputTokenEstimate = e.tokens.toLong(), maxContextTokens = e.maxTokens.toLong(), isExactTokenCount = true)
      }
      return failedResponse(
        400, ErrorKind.CONTEXT_OVERFLOW,
        "A text in 'input' has ${e.tokens} tokens, but '${model.name}' takes ${e.maxTokens}. " +
          "Send shorter texts, or increase \"Max Tokens\" for the model in OlliteRT.",
      )
    }
    ServerMetrics.addTokensIn(tokens)
    ServerMetrics.recordEmbeddingRequest(tokens, SystemClock.elapsedRealtime() - startMs)
    return httpOkJson(renderEmbeddingResponse(vectors, request.isBase64, model.name, tokens))
  }
}
