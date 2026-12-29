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

import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*
import com.ollitert.llm.server.service.http.*

/**
 * Progressive prompt compaction to handle context window overflow.
 *
 * When a prompt exceeds the model's max context tokens, strategies are applied
 * in order until the prompt fits:
 * 1. Conversation history truncation — keep system/developer messages + last N non-system messages
 * 2. Prompt trimming — hard-trim the string, keeping the tail (most recent content)
 *
 * Each strategy is gated by its own setting toggle:
 * - "Truncate Conversation History" gates history truncation
 * - "Trim Prompt" gates hard-trimming
 */
object PromptCompactor {

  /**
   * About 50 tokens, or two sentences. The model cannot understand a shorter rest of a message,
   * so it would answer a question that the user did not ask.
   */
  private const val MIN_TRIMMED_CHARS = 200

  /**
   * Result of a compaction attempt.
   * @param prompt The (possibly compacted) prompt string ready for inference.
   * @param compacted Whether any compaction strategy was applied.
   * @param strategies Short tags for strategies applied, e.g. ["truncated:-4 msgs", "trimmed"].
   */
  data class CompactionResult(
    val prompt: String,
    val compacted: Boolean,
    val strategies: List<String>,
    /** The messages that [prompt] contains. Empty for a raw prompt. */
    val messages: List<ChatMessage> = emptyList(),
    /** How many characters the trimming removed from the start. */
    val trimmedChars: Int = 0,
  ) {
    /**
     * Trims [input] (the text sent directly to the runtime under schema injection) to fit the
     * available character budget after subtracting [reservedChars] (system instruction, tool
     * schemas, and initial conversation messages sent separately to the runtime).
     * If these leave less than [MIN_TRIMMED_CHARS], the text stays complete, and the runtime
     * reports that the request is too long.
     */
    fun trimmed(input: String, maxContext: Int?, reservedChars: Int, trimPrompts: Boolean): String {
      if (maxContext == null || !trimPrompts) return input
      val availableChars = promptLimit(maxContext) * 4 - reservedChars
      return if (input.length <= availableChars || availableChars < MIN_TRIMMED_CHARS) {
        input
      } else {
        input.takeLast(availableChars).withoutHalfCharacter()
      }
    }

    /** The result for the logs, token counts and images after [trimmed] made [sentInput] from [input]. */
    fun withTrimmedInput(input: String, sentInput: String): CompactionResult {
      val removedChars = input.length - sentInput.length
      if (removedChars == 0) return this
      return copy(
        // The prompt ends with the input. Tool results have other labels there, but about the same length.
        prompt = prompt.dropLast(input.length) + sentInput,
        compacted = true,
        strategies = strategies + "trimmed",
        trimmedChars = removedChars,
      )
    }

    /**
     * Trimming also removes the marks that show where the first images belong. Without this,
     * the runtime would put the oldest images at the marks of the newest ones.
     * [sentText] is the text for the runtime. It has no tool definitions if the runtime adds them.
     */
    fun remainingImages(images: List<ByteArray>, sentText: String = prompt): List<ByteArray> {
      if (trimmedChars == 0) return images
      val marks = sentText.split(PromptBuilder.IMAGE_PLACEHOLDER).size - 1
      return when {
        marks == 0 -> emptyList()
        marks < images.size -> images.takeLast(marks)
        else -> images
      }
    }
  }

  /** An emoji has two chars. The second one alone is not valid text. */
  private fun String.withoutHalfCharacter(): String = if (firstOrNull()?.isLowSurrogate() == true) drop(1) else this

  /** A prompt that fills the context leaves no tokens for the answer, so 1/4 stays free. */
  internal fun promptLimit(maxContext: Int): Int = maxContext - maxContext / 4

  private fun ChatMessage.hasMedia(): Boolean = content.parts.any { it.type == "image_url" || it.type == "input_audio" }

  private fun ChatMessage.hasText(): Boolean = content.parts.isEmpty() || content.parts.any { it.type == "text" && !it.text.isNullOrBlank() }

