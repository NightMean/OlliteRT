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

import com.ollitert.llm.server.runtime.AnswerEnd
import kotlin.math.ceil

/**
 * Finish reasons, and the check whether a limit cut an answer off.
 * LiteRT-LM reports the same reason for a complete answer and for one that reached the requested
 * token limit, so the token count decides. It has a different reason for a full context window.
 */
object FinishReason {

  const val STOP = "stop"
  const val LENGTH = "length"
  const val TOOL_CALLS = "tool_calls"

  // Without a count from the runtime, the caller's count can be a little lower than the true count.
  private const val TOLERANCE = 0.95

  // Speculative decoding can count this many tokens after the text of a complete answer: the end
  // token and the guesses after it.
  private const val MAX_TOKENS_AFTER_TEXT = 5

  /**
   * [text] is the thinking and the answer, which came in [pieces] from the runtime.
   * [estimatedTokens] replaces the token count if the runtime gives none.
   */
  fun isCutOff(end: AnswerEnd?, text: String, pieces: Int, estimatedTokens: Int, maxTokens: Int?): Boolean {
    if (end?.isContextFull == true) return true
    if (maxTokens == null || maxTokens <= 0) return false
    val tokens = end?.generatedTokens ?: return estimatedTokens >= ceil(maxTokens * TOLERANCE).toInt()
    if (tokens < maxTokens) return false
    val isComplete = if (end.isSpeculative) {
      // Each token with text has at least one byte, so this short answer ended before the limit.
      // More tokens than that have no text, as in a tool call, which the limit can cut off.
      val bytes = text.toByteArray().size
      bytes in 1 until maxTokens && tokens <= bytes + MAX_TOKENS_AFTER_TEXT
    } else {
      // Only the last token has no text, so it is the end token.
      pieces == maxTokens - 1
    }
    return !isComplete
  }

  fun of(isCutOff: Boolean): String = if (isCutOff) LENGTH else STOP
}
