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

import com.ollitert.llm.server.data.model.EMBEDDINGS_PATH
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.RequestLogEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class EmbeddingRequestGroupsTest {

  /** Entries in the order of the log, the newest first. A group shows as its ids in brackets. */
  private fun layout(vararg entries: RequestLogEntry, grouper: LogListGrouper = LogListGrouper()): String =
    grouper.group(entries.toList()).joinToString(" ") { item ->
      when (item) {
        is LogListItem.Single -> item.entry.id
        is LogListItem.EmbeddingGroup -> item.entries.joinToString(",", "[", "]") { it.id }
      }
    }

  @Test
  fun `embedding requests in a row become one group`() {
    assertEquals("[4,3] chat [2,1]", layout(embed("4"), embed("3"), chat("chat"), embed("2"), embed("1")))
    assertEquals("2 chat 1", layout(embed("2"), chat("chat"), embed("1")))
    assertEquals("", layout())
  }

  @Test
  fun `a request with a problem keeps its own card`() {
    val problems = listOf(
      embed("x").copy(statusCode = 400, level = LogLevel.ERROR),
      embed("x").copy(isCancelled = true, statusCode = 499),
      embed("x").copy(isCancelled = true),
      embed("x").copy(level = LogLevel.WARNING),
    )

    for (problem in problems) assertEquals("[4,3] x [2,1]", layout(embed("4"), embed("3"), problem, embed("2"), embed("1")))
  }

  @Test
  fun `clients and models are not mixed`() {
    assertEquals("[4,3] [2,1]", layout(embed("4", ip = "b"), embed("3", ip = "b"), embed("2"), embed("1")))
    assertEquals("[4,3] [2,1]", layout(embed("4", model = "B"), embed("3", model = "B"), embed("2"), embed("1")))
  }

  @Test
  fun `a running request belongs to the group although its model is not final`() {
    val running = embed("3", model = "Chat").copy(isPending = true)

    assertEquals("[3,2,1]", layout(running, embed("2"), embed("1")))
    assertEquals("[3,2,1]", layout(embed("3"), running.copy(id = "2"), embed("1")))
    assertEquals("[3,2] 1", layout(embed("3", model = "B"), running.copy(id = "2"), embed("1", model = "A")))
  }

  @Test
  fun `a group keeps its key while requests come and the log drops the oldest`() {
    val grouper = LogListGrouper()
    val key = grouper.group(listOf(embed("2"), embed("1"))).single().key

    assertEquals(key, grouper.group(listOf(embed("3"), embed("2"), embed("1"))).single().key)
    assertEquals(key, grouper.group(listOf(embed("4"), embed("3"), embed("2"))).single().key)
    assertEquals(key, grouper.group(listOf(embed("5"), embed("4"), embed("3"))).single().key)
  }

  @Test
  fun `the parts of a split group have different keys`() {
    val grouper = LogListGrouper()
    grouper.group((5 downTo 1).map { embed("$it") })

    val failed = embed("3").copy(statusCode = 500, level = LogLevel.ERROR)
    val items = grouper.group(listOf(embed("5"), embed("4"), failed, embed("2"), embed("1")))

    assertEquals(3, items.map { it.key }.toSet().size)
  }

  @Test
  fun `the summary covers the time from the first start to the last end`() {
    val summary = summarizeEmbeddingGroup(
      listOf(
        embed("3").copy(timestamp = 10_000, isPending = true),
        embed("2").copy(timestamp = 9_000, latencyMs = 1_000, inputTokenEstimate = 100),
        embed("1").copy(timestamp = 1_000, latencyMs = 200, inputTokenEstimate = 20),
      ),
    )

    assertEquals(
      EmbeddingGroupSummary(
        requests = 3, seconds = 9, isRunning = true, averageMs = 600, tokens = 120, isExactTokenCount = false,
      ),
      summary,
    )
  }

  @Test
  fun `the summary of requests that all still run has no average`() {
    val summary = summarizeEmbeddingGroup(listOf(embed("2").copy(isPending = true), embed("1").copy(isPending = true)))

    assertEquals(null, summary.averageMs)
    assertEquals(1L, summary.seconds)
  }

  @Test
  fun `the preview shows the first text of each kind of input`() {
    val cases = mapOf(
      """{"input":"How do I\n reset it?"}""" to EmbeddingInputPreview("How do I reset it?"),
      """{"input":["one","two","three"]}""" to EmbeddingInputPreview("one", moreInputs = 2),
      """{"input":[1,2,3]}""" to EmbeddingInputPreview(""),
      """{"input":[[1,2],[3]]}""" to EmbeddingInputPreview(""),
      """{"input":[]}""" to EmbeddingInputPreview(""),
      """{"input":null}""" to EmbeddingInputPreview(""),
      "{}" to EmbeddingInputPreview(""),
      "[1]" to EmbeddingInputPreview("[1]"),
      "not json" to EmbeddingInputPreview("not json"),
      null to EmbeddingInputPreview(""),
    )

    for ((body, expected) in cases) assertEquals(body, expected, previewEmbeddingInput(body))
  }

  @Test
  fun `a shortened vector is one line`() {
    val pretty = prettyPrintJson("""{"data":[{"embedding":[0.1,-2.5E-4,3,"… 765 more"]}],"other":[1,2,3]}""")

    val joined = joinShortenedVectors(pretty)

    assertEquals(1, Regex.fromLiteral("[0.1, -2.5E-4, 3, … 765 more]").findAll(joined).count())
    assertEquals(joined.lines().size + 5, pretty.lines().size)
  }

  private fun embed(id: String, ip: String = "a", model: String = "A") = RequestLogEntry(
    id = id, timestamp = 1L, method = "POST", path = EMBEDDINGS_PATH, clientIp = ip, modelName = model,
  )

  private fun chat(id: String) = embed(id).copy(path = "/v1/chat/completions")
}
