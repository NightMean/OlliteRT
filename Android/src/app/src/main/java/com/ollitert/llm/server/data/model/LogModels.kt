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

package com.ollitert.llm.server.data.model

import android.os.SystemClock
import androidx.compose.runtime.Immutable
import com.ollitert.llm.server.common.ErrorCategory

enum class LogLevel { DEBUG, INFO, WARNING, ERROR }

/** Category for EVENT-type log entries — drives the icon shown in the Logs tab. */
enum class EventCategory { GENERAL, MODEL, SETTINGS, SERVER, PROMPT, UPDATE }

/**
 * Specific error types, assigned at catch sites. Each maps to exactly one recovery suggestion.
 * Only add entries here when you can verify the exact error condition from the code.
 */
enum class ErrorKind(val category: ErrorCategory) {
  CONTEXT_OVERFLOW(ErrorCategory.INFERENCE),
  TIMEOUT(ErrorCategory.INFERENCE),
  THERMAL(ErrorCategory.SYSTEM),
  MODEL_NOT_FOUND(ErrorCategory.MODEL_LOAD),
  MODEL_FILES_MISSING(ErrorCategory.MODEL_LOAD),
  PORT_BIND_FAILURE(ErrorCategory.NETWORK),
  MODEL_INSTANCE_NULL(ErrorCategory.INFERENCE),
  IMAGE_DECODE_FAILED(ErrorCategory.INFERENCE),
  CHAT_TEMPLATE_FAILED(ErrorCategory.INFERENCE),
  OOM(ErrorCategory.SYSTEM),

  /** Errors from LiteRT SDK where we don't know the exact string. */
  UNKNOWN_LITERT(ErrorCategory.INFERENCE),

  /** Catch-all for unrecognized errors. */
  UNKNOWN(ErrorCategory.SYSTEM);

  /** The server works correctly, and the same request would fail again. */
  val isCausedByRequest: Boolean get() = this == CONTEXT_OVERFLOW || this == CHAT_TEMPLATE_FAILED
}

const val EMBEDDINGS_PATH = "/v1/embeddings"
const val SPEECH_PATH = "/v1/audio/speech"
const val VOICES_PATH = "/v1/audio/voices"
const val TRANSCRIPTIONS_PATH = "/v1/audio/transcriptions"

/** The answer can come from a model next to the main one. */
private val PATHS_WITH_OWN_MODEL = setOf(EMBEDDINGS_PATH, SPEECH_PATH, VOICES_PATH, TRANSCRIPTIONS_PATH)

/** Who stopped a request that was still running. */
enum class CancelSource {
  /** A stop in the Logs screen. */
  USER,

  /** A server stop, a reload or a model switch. */
  SERVER,
}

/**
 * A single API request/response pair displayed in the Logs screen and persisted in Room.
 */
@Immutable
data class RequestLogEntry(
  val id: String,
  val timestamp: Long = System.currentTimeMillis(),
  /** The creation on [SystemClock.elapsedRealtime], for running timers. 0 for an entry from the database. */
  val createdAtElapsedMs: Long = SystemClock.elapsedRealtime(),
  val method: String,
  val path: String,
  val requestBody: String? = null,
  /** Original request body size in chars before base64 compaction. 0 = no compaction applied. */
  val originalRequestBodySize: Int = 0,
  val responseBody: String? = null,
  /** Original response body size in chars before the vectors were shortened. 0 = stored in full. */
  val originalResponseBodySize: Int = 0,
  val statusCode: Int = 200,
  val tokens: Long = 0,
  val latencyMs: Long = 0,
  val isStreaming: Boolean = false,
  val modelName: String? = null,
  val clientIp: String? = null,
  val level: LogLevel = LogLevel.INFO,
  val isPending: Boolean = false,
  val isGenerating: Boolean = false,
  val isThinking: Boolean = false,
  val isCompacted: Boolean = false,
  val compactionDetails: String? = null,
  val compactedPrompt: String? = null,
  val isCancelled: Boolean = false,
  /** True when the user tapped "Stop" in the Logs screen (vs client disconnect). */
  val cancelledByUser: Boolean = false,
  val partialText: String? = null,
  val eventCategory: EventCategory = EventCategory.GENERAL,
  /** Estimated input token count (~charLen/4), or exact count if extracted from LiteRT error. */
  val inputTokenEstimate: Long = 0,
  /** Model's max context window in tokens. 0 if unknown. */
  val maxContextTokens: Long = 0,
  /** True when [inputTokenEstimate] was extracted from a LiteRT error (exact count, not estimate). */
  val isExactTokenCount: Boolean = false,
  /** Client-supplied sampler params that were ignored due to the "Ignore Client Sampler" setting. */
  val ignoredClientParams: String? = null,
  /** True when the response contains tool calls (finish_reason = "tool_calls"). */
  val hasToolCalls: Boolean = false,
  /** Classified error type, set when inference fails. Null for successful requests. */
  val errorKind: ErrorKind? = null,
  /** The error without text of the client or of a library, for the diagnostic log. Not in the database. */
  val loggableError: String? = null,
  // ── Per-request performance metrics ──
  // Computed at inference completion and stored per-entry for the Logs info popup.
  /** Time to first token in ms (0 if unavailable, e.g. non-streaming without TTFB tracking). */
  val ttfbMs: Long = 0,
  /** Decode speed in tokens/sec for this request's generation phase. */
  val decodeSpeed: Double = 0.0,
  /** Prefill speed in tokens/sec (input tokens / TTFB). */
  val prefillSpeed: Double = 0.0,
  /** Inter-token latency in ms (average time between consecutive output tokens). */
  val itlMs: Double = 0.0,
)

val RequestLogEntry.isEmbeddingRequest: Boolean get() = path.substringBefore('?') == EMBEDDINGS_PATH

internal val RequestLogEntry.isSpeechRequest: Boolean get() = path.substringBefore('?') == SPEECH_PATH

/** Whether the handler of the request sets [RequestLogEntry.modelName]. */
internal val RequestLogEntry.hasOwnModel: Boolean get() = hasOwnModel(path)

/**
 * The model for the log of a new request to [path]. Null if its handler sets the model later.
 * Otherwise a request that is refused before that would show a model that never got it.
 */
internal fun modelNameAtStart(path: String, mainModelName: String?): String? = mainModelName.takeUnless { hasOwnModel(path) }

private fun hasOwnModel(path: String): Boolean = path.substringBefore('?') in PATHS_WITH_OWN_MODEL
