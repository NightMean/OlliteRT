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

package com.ollitert.llm.server.runtime

import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.ollitert.llm.server.common.EmbeddingSettings
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.embeddingSettings
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.recordHang
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/** Turns one text into a vector of length 1. */
internal interface TextEmbedder : AutoCloseable {
  /** Cuts the vector to [vectorSize] numbers. Null keeps the full vector. */
  fun embed(text: String, vectorSize: Int?): FloatArray
}

/** The text has more tokens than the loaded model can take. */
internal class EmbeddingInputTooLongException(val tokens: Int, val maxTokens: Int, cause: Throwable) :
  Exception("The text has $tokens tokens, but the model can take $maxTokens", cause)

internal class LiteRtTextEmbedder(private val engine: EmbeddingEngine) : TextEmbedder {
  fun initialize() = engine.initialize()

  override fun embed(text: String, vectorSize: Int?): FloatArray = try {
    engine.computeEmbedding(
      listOf(InputData.Text(text)),
      EmbeddingOptions(normalize = true, outputSize = vectorSize),
    ).embedding
  } catch (e: LiteRtLmJniException) {
    throw tooLongError(e) ?: e
  }

  override fun close() = engine.close()

  internal companion object {
    /** The only part of the runtime error that has the number of tokens. */
    private val TOO_LONG = Regex("""Input sequence length \((\d+)\) exceeds maximum supported signature length \((\d+)\)""")

    fun tooLongError(error: Exception): EmbeddingInputTooLongException? {
      val (tokens, maxTokens) = TOO_LONG.find(error.message.orEmpty())?.destructured ?: return null
      return EmbeddingInputTooLongException(tokens.toIntOrNull() ?: return null, maxTokens.toIntOrNull() ?: return null, error)
    }
  }
}

/** The model was unloaded while the request waited. */
internal class EmbeddingModelClosedException : IllegalStateException("The embedding model was unloaded")

/** The runtime needs too long for a text. It cannot be stopped, so the model is blocked until it returns. */
internal class EmbeddingTimeoutException : IllegalStateException("The embedding model did not answer in time")

/** Like [embeddingSettings], with the size of the loaded model if the user did not choose one. */
internal val Model.activeEmbeddingSettings: EmbeddingSettings?
  get() = embeddingSettings?.let { it.copy(vectorSize = it.vectorSize ?: (instance as? EmbeddingModelInstance)?.vectorSize) }

/**
 * A loaded embedding model. The runtime works on one text at a time. Requests take turns after each
 * text, so a request with one text does not wait for all texts of a larger one.
 */
class EmbeddingModelInstance internal constructor(
  private val embedder: TextEmbedder,
  /** How many numbers the full vector has. */
  val vectorSize: Int,
) : AutoCloseable {
  private val turn = Mutex()

  /** Not the scope of a request: the runtime goes on after the client left, and keeps its turn. */
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  @Volatile private var isClosed = false
  @Volatile private var timedOutWork: Deferred<FloatArray>? = null

  /** The wait for other requests counts for [timeoutMs] too. */
  internal suspend fun embed(text: String, vectorSize: Int?, timeoutMs: Long): FloatArray {
    if (timedOutWork?.isActive == true) throw EmbeddingTimeoutException()
    var work: Deferred<FloatArray>? = null
    return withTimeoutOrNull(timeoutMs) {
      turn.lock()
      scope.async {
        try {
          if (isClosed) throw EmbeddingModelClosedException()
          embedder.embed(text, vectorSize)
        } finally {
          turn.unlock()
        }
      }.also { work = it }.await()
    } ?: run {
      work?.takeIf { it.isActive }?.let {
        timedOutWork = it
        recordHang("embedding-timeout", "The embedding model did not answer within $timeoutMs ms")
      }
      throw EmbeddingTimeoutException()
    }
  }

  /** Waits for the text that the runtime works on. Not for the main thread. */
  override fun close() {
    if (isClosed) return
    isClosed = true
    val hasTurn = runBlocking {
      withTimeoutOrNull(STOP_TIMEOUT_MS) {
        turn.lock()
        true
      }
    } == true
    if (!hasTurn) {
      // The runtime would wait for the same text, and then no other model could load.
      Log.e(TAG, "The embedding model does not stop. Its memory stays in use until the app restarts")
      return
    }
    try {
      embedder.close()
    } finally {
      turn.unlock()
    }
  }

  private companion object {
    const val TAG = "OlliteRT.EmbeddingModel"
    const val STOP_TIMEOUT_MS = 60_000L
  }
}
