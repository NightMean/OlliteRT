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

package com.ollitert.llm.server.service

import com.ollitert.llm.server.runtime.AnswerEnd
import com.ollitert.llm.server.runtime.answerEndOf
import com.ollitert.llm.server.service.http.FinishReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FinishReasonTest {

  private fun isCutOff(end: AnswerEnd?, pieces: Int, maxTokens: Int?, text: String = "x".repeat(4 * pieces)) =
    FinishReason.isCutOff(end, text, pieces, estimatedTokens = pieces, maxTokens)

  private fun counted(tokens: Int, isSpeculative: Boolean = false) =
    AnswerEnd(isContextFull = false, generatedTokens = tokens, isSpeculative = isSpeculative)

  @Test
  fun tokenCountOfTheRuntimeDecides() {
    // A speculative answer has fewer pieces than tokens.
    assertTrue(isCutOff(counted(100, isSpeculative = true), pieces = 42, maxTokens = 100))
    assertFalse(isCutOff(counted(99, isSpeculative = true), pieces = 42, maxTokens = 100))
    // The marks around the thinking are tokens without a piece.
    assertTrue(isCutOff(counted(20), pieces = 16, maxTokens = 20))
    assertFalse(isCutOff(counted(97), pieces = 96, maxTokens = 100))
  }

  @Test
  fun completeAnswerWithItsEndTokenAtTheLimitIsNotCutOff() {
    assertFalse(isCutOff(counted(4), pieces = 3, maxTokens = 4))
    assertTrue(isCutOff(counted(4), pieces = 4, maxTokens = 4))
    // The count of a speculative answer can include guesses after its end.
    assertFalse(isCutOff(counted(5, isSpeculative = true), pieces = 3, maxTokens = 4, text = "102"))
    assertTrue(isCutOff(counted(5, isSpeculative = true), pieces = 2, maxTokens = 2, text = "10"))
    // A tool call after the text has tokens but no text.
    assertTrue(isCutOff(counted(30, isSpeculative = true), pieces = 2, maxTokens = 30, text = "Sure."))
  }

  @Test
  fun fullContextWindowCutsAnAnswerWithoutALimit() {
    assertTrue(isCutOff(AnswerEnd(isContextFull = true, generatedTokens = null), pieces = 10, maxTokens = null))
    assertFalse(isCutOff(counted(1000), pieces = 1000, maxTokens = null))
    assertFalse(isCutOff(counted(1000), pieces = 1000, maxTokens = 0))
  }

  @Test
  fun estimateDecidesWithoutACount() {
    val uncounted = AnswerEnd(isContextFull = false, generatedTokens = null)
    assertTrue(isCutOff(uncounted, pieces = 95, maxTokens = 100))
    assertFalse(isCutOff(uncounted, pieces = 94, maxTokens = 100))
    assertTrue(isCutOff(uncounted, pieces = 5, maxTokens = 5))
    assertFalse(isCutOff(uncounted, pieces = 4, maxTokens = 5))
  }

  @Test
  fun answerEndCountsThePlainAndTheSpeculativeTokens() {
    assertEquals(AnswerEnd(isContextFull = true, generatedTokens = null), answerEndOf("max_tokens", emptyMap()))
    assertEquals(counted(12), answerEndOf("stop", mapOf("plain_steps" to 12.0)))
    assertEquals(
      counted(43, isSpeculative = true),
      answerEndOf("stop", mapOf("plain_steps" to 3.0, "mtp_rounds" to 14.0, "mtp_emitted_tokens" to 40.0)),
    )
  }
}
