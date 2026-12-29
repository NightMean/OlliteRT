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
  fun truncationKeepsAnImageThatCameBeforeItsQuestion() {
    val image = ContentPart(type = "image_url", image_url = ImageUrl("data:image/jpeg;base64,AAAA"))
    val messages = listOf(
      ChatMessage("user", ChatContent("old question")),
      ChatMessage("assistant", ChatContent("old answer")),
      ChatMessage("user", ChatContent("", listOf(image))),
      ChatMessage("user", ChatContent("What is shown? " + "x".repeat(400))),
    )

    val result = PromptCompactor.compactChatPrompt(
      messages = messages, tools = null, toolChoice = null, chatTemplate = null,
      maxContext = 60, truncateHistory = true, trimPrompts = false,
    )

    assertEquals(messages.takeLast(2), result.messages)

    // Others send the image after its question.
    val questionFirst = listOf(ChatMessage("user", ChatContent("old")), ChatMessage("assistant", ChatContent("old")), messages[3], messages[2])
    val kept = PromptCompactor.compactChatPrompt(
      messages = questionFirst, tools = null, toolChoice = null, chatTemplate = null,
      maxContext = 60, truncateHistory = true, trimPrompts = false,
    )
    assertEquals(questionFirst.takeLast(2), kept.messages)

    // An instruction can follow them.
    for (request in listOf(questionFirst, messages)) {
      val instructionLast = request + ChatMessage("user", ChatContent("Reply yes or no."))
      val complete = PromptCompactor.compactChatPrompt(
        messages = instructionLast, tools = null, toolChoice = null, chatTemplate = null,
        maxContext = 60, truncateHistory = true, trimPrompts = false,
      )
      assertEquals(instructionLast.takeLast(3), complete.messages)
    }

    // A long tool result before the image can still go, so that the question fits.
    val afterTool = listOf(
      ChatMessage("assistant", ChatContent("call")), ChatMessage("tool", ChatContent("x".repeat(400))),
      messages[2], ChatMessage("user", ChatContent("What is shown?")),
    )
    val fitting = PromptCompactor.compactChatPrompt(
      messages = afterTool, tools = null, toolChoice = null, chatTemplate = null,
      maxContext = 60, truncateHistory = true, trimPrompts = false,
    )
    assertEquals(afterTool.takeLast(2), fitting.messages)
  }

  @Test
  fun imagesCountWhenTheChatIsShortened() {
    val image = ContentPart(type = "image_url", image_url = ImageUrl("data:image/jpeg;base64,AAAA"))
    fun question(text: String, images: Int) = ChatMessage("user", ChatContent(text, listOf(ContentPart("text", text)) + List(images) { image }))
    fun compact(messages: List<ChatMessage>, trimPrompts: Boolean) = PromptCompactor.compactChatPrompt(
      messages = messages, tools = null, toolChoice = null, chatTemplate = null,
      maxContext = 4000, truncateHistory = !trimPrompts, trimPrompts = trimPrompts, interleaveImagePlaceholders = true,
    )
    fun images(messages: List<ChatMessage>) = messages.sumOf { m -> m.content.parts.count { it.type == "image_url" } }
    fun marks(prompt: String) = prompt.split(PromptBuilder.IMAGE_PLACEHOLDER).size - 1

    // The text alone has about 2,500 tokens and fits into 3,000. On a phone, this chat had 5,284 tokens.
    val chat = List(10) { listOf(question("x".repeat(1000), 1), ChatMessage("assistant", ChatContent("ok"))) }.flatten() + question("next", 0)
    val truncated = compact(chat, trimPrompts = false)
    assertTrue("${images(truncated.messages)}", images(truncated.messages) in 5..6)
    assertEquals("next", truncated.messages.last().content.text)

    // Trimming removes the first images, not the question, which can also come before them.
    val images = ChatMessage("user", ChatContent("", List(14) { image }))
    val text = ChatMessage("user", ChatContent("What is shown?"))
    for (messages in listOf(listOf(question("What is shown?", 14)), listOf(images, text), listOf(text, images), listOf(text, images, question("Be brief.", 0)))) {
      val single = compact(messages, trimPrompts = true)
      assertTrue(single.prompt, "What is shown?" in single.prompt)
      assertTrue("${marks(single.prompt)}", marks(single.prompt) in 10..11)
      assertEquals(marks(single.prompt), single.remainingImages(List(14) { byteArrayOf(1) }).size)
    }
    // Long old text goes before the images of the question.
    val oldText = compact(listOf(ChatMessage("user", ChatContent("x".repeat(14_000))), question("What is shown?", 3)), trimPrompts = true)
    assertEquals(3, marks(oldText.prompt))
    assertTrue("What is shown?" in oldText.prompt)

    // The image of the question stays, and the text around it becomes shorter.
    for (messages in listOf(
      listOf(question("x".repeat(11_500) + " What is shown?", 1)),
      listOf(ChatMessage("user", ChatContent("", listOf(image))), ChatMessage("user", ChatContent("x".repeat(20_000) + " What is shown?"))),
      listOf(ChatMessage("user", ChatContent("y".repeat(5_000))), question("x".repeat(11_500) + " What is shown?", 3)),
    )) {
      val longQuestion = compact(messages, trimPrompts = true).prompt
      assertEquals(1, marks(longQuestion))
      assertTrue("${longQuestion.length}", longQuestion.length in 10_900..11_000)
      assertTrue(longQuestion.trimEnd().endsWith("What is shown?"))
    }
    // With tools, only the last input is trimmed, after the runtime got the history.
    val input = PromptBuilder.IMAGE_PLACEHOLDER + "x".repeat(11_500) + "What is shown?"
    val sentInput = PromptCompactor.CompactionResult(input, false, emptyList())
      .trimmed(input, maxContext = 4000, reservedChars = 0, trimPrompts = true, hasImages = true)
    assertEquals(1, marks(sentInput))
    assertTrue("${sentInput.length}", sentInput.length in 10_900..11_000)

    // A text can quote the mark. It is not an image then.
    val quote = listOf(ChatMessage("user", ChatContent(PromptBuilder.IMAGE_PLACEHOLDER.repeat(20))))
    val quoted = PromptCompactor.compactChatPrompt(
      messages = quote, tools = null, toolChoice = null, chatTemplate = null,
      maxContext = 4000, truncateHistory = true, trimPrompts = true,
    )
    assertFalse(quoted.compacted)

    // No room for even one image, because of the Custom System Prompt or the instructions of the client.
    // The runtime then gets the complete text and decides.
    for ((reservedChars, instructions) in listOf(11_000 to "Be brief.", 0 to "x".repeat(11_300))) {
      val noRoom = PromptCompactor.compactChatPrompt(
        messages = listOf(ChatMessage("system", ChatContent(instructions)), text, ChatMessage("user", ChatContent("", listOf(image)))),
        tools = null, toolChoice = null, chatTemplate = null, maxContext = 4000, truncateHistory = false, trimPrompts = true,
        interleaveImagePlaceholders = true, reservedChars = reservedChars,
      )
      assertFalse("$reservedChars", noRoom.compacted)
    }

    // An image further back needs no room. The chat stays usable without it, also when the text after it is short.
    for ((before, after) in listOf(10 to 8_000, 8_000 to 300, 8_000 to 8_000)) {
      val oldImage = PromptCompactor.compactChatPrompt(
        messages = listOf(
          ChatMessage("system", ChatContent("x".repeat(11_100))), question("y".repeat(before), 1),
          ChatMessage("assistant", ChatContent("z".repeat(after))), question("turn on the light", 0),
        ),
        tools = null, toolChoice = null, chatTemplate = null, maxContext = 4000, truncateHistory = false, trimPrompts = true,
        interleaveImagePlaceholders = true,
      )
      assertTrue("$before $after", oldImage.compacted)
      assertTrue("${oldImage.prompt.length}", oldImage.prompt.length <= 12_000)
      assertTrue("turn on the light" in oldImage.prompt)
      assertEquals(0, oldImage.remainingImages(listOf(byteArrayOf(1))).size)
    }
  }

  @Test
  fun imagesOfInstructionsStayAtTheirPlaceWhenTheChatIsTrimmed() {
    fun message(role: String, text: String) = ChatMessage(
      role, ChatContent(text, listOf(ContentPart("text", text), ContentPart("image_url", image_url = ImageUrl("data:image/jpeg;base64,AAAA")))),
    )
    val messages = listOf(
      message("system", "Compare with this."), message("user", "old"),
      ChatMessage("assistant", ChatContent("ok")), message("user", "x".repeat(11_500)),
    )
    val (reference, old, new) = listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
    val trimmed = PromptCompactor.compactChatPrompt(
      messages = messages, tools = null, toolChoice = null, chatTemplate = null, maxContext = 4000,
      truncateHistory = false, trimPrompts = true, interleaveImagePlaceholders = true,
    )
    assertEquals(listOf(reference, new), trimmed.remainingImages(listOf(reference, old, new)))
    assertTrue("${trimmed.prompt.length}", trimmed.prompt.length + 2 * 1024 in 11_900..12_000)
  }

  @Test
  fun trimmingRemovesTheImagesOfRemovedText() {
    val images = listOf(byteArrayOf(1), byteArrayOf(2))
    val mark = PromptBuilder.IMAGE_PLACEHOLDER
    val trimmed = PromptCompactor.CompactionResult("text $mark question", true, listOf("trimmed"), trimmedChars = 10)
    assertEquals(images.takeLast(1), trimmed.remainingImages(images))
    assertEquals(images, trimmed.copy(trimmedChars = 0).remainingImages(images))
    // When all image placeholders were trimmed away (marks == 0), no stale images should survive.
    val allRemoved = PromptCompactor.CompactionResult("question without marks", true, listOf("trimmed"), trimmedChars = 20)
    assertTrue(allRemoved.remainingImages(images).isEmpty())
    assertTrue(trimmed.remainingImages(images, sentText = "plain text without marks").isEmpty())
  }

  @Test
  fun compactChatPromptTriggersAtPromptLimitAndPreservesSystemPrefixWhenTrimming() {
    // maxContext = 100 -> promptLimit = 75 tokens (300 chars).
    // Prompt of ~360 chars (90 tokens) is between promptLimit (75) and maxContext (100).
    val messages = listOf(
      ChatMessage("system", ChatContent("KEEP_THIS_SYSTEM_PREFIX")),
      ChatMessage("user", ChatContent("A".repeat(320) + "TAIL_MARKER")),
    )
    val result = PromptCompactor.compactChatPrompt(
      messages = messages,
      tools = null,
      toolChoice = null,
      chatTemplate = null,
      maxContext = 100,
      truncateHistory = false,
      trimPrompts = true,
    )
    assertTrue("Expected compaction above promptLimit(100)=75", result.compacted)
    assertTrue(result.strategies.contains("trimmed"))
    assertTrue("System prefix must survive trimming: ${result.prompt}", result.prompt.startsWith("System: KEEP_THIS_SYSTEM_PREFIX"))
    assertTrue("Most recent tail must survive trimming: ${result.prompt}", result.prompt.endsWith("TAIL_MARKER"))
    assertTrue(result.prompt.length <= PromptCompactor.promptLimit(100) * 4)
  }

  @Test
  fun trimmedRespectsRemainingSchemaInjectionBudget() {
    val compaction = PromptCompactor.CompactionResult(prompt = "p", compacted = false, strategies = emptyList())
    // maxContext = 4096 -> promptLimit = 3072 tokens -> 12288 chars; reservedChars = 12000 -> 288 chars left.
    val rawInput = "X".repeat(400) + "END"
    val trimmed = compaction.trimmed(rawInput, maxContext = 4096, reservedChars = 12000, trimPrompts = true)
    assertEquals(288, trimmed.length)
    assertTrue(trimmed.endsWith("END"))
    // When trimPrompts is false, input is untouched.
    assertEquals(rawInput, compaction.trimmed(rawInput, maxContext = 4096, reservedChars = 12000, trimPrompts = false))
  }

  @Test
  fun trimmingDoesNotCutTheUserMessageToAFewCharacters() {
    val message = "Turn on the kitchen light"
    val compaction = PromptCompactor.CompactionResult(prompt = "p", compacted = false, strategies = emptyList())
    // Long tools leave 5 characters or none.
    for (reservedChars in listOf(12283, 12300)) {
      assertEquals(message, compaction.trimmed(message, maxContext = 4096, reservedChars = reservedChars, trimPrompts = true))
    }

    // The same with the system prompt in the text: 300 chars, and the system prompt leaves 10.
    val result = PromptCompactor.compactChatPrompt(
      messages = listOf(ChatMessage("system", ChatContent("s".repeat(280))), ChatMessage("user", ChatContent(message))),
      tools = null,
      toolChoice = null,
      chatTemplate = null,
      maxContext = 100,
      truncateHistory = false,
      trimPrompts = true,
    )
    assertTrue(result.prompt, result.prompt.endsWith("User: $message"))
    assertTrue(result.prompt.length <= PromptCompactor.promptLimit(100) * 4)
  }
}
