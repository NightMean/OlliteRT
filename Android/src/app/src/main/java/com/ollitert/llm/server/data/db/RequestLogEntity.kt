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

package com.ollitert.llm.server.data.db
import com.ollitert.llm.server.data.model.maxContextTokens

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.diagnostics.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TAG = "OlliteRT.LogEntity"
private const val MAX_DIAGNOSTIC_ID_CHARS = 80
private val DIAGNOSTIC_CONTROL_CHARS = Regex("[\\p{Cc}\\p{Cf}]")

/** Entry ids are useful correlation keys, but must stay bounded and single-line. */
private fun diagnosticEntryId(id: String): String =
  DIAGNOSTIC_CONTROL_CHARS.replace(id, "?").take(MAX_DIAGNOSTIC_ID_CHARS)

/**
 * Room entity for persisted request logs.
 *
 * Uses a **hybrid schema**: frequently-queried fields are indexed columns (for filtering/sorting),
 * while everything else is stored in a single JSON [extras] column. This means adding new fields
 * to [RequestLogEntry] only requires updating [ExtrasJson] — no Room migration needed.
 */
@Entity(
  tableName = "request_logs",
  indices = [
    Index("timestamp"),
    Index("level"),
    Index("modelName"),
  ],
)
data class RequestLogEntity(
  @PrimaryKey val id: String,

  // --- Indexed / queryable columns ---
  val timestamp: Long,
  val method: String,
  val path: String,
  val statusCode: Int,
  val level: String, // LogLevel enum name
  @ColumnInfo(defaultValue = "") val modelName: String?,
  val eventCategory: String, // EventCategory enum name
  val latencyMs: Long,
  val isStreaming: Boolean,
  val inputTokenEstimate: Long,
  val maxContextTokens: Long,

  // --- JSON blob for everything else (flexible, no migration for new fields) ---
  val extras: String,
) {

  @Serializable
  data class ExtrasJson(
    val requestBody: String? = null,
    val originalRequestBodySize: Int = 0,
    val responseBody: String? = null,
    val originalResponseBodySize: Int = 0,
    val tokens: Long = 0,
    val clientIp: String? = null,
    val isPending: Boolean = false,
    val isGenerating: Boolean = false,
    val isThinking: Boolean = false,
    val isCompacted: Boolean = false,
    val compactionDetails: String? = null,
    val compactedPrompt: String? = null,
    val isCancelled: Boolean = false,
    val cancelledByUser: Boolean = false,
    val partialText: String? = null,
    val isExactTokenCount: Boolean = false,
    val ignoredClientParams: String? = null,
    val hasToolCalls: Boolean = false,
    val errorKind: String? = null,
    // Per-request performance metrics
    val ttfbMs: Long = 0,
    val decodeSpeed: Double = 0.0,
    val prefillSpeed: Double = 0.0,
    val itlMs: Double = 0.0,
  )

  /** Convert back to the in-memory [RequestLogEntry]. */
  fun toEntry(): RequestLogEntry {
    // Corrupted extras must degrade loudly, not silently: a swallowed parse
    // failure here permanently erases the request/response bodies with no
    // trace. Log once per affected row (bounded by row count) and keep the
    // identity columns intact so the entry still appears in the list.
    val safeEntryId = diagnosticEntryId(id)
    val ext = try {
      json.decodeFromString<ExtrasJson>(extras)
    } catch (e: Exception) {
      // Serialization exception messages often echo the malformed JSON. Log
      // only allowlisted metadata so request/response bodies and credentials
      // can never escape through the diagnostic path.
      Log.w(
        TAG,
        "Corrupt extras JSON for log entry $safeEntryId " +
          "(${extras.length} chars; ${e::class.java.simpleName}) — dropping bodies",
      )
      ExtrasJson()
    }
    fun <T : Enum<T>> parseEnum(name: String, values: Array<T>, fallback: T): T =
      values.firstOrNull { it.name == name } ?: run {
        // The raw persisted value is external data and may contain secrets or
        // log-injection characters. Its length is sufficient to diagnose a
        // corrupt/forward-version row without persisting its content.
        Log.w(
          TAG,
          "Unknown ${fallback::class.java.simpleName} value (${name.length} chars) " +
            "in log entry $safeEntryId — using ${fallback.name}",
        )
        fallback
      }
    return RequestLogEntry(
      id = id,
      timestamp = timestamp,
      createdAtElapsedMs = 0L,
      method = method,
      path = path,
      requestBody = ext.requestBody,
      originalRequestBodySize = ext.originalRequestBodySize,
      responseBody = ext.responseBody,
      originalResponseBodySize = ext.originalResponseBodySize,
      statusCode = statusCode,
      tokens = ext.tokens,
      latencyMs = latencyMs,
      isStreaming = isStreaming,
      modelName = modelName,
      clientIp = ext.clientIp,
      level = parseEnum(level, LogLevel.values(), LogLevel.INFO),
      isPending = ext.isPending,
      isGenerating = ext.isGenerating,
      isThinking = ext.isThinking,
      isCompacted = ext.isCompacted,
      compactionDetails = ext.compactionDetails,
      compactedPrompt = ext.compactedPrompt,
      isCancelled = ext.isCancelled,
      cancelledByUser = ext.cancelledByUser,
      partialText = ext.partialText,
      eventCategory = parseEnum(eventCategory, EventCategory.values(), EventCategory.GENERAL),
      inputTokenEstimate = inputTokenEstimate,
      maxContextTokens = maxContextTokens,
      isExactTokenCount = ext.isExactTokenCount,
      ignoredClientParams = ext.ignoredClientParams,
      hasToolCalls = ext.hasToolCalls,
      errorKind = ext.errorKind?.let { kind ->
        try {
          ErrorKind.valueOf(kind)
        } catch (_: Exception) {
          Log.w(
            TAG,
            "Unknown ErrorKind value (${kind.length} chars) in log entry $safeEntryId — clearing",
          )
          null
        }
      },
      ttfbMs = ext.ttfbMs,
      decodeSpeed = ext.decodeSpeed,
      prefillSpeed = ext.prefillSpeed,
      itlMs = ext.itlMs,
    )
  }

  companion object {
    private val json = Json { ignoreUnknownKeys = true }

    /** Android reads a row through a 2 MB window. A larger row cannot be read at all. */
    internal const val MAX_READABLE_EXTRAS_BYTES = 1_900_000

    // A character needs at most 3 bytes in UTF-8, so this is always below the limit above.
    private const val MAX_EXTRAS_CHARS = 600_000
    private const val MAX_SHORTENED_TEXT_CHARS = 60_000

    /** Shortens the large texts when the row would be too large to read again. */
    private fun encodeExtras(ext: ExtrasJson): String {
      val full = json.encodeToString(ext)
      if (full.length <= MAX_EXTRAS_CHARS) return full
      return json.encodeToString(
        ext.copy(
          requestBody = shorten(ext.requestBody),
          responseBody = shorten(ext.responseBody),
          compactedPrompt = shorten(ext.compactedPrompt),
          partialText = shorten(ext.partialText),
        ),
      )
    }

    private fun shorten(text: String?): String? =
      if (text == null || text.length <= MAX_SHORTENED_TEXT_CHARS) {
        text
      } else {
        text.take(MAX_SHORTENED_TEXT_CHARS) + "… [truncated, ${text.length} characters in total]"
      }

    /** Convert an in-memory [RequestLogEntry] to a persistable entity. */
    fun fromEntry(entry: RequestLogEntry): RequestLogEntity {
      val ext = ExtrasJson(
        requestBody = entry.requestBody,
        originalRequestBodySize = entry.originalRequestBodySize,
        responseBody = entry.responseBody,
        originalResponseBodySize = entry.originalResponseBodySize,
        tokens = entry.tokens,
        clientIp = entry.clientIp,
        isPending = entry.isPending,
        isGenerating = entry.isGenerating,
        isThinking = entry.isThinking,
        isCompacted = entry.isCompacted,
        compactionDetails = entry.compactionDetails,
        compactedPrompt = entry.compactedPrompt,
        isCancelled = entry.isCancelled,
        cancelledByUser = entry.cancelledByUser,
        partialText = entry.partialText,
        isExactTokenCount = entry.isExactTokenCount,
        ignoredClientParams = entry.ignoredClientParams,
        hasToolCalls = entry.hasToolCalls,
        errorKind = entry.errorKind?.name,
        ttfbMs = entry.ttfbMs,
        decodeSpeed = entry.decodeSpeed,
        prefillSpeed = entry.prefillSpeed,
        itlMs = entry.itlMs,
      )
      return RequestLogEntity(
        id = entry.id,
        timestamp = entry.timestamp,
        method = entry.method,
        path = entry.path,
        statusCode = entry.statusCode,
        level = entry.level.name,
        modelName = entry.modelName,
        eventCategory = entry.eventCategory.name,
        latencyMs = entry.latencyMs,
        isStreaming = entry.isStreaming,
        inputTokenEstimate = entry.inputTokenEstimate,
        maxContextTokens = entry.maxContextTokens,
        extras = encodeExtras(ext),
      )
    }
  }
}
