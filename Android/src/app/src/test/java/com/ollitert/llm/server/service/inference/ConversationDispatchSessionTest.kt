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

package com.ollitert.llm.server.service.inference

import android.content.Context
import com.google.ai.edge.litertlm.ThinkingConfig
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.prefs.ConfigKeys
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationDispatchSessionTest {

  private val context: Context = mockk(relaxed = true)

  private fun sessionFor(
    model: Model,
    enableThinkingOverride: Boolean? = null,
    thinkingBudgetTokens: Int? = null,
  ): ConversationDispatchSession = ConversationDispatchSession(
    context = context,
    debugLogTag = "TestTag",
    incrementalReuseLabel = "test",
    model = model,
    requestId = "req-1",
    images = emptyList(),
    audioClips = emptyList(),
    supportImage = false,
    supportAudio = false,
    enableThinkingOverride = enableThinkingOverride,
    suppressPerModelSystem = false,
    buildSystemInstruction = { null },
    configSnapshot = null,
    incrementalUserText = null,
    conversationCacheGeneration = null,
    prepareConversation = null,
    schemaInjectionProviders = emptyList(),
    schemaInjectionMessages = emptyList(),
    reinitIfNeeded = { null },
    logId = null,
    thinkingBudgetTokens = thinkingBudgetTokens,
  )

  private fun thinkingModel(
    enabledInConfig: Boolean = true,
    budgetInConfig: Int? = null,
  ): Model = Model(
    name = "thinking-model",
    capabilities = setOf(ModelCapability.THINKING),
  ).apply {
    val cfg = mutableMapOf<String, Any>(ConfigKeys.ENABLE_THINKING.id to enabledInConfig)
    if (budgetInConfig != null) cfg[ConfigKeys.THINKING_BUDGET.id] = budgetInConfig
    configValues = cfg
  }

  @Test
  fun thinkingEnabledEmitsKotlinBooleanTrueInExtraContext() {
    val session = sessionFor(thinkingModel(enabledInConfig = true))
    assertTrue(session.enableThinking)
    val value = session.extraContext?.get("enable_thinking")
    assertTrue("enable_thinking must be a Kotlin Boolean, was ${value?.javaClass}", value is Boolean)
    assertEquals(true, value)
    // Unbounded thinking has no ThinkingConfig override when no budget is configured.
    assertNull(session.sdkThinkingConfig)
  }

  @Test
  fun thinkingDisabledEmitsExplicitBooleanFalseAndExplicitThinkingConfigFalse() {
    val session = sessionFor(
      model = thinkingModel(enabledInConfig = true, budgetInConfig = 1024),
      enableThinkingOverride = false,
    )
    assertFalse(session.enableThinking)
    val value = session.extraContext?.get("enable_thinking")
    assertTrue("enable_thinking must be a Kotlin Boolean, was ${value?.javaClass}", value is Boolean)
    assertEquals(false, value)
    assertEquals(ThinkingConfig(enableThinking = false), session.sdkThinkingConfig)
  }

  @Test
  fun positiveThinkingBudgetEnablesThinkingWhenOverrideIsNull() {
    val session = sessionFor(
      model = thinkingModel(enabledInConfig = false),
      enableThinkingOverride = null,
      thinkingBudgetTokens = 512,
    )
    assertTrue(session.enableThinking)
    assertEquals(true, session.extraContext?.get("enable_thinking"))
    assertEquals(
      ThinkingConfig(enableThinking = true, thinkingTokenBudget = 512),
      session.sdkThinkingConfig,
    )
  }

  @Test
  fun nonThinkingModelReturnsNullExtraContextAndNullThinkingConfig() {
    val plainModel = Model(name = "plain-model", capabilities = emptySet())
    val session = sessionFor(
      model = plainModel,
      enableThinkingOverride = true,
      thinkingBudgetTokens = 512,
    )
    assertFalse(session.enableThinking)
    assertNull(session.extraContext)
    assertNull(session.sdkThinkingConfig)
  }
}
