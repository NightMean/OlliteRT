/*
 * Copyright 2025-2026 @NightMean (https://github.com/NightMean)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.ollitert.llm.server.runtime

import android.content.Context
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.repository.RequestLogStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConversationResetTest {
  private val context = mockk<Context>()
  private val engine = Engine(EngineConfig(modelPath = "test.litertlm"))
  private val instance = LlmModelInstance(engine, mockk<Conversation>(relaxed = true), chatTemplate = "adapted")
  private val model = Model(name = "test-model", downloadFileName = "test.litertlm", instance = instance)

  @Before
  fun setUp() {
    RequestLogStore.resetForTesting()
    mockkObject(LiteRtEngineFactory)
    every { context.getString(R.string.error_conversation_reset_failed, any<String>()) } answers {
      "Setup failed. ${secondArg<Array<out Any>>().single()}"
    }
    every { context.getString(R.string.logs_event_conversation_reset_failed, any<String>()) } answers {
      "Failed to reset conversation: ${secondArg<Array<out Any>>().single()}"
    }
  }

  @After
  fun cleanUp() {
    unmockkObject(LiteRtEngineFactory)
    RequestLogStore.resetForTesting()
  }

  @Test
  fun tokenizerFailureReportsCauseAndKeepsEngineUsable() {
    val tokenizerDetail = "This tokenizer cannot use constrained decoding."
    every { context.getString(R.string.error_conversation_tokenizer_unsupported) } returns tokenizerDetail
    val recoveredConversation = mockk<Conversation>(relaxed = true)
    val nextConversation = mockk<Conversation>(relaxed = true)
    every { LiteRtEngineFactory.createConversation(engine, "adapted", model, any(), any(), any(), any(), any(), any()) } throws LiteRtLmJniException(
      "Failed to create conversation: INVALID_ARGUMENT: " +
        "Constrained decoding is only supported for SentencePiece tokenizer.",
    ) andThen nextConversation
    every { LiteRtEngineFactory.createIdleConversation(engine) } returns recoveredConversation

    val error = assertThrows(IllegalStateException::class.java) {
      ServerLlmModelHelper.resetConversation(context, model, enableConversationConstrainedDecoding = true, requestConfig = null)
    }

    assertEquals("Setup failed. $tokenizerDetail", error.message)
    assertTrue(RequestLogStore.entries.value.single().path.endsWith(tokenizerDetail))
    assertSame(instance, model.instance)
    assertSame(recoveredConversation, instance.conversation)

    ServerLlmModelHelper.resetConversation(context, model, requestConfig = null)
    assertSame(nextConversation, instance.conversation)
  }

  @Test
  fun failedRecoveryClearsModelWithoutExposingNativeRequestData() {
    val privateInput = "request content must stay private"
    every { context.getString(R.string.error_conversation_litert_status, any<String>()) } answers {
      "LiteRT status: ${secondArg<Array<out Any>>().single()}"
    }
    every { LiteRtEngineFactory.createConversation(engine, "adapted", model, any(), any(), any(), any(), any(), any()) } throws LiteRtLmJniException(
      "Failed to create conversation config: INVALID_ARGUMENT: $privateInput",
    )
    every { LiteRtEngineFactory.createIdleConversation(engine) } throws
      LiteRtLmJniException("Failed to create conversation: INTERNAL: $privateInput")

    val error = assertThrows(IllegalStateException::class.java) {
      ServerLlmModelHelper.resetConversation(context, model, requestConfig = null)
    }

    assertNull(model.instance)
    assertTrue(error.message.orEmpty().contains("INVALID_ARGUMENT"))
    assertFalse(error.stackTraceToString().contains(privateInput))
    assertFalse(RequestLogStore.entries.value.single().path.contains(privateInput))
  }
}
