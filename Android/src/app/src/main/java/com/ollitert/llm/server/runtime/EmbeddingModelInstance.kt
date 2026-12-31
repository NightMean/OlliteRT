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
import com.ollitert.llm.server.common.NonChatSettings
import com.ollitert.llm.server.common.SpeechSettings
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.nonChatSettings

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

/** Like [nonChatSettings], with the vector size of the loaded model if the user did not choose one. */
internal val Model.activeSettings: NonChatSettings?
  get() = when (val settings = nonChatSettings) {
    is EmbeddingSettings -> settings.copy(vectorSize = settings.vectorSize ?: (instance as? EmbeddingModelInstance)?.vectorSize)
    is SpeechSettings, null -> settings
  }

/**
 * A loaded embedding model. Requests take turns after each text, so a request with one text does not
 * wait for all texts of a larger one.
 */
class EmbeddingModelInstance internal constructor(
  private val embedder: TextEmbedder,
  /** How many numbers the full vector has. */
  val vectorSize: Int,
) : NonChatModelInstance {
  private val turns = ModelTurns("embedding", embedder::close)

  /** @param timeoutMs how long the model can work on one text, also on one of another request */
  internal suspend fun embed(text: String, vectorSize: Int?, timeoutMs: Long): FloatArray =
    turns.take(timeoutMs) { embedder.embed(text, vectorSize) }

  /** Waits for the text that the runtime works on. Not for the main thread. */
  override fun close() = turns.close()
}
