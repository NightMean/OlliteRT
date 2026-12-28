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

import com.ollitert.llm.server.common.DeviceDetails
import com.ollitert.llm.server.data.model.RequestLogEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class LogClipboardExportTest {
  /** The export is assembled from parts, so every entry count must still give valid JSON. */
  @Test
  fun exportIsValidJsonForEveryEntryCount() {
    val device = DeviceDetails("OnePlus \"12\"", "16 (API 36)", "SM8650 (Snapdragon 8 Gen 3)", "Hexagon V75", "12.0 GB")
    val diagnostics = ExportDiagnostics(mapOf("server" to mapOf("last_error" to "a \"b\"")), listOf("message 1\n    line 2"))
    val body = "line 1\nline \"2\""
    for (count in 0..2) {
      val entries = List(count) { RequestLogEntry(id = "$it", method = "POST", path = "/v1/completions", compactedPrompt = body) }
      val root = Json.parseToJsonElement(buildString { writeLogsJson(entries, device, diagnostics, this) }).jsonObject
      assertEquals(device.chip, root.getValue("chip").jsonPrimitive.content)
      assertEquals("message 1\n    line 2", root.getValue("diagnostics").jsonObject.getValue("log").jsonArray.single().jsonPrimitive.content)
      assertEquals("$count", root.getValue("entry_count").jsonPrimitive.content)
      val exported = root.getValue("entries").jsonArray.map { it.jsonObject }
      assertEquals(entries.map { it.id to body }, exported.map {
        it.getValue("id").jsonPrimitive.content to it.getValue("compacted_prompt").jsonPrimitive.content
      })
    }
  }
}
