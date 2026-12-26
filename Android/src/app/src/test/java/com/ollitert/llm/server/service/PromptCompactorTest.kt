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

import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [PromptCompactor] — progressive prompt compaction.
 *
 * These tests exercise the compaction strategies (truncation, tool compaction, trimming)
 * using real [PromptBuilder] prompt building. All functions are pure logic.
 */
class PromptCompactorTest {

  // ── estimateTokens() ─────────────────────────────────────────────────────

  @Test
  fun estimateTokensEmptyString() {
    assertEquals(0, estimateTokens(""))
  }

  @Test
  fun estimateTokensSingleChar() {
    // Single char → charLen/4 = 0, but coerceAtLeast(1) for non-empty
    assertEquals(1, estimateTokens("x"))
  }

  @Test
  fun estimateTokensNormalText() {
    // 12 chars / 4 = 3
    assertEquals(3, estimateTokens("Hello World!"))
  }

  @Test
  fun estimateTokensExactMultiple() {
    // 8 chars / 4 = 2
    assertEquals(2, estimateTokens("12345678"))
  }

  @Test
  fun estimateTokensThreeChars() {
    // 3 chars / 4 = 0, but coerceAtLeast(1) for non-empty
    assertEquals(1, estimateTokens("abc"))
  }

  // ── compactRawPrompt() ───────────────────────────────────────────────────

  @Test
  fun compactRawPromptFitsReturnsUnchanged() {
    val result = PromptCompactor.compactRawPrompt(
      prompt = "short",
      maxContext = 1000,
      trimPrompts = true,
    )
    assertEquals("short", result.prompt)
    assertFalse(result.compacted)
    assertTrue(result.strategies.isEmpty())
  }

  @Test
  fun compactRawPromptNullMaxContextReturnsUnchanged() {
    val result = PromptCompactor.compactRawPrompt(
      prompt = "anything goes",
      maxContext = null,
      trimPrompts = true,
    )
    assertEquals("anything goes", result.prompt)
    assertFalse(result.compacted)
  }

  @Test
  fun compactRawPromptTrimDisabledReturnsUnchanged() {
    val longPrompt = "x".repeat(10000)
    val result = PromptCompactor.compactRawPrompt(
      prompt = longPrompt,
      maxContext = 1, // way too small
      trimPrompts = false,
    )
    assertEquals(longPrompt, result.prompt)
    assertFalse(result.compacted)
  }

  @Test
  fun compactRawPromptTrimsTail() {
    val longPrompt = "START" + "x".repeat(100) + "END"
    // maxContext=5 → maxChars = 5*4 = 20 chars
    val result = PromptCompactor.compactRawPrompt(
      prompt = longPrompt,
      maxContext = 5,
      trimPrompts = true,
    )
    assertTrue(result.compacted)
    assertEquals(PromptCompactor.promptLimit(5) * 4, result.prompt.length)
    // Should keep the tail (most recent content)
    assertTrue("should end with END", result.prompt.endsWith("END"))
  }

  @Test
  fun compactRawPromptResultHasTrimmedStrategy() {
    val longPrompt = "x".repeat(100)
    val result = PromptCompactor.compactRawPrompt(
      prompt = longPrompt,
      maxContext = 5,
      trimPrompts = true,
    )
    assertEquals(listOf("trimmed"), result.strategies)
  }

  // ── compactChatPrompt() ──────────────────────────────────────────────────

  @Test
  fun compactChatPromptFitsReturnsUnchanged() {
    val messages = listOf(
      ChatMessage("user", ChatContent("hello")),
    )
    val result = PromptCompactor.compactChatPrompt(
      messages = messages,
      tools = null,
      toolChoice = null,
      chatTemplate = null,
      maxContext = 1000,
      truncateHistory = true,
      trimPrompts = true,
    )
    assertFalse(result.compacted)
    assertTrue(result.prompt.contains("hello"))
  }

