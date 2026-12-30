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
package com.ollitert.llm.server.ui.server.logs

import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.model.isEmbeddingRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.math.roundToLong

/** One card in the Logs screen. */
internal sealed interface LogListItem {
  val key: String

  data class Single(val entry: RequestLogEntry) : LogListItem {
    override val key: String get() = entry.id
  }

  /** At least two embedding requests in a row from one client, the newest first. */
  data class EmbeddingGroup(override val key: String, val entries: List<RequestLogEntry>) : LogListItem
}

/**
 * Puts embedding requests in a row into one card, because indexing documents sends hundreds of them.
 *
 * It keeps the last result, so that a group has the same key when the log drops its oldest request.
 * With a new key, an open card would close on each request once the log is full.
 */
internal class LogListGrouper {
  private var lastKeys: Map<String, String> = emptyMap()

  fun group(entries: List<RequestLogEntry>): List<LogListItem> {
    val runs = mutableListOf<MutableList<RequestLogEntry>>()
    for (entry in entries) {
      val run = runs.lastOrNull()
      if (run != null && entry.canBeGrouped() && run.first().canBeGrouped() && entry.belongsTo(run)) {
        run += entry
      } else {
        runs += mutableListOf(entry)
      }
    }

    // A request that fails splits a group, and only one part can keep the key. From the oldest part,
    // because the key of a new group comes from its oldest request.
    val usedKeys = mutableSetOf<String>()
    val items = runs.asReversed().map { run ->
      if (run.size == 1) {
        LogListItem.Single(run.single())
      } else {
        val oldestId = run.last().id
        val key = lastKeys[oldestId]?.takeIf { it !in usedKeys } ?: "$GROUP_KEY_PREFIX$oldestId"
        usedKeys += key
        LogListItem.EmbeddingGroup(key, run)
      }
    }.asReversed()
    lastKeys = buildMap {
      for (item in items) if (item is LogListItem.EmbeddingGroup) item.entries.forEach { put(it.id, item.key) }
    }
    return items
  }

  private companion object {
    const val GROUP_KEY_PREFIX = "group:"
  }
}

/**
 * A request that failed, was stopped, or has a warning keeps its own card, so that nobody misses it.
 * A running request belongs to the group. Otherwise a card would appear and go with each request.
 */
private fun RequestLogEntry.canBeGrouped(): Boolean =
  isEmbeddingRequest && method == "POST" && !isCancelled && errorKind == null &&
    (level == LogLevel.INFO || level == LogLevel.DEBUG) &&
    (isPending || statusCode in 200..299)

private fun RequestLogEntry.belongsTo(run: List<RequestLogEntry>): Boolean {
  if (clientIp != run.first().clientIp) return false
  // The model of a running request is final only when it ends.
  val model = run.firstOrNull { !it.isPending }?.modelName
  return isPending || model == null || modelName == model
}

internal data class EmbeddingGroupSummary(
  val requests: Int,
  /** From the start of the first request to the end of the last one, at least 1. */
  val seconds: Long,
  val isRunning: Boolean,
  /** Null while no request has ended. */
  val averageMs: Long?,
  val tokens: Long,
  val isExactTokenCount: Boolean,
)

internal fun summarizeEmbeddingGroup(entries: List<RequestLogEntry>): EmbeddingGroupSummary {
  val finished = entries.filter { !it.isPending }
  // The clock of the phone can change, so the order of the list does not give the first and the last.
  val start = entries.minOf { it.timestamp }
  val end = entries.maxOf { it.timestamp + it.latencyMs }
  val counted = finished.filter { it.inputTokenEstimate > 0 }
  return EmbeddingGroupSummary(
    requests = entries.size,
    seconds = ((end - start + 500) / 1_000).coerceAtLeast(1),
    isRunning = finished.size < entries.size,
    averageMs = finished.takeIf { it.isNotEmpty() }?.map { it.latencyMs }?.average()?.roundToLong(),
    tokens = counted.sumOf { it.inputTokenEstimate },
    isExactTokenCount = counted.all { it.isExactTokenCount },
  )
}

/**
 * The input of an embeddings request, for one line in the list of a group.
 * [text] is empty when there is no text to show, for example with tokens instead of text.
 */
internal data class EmbeddingInputPreview(val text: String, val moreInputs: Int = 0)

internal fun previewEmbeddingInput(requestBody: String?): EmbeddingInputPreview {
  if (requestBody.isNullOrBlank()) return EmbeddingInputPreview("")
  val input = try {
    Json.parseToJsonElement(requestBody).jsonObject["input"]
  } catch (_: IllegalArgumentException) {
    // Not JSON, for example a body that the log replaced or shortened.
    return EmbeddingInputPreview(oneLine(requestBody))
  }
  val first: JsonElement? = if (input is JsonArray) input.firstOrNull() else input
  if (first !is JsonPrimitive || !first.isString) return EmbeddingInputPreview("")
  return EmbeddingInputPreview(oneLine(first.content), if (input is JsonArray) input.size - 1 else 0)
}

private const val PREVIEW_CHARS = 120
private val WHITESPACE = Regex("\\s+")

private fun oneLine(text: String): String = text.take(PREVIEW_CHARS).trim().replace(WHITESPACE, " ")

// The numbers and the note that shortenEmbeddingVectors stores, after the JSON is spread over lines.
private val SPREAD_VECTOR = Regex("""\[\s*([-+.\deE]+),\s*([-+.\deE]+),\s*([-+.\deE]+),\s*"(… \d+ more)"\s*]""")

/** Writes each shortened vector on one line, because it is one value to the reader. */
internal fun joinShortenedVectors(prettyJson: String): String =
  prettyJson.replace(SPREAD_VECTOR, "[$1, $2, $3, $4]")
