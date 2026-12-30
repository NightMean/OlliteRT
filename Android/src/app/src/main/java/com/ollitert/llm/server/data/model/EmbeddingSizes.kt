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

package com.ollitert.llm.server.data.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/**
 * The default input size of an embedding model, if its file supports it. The time and the RAM for a
 * text on the CPU grow with the square of its length, so a mid-range phone is too slow for more.
 */
internal const val DEFAULT_EMBEDDING_MAX_TOKENS = 1024

/**
 * The sizes that the file of an embedding model supports. No other size works, so the user can
 * only choose one of these. A list is empty if the file does not show its sizes.
 */
@Immutable
@Serializable
data class EmbeddingSizes(
  /** How many tokens one input can have. Each size is a separate version of the model in the file. */
  val maxTokens: List<Int> = emptyList(),
  /** How many numbers a vector can have. The largest one is the full vector. */
  val vectorSizes: List<Int> = emptyList(),
) {
  val defaultMaxTokens: Int?
    get() = maxTokens.filter { it <= DEFAULT_EMBEDDING_MAX_TOKENS }.maxOrNull() ?: maxTokens.minOrNull()

  val defaultVectorSize: Int?
    get() = vectorSizes.maxOrNull()

  /** Model lists are written by hand, so the order and the values can be wrong. */
  fun normalized() = EmbeddingSizes(maxTokens.usable(), vectorSizes.usable())

  private fun List<Int>.usable() = filter { it > 0 }.distinct().sorted()
}