  /** The number of last messages that belong together. A tool result needs the call before it. */
  private fun lastTurnSize(messages: List<ChatMessage>): Int {
    var first = messages.lastIndex
    // Some clients end with the start of the answer. Without its question, it has no meaning.
    if (first > 0 && messages[first].role == "assistant") first--
    if (first > 0 && messages[first].role != "tool" && messages[first - 1].role == "tool") first--
    while (first > 0 && messages[first].role == "tool") first--
    fun followsUserMessage() = first > 0 && messages[first].role == "user" && messages[first - 1].role == "user"
    // Some clients send the image or audio, its question, and an instruction in separate messages.
    // Only one step, because in a group chat, media further back can belong to other people.
    if (followsUserMessage() && first > 1 && messages[first - 2].role == "user" && messages[first - 2].hasMedia()) first--
    // The image or audio can be directly after or before the question.
    while (followsUserMessage() && (!messages[first].hasText() || messages[first - 1].hasMedia())) first--
    return messages.size - first
  }

  /**
   * Progressive compaction for requests with messages.
   *
   * @param messages Original message list from the client.
   * @param tools Tool definitions (null or empty if no tools).
   * @param toolChoice Resolved tool_choice string.
   * @param chatTemplate Optional per-model chat template.
   * @param maxContext Max context tokens for the model (null = unknown, skip compaction).
   * @param truncateHistory Whether "Truncate Conversation History" is enabled.
   * @param trimPrompts Whether "Trim Prompt" is enabled.
   * @param interleaveImagePlaceholders When true, inserts image placeholder tokens between messages.
   * @param reservedChars Length of the system prompt, which the runtime gets separately.
   */
  fun compactChatPrompt(
    messages: List<ChatMessage>,
    tools: List<ToolSpec>?,
    toolChoice: String?,
    chatTemplate: String?,
    maxContext: Int?,
    truncateHistory: Boolean,
    trimPrompts: Boolean,
    interleaveImagePlaceholders: Boolean = false,
    reservedChars: Int = 0,
  ): CompactionResult {
    fun fits(prompt: String) =
      maxContext == null || estimateTokensByLength(prompt.length + reservedChars) <= promptLimit(maxContext)

    val hasTools = !tools.isNullOrEmpty() && toolChoice != "none"

    // Build the full (uncompacted) prompt
    val fullPrompt = if (hasTools) {
      PromptBuilder.buildToolAwarePrompt(messages, tools, toolChoice, chatTemplate, interleaveImagePlaceholders = interleaveImagePlaceholders)
    } else {
      PromptBuilder.buildChatPrompt(messages, chatTemplate, interleaveImagePlaceholders)
    }

    // If no context limit is known, or prompt fits within the generation headroom budget, return as-is.
    if (maxContext == null || fits(fullPrompt)) {
      return CompactionResult(fullPrompt, false, emptyList(), messages)
    }

    // No compaction toggle is enabled — return the oversized prompt and let inference error
    if (!truncateHistory && !trimPrompts) {
      return CompactionResult(fullPrompt, false, emptyList(), messages)
    }

    val strategies = mutableListOf<String>()
    var currentMessages = messages
    // Prompt for the fully-truncated "system + last 1 non-system message" list,
    // set once strategy 1 exhausts the search without fitting. Reused by the
    // trim/best-effort paths instead of rebuilding the identical string.
    var tailPrompt: String? = null

    /** Single place choosing the builder so all compaction variants stay consistent. */
    fun buildPrompt(msgs: List<ChatMessage>): String =
      if (hasTools) {
        PromptBuilder.buildToolAwarePrompt(msgs, tools, toolChoice, chatTemplate, interleaveImagePlaceholders = interleaveImagePlaceholders)
      } else {
        PromptBuilder.buildChatPrompt(msgs, chatTemplate, interleaveImagePlaceholders)
      }

    // --- Strategy 1: Conversation history truncation ---
    // Keep system/developer messages at their original positions + last N non-system messages
    if (truncateHistory) {
      val systemMsgs = messages.filter { it.role == "system" || it.role == "developer" }
      val nonSystemMsgs = messages.filter { it.role != "system" && it.role != "developer" }

      if (nonSystemMsgs.size > 1) {
        val minKeep = lastTurnSize(nonSystemMsgs)
        fun keepLast(count: Int): List<ChatMessage> =
          systemMsgs + nonSystemMsgs.takeLast(count).dropWhile { it.role == "tool" }
        // Binary search for the largest keep-count whose prompt fits — the
        // "fits" predicate is monotone in keep (fewer kept messages can only
        // shorten the prompt), so this finds the same point as a descending
        // linear scan while building O(log n) candidates instead of O(n).
        // The naive version rebuilt every candidate from scratch each step:
        // O(messages²) total string building on oversized prompts.
        var fitKeep = -1
        var fitCandidate: String? = null
        var lo = minKeep
        var hi = nonSystemMsgs.size - 1
        while (lo <= hi) {
          val mid = (lo + hi) / 2
          val candidate = buildPrompt(keepLast(mid))
          if (fits(candidate)) {
            fitKeep = mid
            fitCandidate = candidate
            lo = mid + 1
          } else {
            hi = mid - 1
          }
        }
        if (fitKeep > 0) {
          val kept = keepLast(fitKeep)
          strategies.add("truncated:-${messages.size - kept.size} msgs")
          return CompactionResult(fitCandidate!!, true, strategies, kept)
        }
        // Even the last turn alone didn't fit — continue with truncated list
        currentMessages = keepLast(minKeep)
        tailPrompt = buildPrompt(currentMessages)
        val removed = messages.size - currentMessages.size
        if (removed > 0) strategies.add("truncated:-$removed msgs")
      }
    }

    // --- Strategy 2: Prompt trimming ---
    if (trimPrompts) {
      // If strategy 1 ran, currentMessages changed and its prompt is tailPrompt;
      // otherwise nothing changed and the already-built fullPrompt is still exact.
      val currentPrompt = tailPrompt ?: fullPrompt
      val maxChars = (promptLimit(maxContext) * 4 - reservedChars).coerceAtLeast(1)
      // The runtime then reports that the request is too long, as in [CompactionResult.trimmed].
      val hasRoom = reservedChars == 0 || maxChars >= MIN_TRIMMED_CHARS

      if (hasRoom && !fits(currentPrompt)) {
        val prefixMsgs = currentMessages.takeWhile { it.role == "system" || it.role == "developer" }
        val conversationMsgs = currentMessages.drop(prefixMsgs.size)
        val trimmed = if ((hasTools || prefixMsgs.isNotEmpty()) && conversationMsgs.isNotEmpty()) {
          // Preserve leading tool definitions and system/developer prompts when they leave
          // room for conversation content; only trim the conversation tail.
          val sentinel = "\u0000OLLITERT_SPLIT\u0000"
          val sentinelFormatted = PromptBuilder.formatMessage("user", sentinel, chatTemplate)
          val exactPrefix = buildPrompt(prefixMsgs + ChatMessage("user", ChatContent(sentinel)))
            .removeSuffix(sentinelFormatted)
          val availableForTail = maxChars - exactPrefix.length
          if (exactPrefix.isNotEmpty() && currentPrompt.startsWith(exactPrefix) && availableForTail >= MIN_TRIMMED_CHARS) {
            val tailSection = currentPrompt.substring(exactPrefix.length)
            exactPrefix + tailSection.takeLast(availableForTail).withoutHalfCharacter()
          } else {
            currentPrompt.takeLast(maxChars).withoutHalfCharacter()
          }
        } else {
          currentPrompt.takeLast(maxChars).withoutHalfCharacter()
        }
        strategies.add("trimmed")
        return CompactionResult(trimmed, true, strategies, currentMessages, currentPrompt.length - trimmed.length)
      }
      return CompactionResult(currentPrompt, strategies.isNotEmpty(), strategies, currentMessages)
    }

    // Compaction strategies exhausted or not enabled — return best effort
    val bestPrompt = tailPrompt ?: fullPrompt
    return CompactionResult(bestPrompt, strategies.isNotEmpty(), strategies, currentMessages)
  }

  /**
   * Compaction for raw prompt strings (/v1/completions, /generate).
   * Only prompt trimming is possible — there's no message structure to truncate.
   *
   * @param prompt The raw prompt string.
   * @param maxContext Max context tokens for the model.
   * @param trimPrompts Whether "Trim Prompt" is enabled.
   * @param reservedChars Length of the system prompt, which the runtime gets separately.
   */
  fun compactRawPrompt(
    prompt: String,
    maxContext: Int?,
    trimPrompts: Boolean,
    reservedChars: Int = 0,
  ): CompactionResult {
    if (maxContext == null || !trimPrompts || estimateTokensByLength(prompt.length + reservedChars) <= promptLimit(maxContext)) {
      return CompactionResult(prompt, false, emptyList())
    }
    val availableChars = promptLimit(maxContext) * 4 - reservedChars
    if (reservedChars > 0 && availableChars < MIN_TRIMMED_CHARS) return CompactionResult(prompt, false, emptyList())
    val trimmed = prompt.takeLast(availableChars).withoutHalfCharacter()
    return CompactionResult(trimmed, true, listOf("trimmed"))
  }
}