  @Test
  fun compactChatPromptTruncatesHistory() {
    val longText = "x".repeat(200)
    val messages = listOf(
      ChatMessage("system", ChatContent("System instruction")),
      ChatMessage("user", ChatContent("old $longText")),
      ChatMessage("assistant", ChatContent("old reply $longText")),
      ChatMessage("user", ChatContent("current question")),
    )
    val result = PromptCompactor.compactChatPrompt(
      messages = messages,
      tools = null,
      toolChoice = null,
      chatTemplate = null,
      maxContext = 20,
      truncateHistory = true,
      trimPrompts = false,
    )
    assertTrue("should contain truncation strategy", result.strategies.any { it.startsWith("truncated:") })
  }

  @Test
  fun compactChatPromptPreservesSystemMessage() {
    val messages = listOf(
      ChatMessage("system", ChatContent("IMPORTANT_SYSTEM")),
      ChatMessage("user", ChatContent("old " + "x".repeat(200))),
      ChatMessage("user", ChatContent("new question")),
    )
    val result = PromptCompactor.compactChatPrompt(
      messages = messages,
      tools = null,
      toolChoice = null,
      chatTemplate = null,
      maxContext = 15,
      truncateHistory = true,
      trimPrompts = false,
    )
    assertTrue("system message should survive", result.prompt.contains("IMPORTANT_SYSTEM"))
  }

  @Test
  fun compactChatPromptNoTogglesReturnsOversized() {
    val messages = listOf(
      ChatMessage("user", ChatContent("x".repeat(1000))),
    )
    val result = PromptCompactor.compactChatPrompt(
      messages = messages,
      tools = null,
      toolChoice = null,
      chatTemplate = null,
      maxContext = 1,
      truncateHistory = false,
      trimPrompts = false,
    )
    assertFalse(result.compacted)
    assertTrue(result.strategies.isEmpty())
  }

  @Test
  fun compactChatPromptTrimsAsLastResort() {
    val messages = listOf(
      ChatMessage("user", ChatContent("x".repeat(1000))),
    )
    val result = PromptCompactor.compactChatPrompt(
      messages = messages,
      tools = null,
      toolChoice = null,
      chatTemplate = null,
      maxContext = 5, // maxChars = 20
      truncateHistory = false,
      trimPrompts = true,
    )
    assertTrue(result.compacted)
    assertTrue("should contain trimmed strategy", result.strategies.contains("trimmed"))
    assertEquals(PromptCompactor.promptLimit(5) * 4, result.prompt.length)
  }

  @Test
  fun truncationKeepsToolCallAndResultsTogether() {
    fun message(role: String, text: String) = ChatMessage(role = role, content = ChatContent(text))
    val call = message("assistant", "call")
    val messages = listOf(
      message("user", "x".repeat(400)), call, message("tool", "old"),
      call, message("tool", "first"), message("tool", "second"),
    )

    // The limit is too small for the history, and for the last turn alone.
    for (maxContext in listOf(60, 3)) {
      val result = PromptCompactor.compactChatPrompt(
        messages = messages, tools = null, toolChoice = null, chatTemplate = null,
        maxContext = maxContext, truncateHistory = true, trimPrompts = false,
      )
      assertEquals("assistant", result.messages.first().role)
      assertEquals(messages.takeLast(3), result.messages.takeLast(3))
    }

    // Some clients send the start of the answer. The question must stay with it.
    val prefilled = listOf(message("user", "x".repeat(400)), message("assistant", "{"))
    val result = PromptCompactor.compactChatPrompt(
      messages = prefilled, tools = null, toolChoice = null, chatTemplate = null,
      maxContext = 60, truncateHistory = true, trimPrompts = false,
    )
    assertEquals(prefilled, result.messages)
  }

  @Test
  fun trimmingRemovesTheImagesOfRemovedText() {
    val images = listOf(byteArrayOf(1), byteArrayOf(2))
    val mark = PromptBuilder.IMAGE_PLACEHOLDER
    val trimmed = PromptCompactor.CompactionResult("text $mark question", true, listOf("trimmed"), trimmedChars = 10)
    assertEquals(images.takeLast(1), trimmed.remainingImages(images))
    assertEquals(images, trimmed.copy(trimmedChars = 0).remainingImages(images))
  }
}
