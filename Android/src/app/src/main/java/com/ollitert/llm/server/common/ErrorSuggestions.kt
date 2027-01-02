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

package com.ollitert.llm.server.common

import android.content.Context
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.prefs.ServerPrefs

/**
 * Maps [ErrorKind] values to actionable recovery suggestions for the user.
 *
 * Suggestions are displayed as supplementary text below the original error message —
 * they never replace or modify the raw error string.
 *
 * For API responses, the suggestion is a separate `"suggestion"` JSON field inside the
 * `"error"` object so clients can distinguish the original message from the guidance.
 */
object ErrorSuggestions {
  private val TOKEN_LIMIT_REGEX = Regex("\\d+\\s*>=\\s*\\d+")

  /**
   * Returns an actionable suggestion for the given error kind, or null if
   * no suggestion is appropriate (e.g. for unknown LiteRT errors where
   * we can't confidently recommend a fix).
   *
   * @param truncateHistory Whether "Truncate Conversation History" is on.
   * @param trimPrompts Whether "Trim Prompt" is on. It is the last resort, so no other setting there helps.
   */
  internal fun suggestionResId(
    kind: ErrorKind,
    truncateHistory: Boolean = false,
    trimPrompts: Boolean = false,
  ): Int? = when (kind) {
    ErrorKind.CONTEXT_OVERFLOW -> when {
      trimPrompts -> R.string.suggestion_context_overflow_trimmed
      truncateHistory -> R.string.suggestion_context_overflow_truncated
      else -> R.string.suggestion_context_overflow
    }
    ErrorKind.TIMEOUT -> R.string.suggestion_timeout
    ErrorKind.THERMAL -> null
    ErrorKind.MODEL_NOT_FOUND -> R.string.suggestion_model_not_found
    ErrorKind.MODEL_FILES_MISSING -> R.string.suggestion_model_files_missing
    ErrorKind.PORT_BIND_FAILURE -> R.string.suggestion_port_bind_failure
    ErrorKind.MODEL_INSTANCE_NULL -> R.string.suggestion_model_instance_null
    ErrorKind.IMAGE_DECODE_FAILED -> R.string.suggestion_image_decode_failed
    ErrorKind.CHAT_TEMPLATE_FAILED -> R.string.suggestion_chat_template_failed
    ErrorKind.OOM -> R.string.suggestion_oom
    ErrorKind.UNKNOWN_LITERT -> null
    ErrorKind.UNKNOWN -> null
  }

  fun suggest(kind: ErrorKind, context: Context): String? =
    suggestionResId(
      kind,
      truncateHistory = ServerPrefs.isAutoTruncateHistory(context),
      trimPrompts = ServerPrefs.isAutoTrimPrompts(context),
    )?.let { context.getString(it) }

  /**
   * Fallback: attempt to classify an opaque error string from LiteRT's onError callback.
   * Only matches patterns verified in the codebase (e.g. extractActualTokenCounts regex).
   * Returns [ErrorKind.UNKNOWN_LITERT] for unrecognized LiteRT errors.
   */
  fun classifyFromString(error: String): ErrorKind {
    if (error.isBlank()) return ErrorKind.UNKNOWN_LITERT
    val lower = error.lowercase()
    return when {
      // Timeout — app-generated string "timeout" (InferenceGateway.kt). Before the context
      // check, because "DEADLINE_EXCEEDED" contains "exceed".
      lower.contains("timeout") || lower.contains("deadline") ->
        ErrorKind.TIMEOUT
      // OOM — JVM error class name in the string
      lower.contains("outofmemoryerror") || lower.contains("out of memory") ->
        ErrorKind.OOM
      // Context overflow — verified: LiteRT produces "N >= M" format
      // (also parsed by extractActualTokenCounts in InferenceMetricsCollector.kt)
      TOKEN_LIMIT_REGEX.containsMatchIn(lower) || lower.contains("too long") || lower.contains("too many tokens") ||
        // Other limits are "exceeded" too, and those are not the fault of the request.
        (lower.contains("exceed") && (lower.contains("token") || lower.contains("context"))) ->
        ErrorKind.CONTEXT_OVERFLOW
      // Model instance null — app-generated (ServerLlmModelHelper.kt)
      lower.contains("not initialized") ->
        ErrorKind.MODEL_INSTANCE_NULL
      else -> ErrorKind.UNKNOWN_LITERT
    }
  }

  /**
   * Maps [ErrorKind] to an OpenAI-compatible error type string.
   * Used in JSON error responses for API clients.
   */
  fun openAiErrorType(kind: ErrorKind?): String = when (kind) {
    ErrorKind.CONTEXT_OVERFLOW -> "invalid_request_error"
    ErrorKind.IMAGE_DECODE_FAILED, ErrorKind.CHAT_TEMPLATE_FAILED -> "invalid_request_error"
    ErrorKind.MODEL_NOT_FOUND -> "not_found_error"
    else -> "server_error"
  }

  /** The error type for an error without an [ErrorKind]. Clients compare it, so it never depends on the message. */
  fun openAiErrorType(statusCode: Int): String = when (statusCode) {
    401 -> "authentication_error"
    403 -> "permission_error"
    404 -> "not_found_error"
    in 400..499 -> "invalid_request_error"
    else -> "server_error"
  }

  /**
   * Maps [ErrorKind] to an OpenAI-compatible error code string, or null.
   * Only context overflow has a specific code that clients (LiteLLM, Open WebUI) check.
   */
  fun openAiErrorCode(kind: ErrorKind?): String? = when (kind) {
    ErrorKind.CONTEXT_OVERFLOW -> "context_length_exceeded"
    else -> null
  }
}
