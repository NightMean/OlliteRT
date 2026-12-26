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

import com.ollitert.llm.server.service.http.FinishReason

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FinishReasonTest {

  @Test
  fun limitIsReachedAtTheCountOrJustBelowIt() {
    assertTrue(FinishReason.reachedLimit(completionTokens = 100, maxTokens = 100))
    assertTrue(FinishReason.reachedLimit(completionTokens = 95, maxTokens = 100))
    assertFalse(FinishReason.reachedLimit(completionTokens = 94, maxTokens = 100))
  }

  @Test
  fun smallLimitsAreExact() {
    assertTrue(FinishReason.reachedLimit(completionTokens = 5, maxTokens = 5))
    assertFalse(FinishReason.reachedLimit(completionTokens = 4, maxTokens = 5))
  }

  @Test
  fun noLimitIsNeverReached() {
    assertFalse(FinishReason.reachedLimit(completionTokens = 100, maxTokens = null))
    assertFalse(FinishReason.reachedLimit(completionTokens = 100, maxTokens = 0))
    assertFalse(FinishReason.reachedLimit(completionTokens = 0, maxTokens = 1))
  }
}
