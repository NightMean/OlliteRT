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
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.ThinkingConfig
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.ToolProvider
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationDispatchSessionTest {

  private val context: Context = mockk(relaxed = true)

  private fun sessionFor(
    model: Model,
    enableThinkingOverride: Boolean? = null,
    thinkingBudgetTokens: Int? = null,
    schemaInjectionProviders: List<ToolProvider> = emptyList(),
    responseFormatSchema: String? = null,
    prepareConversation: (() -> ConversationPreparation)? = null,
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
    prepareConversation = prepareConversation,
    schemaInjectionProviders = schemaInjectionProviders,
    schemaInjectionMessages = emptyList(),
    reinitIfNeeded = { null },
    logId = null,
    responseFormatSchema = responseFormatSchema,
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
  fun toolCallsFromSeparateMessagesAreAllKept() {
    val rome = ToolCall(name = "get_weather", arguments = mapOf("city" to "Rome"))
    val madrid = ToolCall(name = "get_weather", arguments = mapOf("city" to "Madrid"))
    mockkObject(ServerLlmModelHelper)
    try {
      every {
        ServerLlmModelHelper.runInference(
          context = any(), model = any(), input = any(), resultListener = any(), cleanUpListener = any(),
          onError = any(), images = any(), audioClips = any(), coroutineScope = any(), extraContext = any(),
          onNativeToolCalls = any(), onAnswerEnd = any(), incrementalUserText = any(), conversationCacheGeneration = any(),
          responseFormatSchema = any(), thinkingConfig = any(), repetitionPenaltyConfig = any(), maxOutputToken = any(),
        )
      } answers {
        @Suppress("UNCHECKED_CAST")
        val onNativeToolCalls = args[10] as (List<ToolCall>) -> Unit
        onNativeToolCalls(listOf(rome))
        onNativeToolCalls(listOf(madrid))
      }
      val session = sessionFor(Model(name = "tool-model"), schemaInjectionProviders = listOf(mockk()))

      session.runInference("input", onPartial = { _, _, _ -> }, onError = {})

      assertEquals(listOf(rome, madrid), session.capturedNativeToolCalls.get())
    } finally {
      unmockkObject(ServerLlmModelHelper)
    }
  }

  /** The runtime rejects all tools of a request when one of them has a name that its grammar cannot express. */
  @Test
  fun toolsWithoutGrammarRunWithoutTheLimit() {
    mockkObject(ServerLlmModelHelper)
    try {
      val limits = mutableListOf<Boolean>()
      every {
        ServerLlmModelHelper.resetConversation(
          context = any(), model = any(), supportImage = any(), supportAudio = any(), systemInstruction = any(),
          tools = any(), initialMessages = any(), enableConversationConstrainedDecoding = capture(limits),
          enableResponseFormat = any(), conversationCacheGeneration = any(), requestConfig = any(),
        )
      } answers {}
      var failure = ""
      every {
        ServerLlmModelHelper.runInference(
          context = any(), model = any(), input = any(), resultListener = any(), cleanUpListener = any(),
          onError = any(), images = any(), audioClips = any(), coroutineScope = any(), extraContext = any(),
          onNativeToolCalls = any(), onAnswerEnd = any(), incrementalUserText = any(), conversationCacheGeneration = any(),
          responseFormatSchema = any(), thinkingConfig = any(), repetitionPenaltyConfig = any(), maxOutputToken = any(),
        )
      } answers {
        if (limits.last() || "RESOURCE_EXHAUSTED" in failure) throw LiteRtLmJniException("Failed to start nativeSendMessageAsync: $failure")
      }
      fun limitsFor(error: String): List<Boolean> {
        failure = error
        limits.clear()
        sessionFor(Model(name = "tool-model"), schemaInjectionProviders = listOf(mockk())).run {
          resetConversation(cancelledWhileQueued = false, onInferenceStarted = {})
          runInference("input", onPartial = { _, _, _ -> }, onError = {})
        }
        return limits.toList()
      }

      assertEquals(listOf(true, false), limitsFor("INVALID_ARGUMENT: Invalid property name: \"\$filter\""))
      assertEquals(listOf(true, false), limitsFor("INTERNAL: Failed to create LLGuidance constraint: too complex"))
      assertThrows(LiteRtLmJniException::class.java) { limitsFor("RESOURCE_EXHAUSTED: Input token ids are too long.") }
      assertEquals(listOf(true), limits)
    } finally {
      unmockkObject(ServerLlmModelHelper)
    }
  }

  /** The runtime rejects a schema without the flag, and the flag costs about a second for each request. */
  @Test
  fun onlyJsonSchemaRequestsEnableTheResponseFormat() {
    mockkObject(ServerLlmModelHelper)
    try {
      val enabled = mutableListOf<Boolean>()
      every {
        ServerLlmModelHelper.resetConversation(
          context = any(), model = any(), supportImage = any(), supportAudio = any(), systemInstruction = any(),
          tools = any(), initialMessages = any(), enableConversationConstrainedDecoding = any(),
          enableResponseFormat = capture(enabled), conversationCacheGeneration = any(), requestConfig = any(),
        )
      } answers {}

      for (schema in listOf("{}", null)) {
        sessionFor(Model(name = "model"), responseFormatSchema = schema)
          .resetConversation(cancelledWhileQueued = false, onInferenceStarted = {})
      }

      assertEquals(listOf(true, false), enabled)
    } finally {
      unmockkObject(ServerLlmModelHelper)
    }
  }

  @Test
  fun templateValuesOfTheRequestGoToTheRuntimeWithTheThinkingMode() {
    // Continues a conversation, so the test needs no runtime.
    val preparation = ConversationPreparation("next", cacheGeneration = 1L, templateValues = mapOf("target_lang" to "de"))
    fun contextFor(model: Model) = sessionFor(model, prepareConversation = { preparation }).run {
      resetConversation(cancelledWhileQueued = false, onInferenceStarted = {})
      extraContext
    }

    assertEquals(mapOf("target_lang" to "de"), contextFor(Model(name = "translator")))
    assertEquals(mapOf("target_lang" to "de", "enable_thinking" to true), contextFor(thinkingModel()))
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
