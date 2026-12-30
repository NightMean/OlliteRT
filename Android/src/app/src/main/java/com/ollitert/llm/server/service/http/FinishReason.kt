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

import kotlin.math.ceil

/**
 * Finish reasons, and the check whether a response ended at its token limit.
 * LiteRT-LM reports the same reason for a complete answer and for one that reached the requested
 * token limit, so the token count decides.
 */
object FinishReason {

  const val STOP = "stop"
  const val LENGTH = "length"
  const val TOOL_CALLS = "tool_calls"

  // Callers count tokens from text length or from output pieces. Both can be a little
  // lower than the true count.
  private const val TOLERANCE = 0.95

  fun reachedLimit(completionTokens: Int, maxTokens: Int?): Boolean =
    maxTokens != null && maxTokens > 0 && completionTokens >= ceil(maxTokens * TOLERANCE).toInt()

  fun of(reachedLimit: Boolean): String = if (reachedLimit) LENGTH else STOP
}
