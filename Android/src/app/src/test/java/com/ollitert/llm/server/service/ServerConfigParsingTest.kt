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

import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerConfigParsingTest {

  @Test
  fun `transcription temperature accepts finite numbers and rejects invalid input`() {
    assertEquals(0.5, parseTranscriptionTemperature("0.5")!!, 0.0)
    assertNull(parseTranscriptionTemperature(null))
    for (value in listOf("NaN", "Infinity", "-Infinity", "1e999", "bad")) {
      org.junit.Assert.assertThrows(ConfigFieldException::class.java) {
        parseTranscriptionTemperature(value)
      }
    }
  }

  @Test
  fun `parseConfigDouble rejects non-finite numbers`() {
    for (field in listOf("temperature", "top_p")) {
      for (value in listOf("\"NaN\"", "\"Infinity\"", "\"-Infinity\"", "1e999")) {
        val obj = Json.parseToJsonElement("{\"$field\":$value}").jsonObject
        val error = org.junit.Assert.assertThrows(ConfigFieldException::class.java) {
          parseConfigDouble(obj, field)
        }
        assertEquals(field, error.fieldName)
      }
    }
  }

  @Test
  fun `NPU rejects settings that it would silently ignore`() {
    fun rejected(accelerator: Accelerator, maxTokens: Int? = null, temperature: Double? = null, topK: Int? = null, topP: Double? = null) =
      try {
        rejectSettingsOfNpuModel(mapOf(ConfigKeys.ACCELERATOR.id to accelerator.label), 4096.takeIf { accelerator == Accelerator.NPU }, temperature, maxTokens, topK, topP)
        null
      } catch (e: ConfigFieldException) { e.fieldName }
    assertEquals("temperature", rejected(Accelerator.NPU, temperature = 0.5))
    assertEquals("top_k", rejected(Accelerator.NPU, topK = 10))
    assertEquals("top_p", rejected(Accelerator.NPU, topP = 0.5))
    assertEquals("max_tokens", rejected(Accelerator.NPU, maxTokens = 2048))
    assertNull(rejected(Accelerator.NPU, maxTokens = 4096))
    assertNull(rejected(Accelerator.GPU, maxTokens = 2048, temperature = 0.5, topK = 10, topP = 0.5))
  }

  @Test
  fun `parseConfigDouble returns value for valid double`() {
    val obj = Json.parseToJsonElement("""{"temperature": 0.7}""").jsonObject
    val result = parseConfigDouble(obj, "temperature")
    assertEquals(0.7, result!!, 0.001)
  }

  @Test
  fun `parseConfigDouble returns null when field absent`() {
    val obj = Json.parseToJsonElement("""{}""").jsonObject
    assertNull(parseConfigDouble(obj, "temperature"))
  }

  @Test
  fun `parseConfigDouble throws with field name for string value`() {
    val obj = Json.parseToJsonElement("""{"temperature": "hot"}""").jsonObject
    val ex = try {
      parseConfigDouble(obj, "temperature")
      null
    } catch (e: ConfigFieldException) { e }
    assertTrue(ex != null)
    assertEquals("temperature", ex!!.fieldName)
    assertTrue(ex.message!!.contains("temperature"))
    assertTrue(ex.message!!.contains("number"))
  }

  @Test
  fun `parseConfigDouble throws with field name for null value`() {
    val obj = Json.parseToJsonElement("""{"temperature": null}""").jsonObject
    val ex = try {
      parseConfigDouble(obj, "temperature")
      null
    } catch (e: ConfigFieldException) { e }
    assertTrue(ex != null)
    assertEquals("temperature", ex!!.fieldName)
  }

  @Test
  fun `parseConfigInt returns value for valid int`() {
    val obj = Json.parseToJsonElement("""{"max_tokens": 1024}""").jsonObject
    assertEquals(1024, parseConfigInt(obj, "max_tokens"))
  }

  @Test
  fun `parseConfigInt throws with field name for boolean value`() {
    val obj = Json.parseToJsonElement("""{"max_tokens": true}""").jsonObject
    val ex = try {
      parseConfigInt(obj, "max_tokens")
      null
    } catch (e: ConfigFieldException) { e }
    assertTrue(ex != null)
    assertEquals("max_tokens", ex!!.fieldName)
    assertTrue(ex.message!!.contains("integer"))
  }

  @Test
  fun `parseConfigInt throws with field name for decimal value`() {
    val obj = Json.parseToJsonElement("""{"max_tokens": 10.5}""").jsonObject
    val ex = try {
      parseConfigInt(obj, "max_tokens")
      null
    } catch (e: ConfigFieldException) { e }
    assertTrue(ex != null)
    assertEquals("max_tokens", ex!!.fieldName)
  }

  @Test
  fun `parseConfigBool returns value for valid boolean`() {
    val obj = Json.parseToJsonElement("""{"thinking_enabled": true}""").jsonObject
    assertEquals(true, parseConfigBool(obj, "thinking_enabled"))
  }

  @Test
  fun `parseConfigBool throws with field name for string value`() {
    val obj = Json.parseToJsonElement("""{"thinking_enabled": "yes"}""").jsonObject
    val ex = try {
      parseConfigBool(obj, "thinking_enabled")
      null
    } catch (e: ConfigFieldException) { e }
    assertTrue(ex != null)
    assertEquals("thinking_enabled", ex!!.fieldName)
    assertTrue(ex.message!!.contains("boolean"))
  }

  @Test
  fun `parseConfigString returns value for valid string`() {
    val obj = Json.parseToJsonElement("""{"system_prompt": "hello"}""").jsonObject
    assertEquals("hello", parseConfigString(obj, "system_prompt"))
  }

  @Test
  fun `parseConfigString coerces numeric value to string`() {
    val obj = Json.parseToJsonElement("""{"system_prompt": 42}""").jsonObject
    assertEquals("42", parseConfigString(obj, "system_prompt"))
  }

  @Test
  fun `parseConfigString throws with field name for array value`() {
    val obj = Json.parseToJsonElement("""{"system_prompt": [1, 2]}""").jsonObject
    val ex = try {
      parseConfigString(obj, "system_prompt")
      null
    } catch (e: ConfigFieldException) { e }
    assertTrue(ex != null)
    assertEquals("system_prompt", ex!!.fieldName)
    assertTrue(ex.message!!.contains("string"))
  }

  @Test
  fun `parseDefaultSeedUpdate accepts a non-negative integer`() {
    val obj = Json.parseToJsonElement("""{"default_seed": 42}""").jsonObject
    assertEquals(DefaultSeedUpdate.Set(42), parseDefaultSeedUpdate(obj))
  }

  @Test
  fun `parseDefaultSeedUpdate leaves an absent field unchanged`() {
    val obj = Json.parseToJsonElement("{} ").jsonObject
    assertEquals(DefaultSeedUpdate.Unchanged, parseDefaultSeedUpdate(obj))
  }

  @Test
  fun `parseDefaultSeedUpdate preserves an explicit clear request`() {
    val obj = Json.parseToJsonElement("""{"default_seed": null}""").jsonObject
    assertEquals(DefaultSeedUpdate.Set(null), parseDefaultSeedUpdate(obj))
  }

  @Test
  fun `parseDefaultSeedUpdate rejects a negative value`() {
    val obj = Json.parseToJsonElement("""{"default_seed": -1}""").jsonObject
    val ex = try {
      parseDefaultSeedUpdate(obj)
      null
    } catch (e: ConfigFieldException) { e }
    assertTrue(ex != null)
    assertEquals("default_seed", ex!!.fieldName)
  }

  @Test
  fun `parseDefaultSeedUpdate rejects a non-integer value`() {
    val obj = Json.parseToJsonElement("""{"default_seed": "random"}""").jsonObject
    val ex = try {
      parseDefaultSeedUpdate(obj)
      null
    } catch (e: ConfigFieldException) { e }
    assertTrue(ex != null)
    assertEquals("default_seed", ex!!.fieldName)
  }

  /** Another size would stop the next load of the model, and nobody may be at the phone. */
  @Test
  fun otherTypesThanChatTakeOnlyTheirOwnSettings() {
    fun rejected(body: String, sizes: List<Int> = listOf(512, 2048), type: ModelType = ModelType.EMBEDDING): String? {
      val obj = Json.parseToJsonElement(body).jsonObject
      return try {
        rejectSettingsOfNonChatModel(obj, type, sizes, parseConfigInt(obj, "max_tokens"))
        null
      } catch (e: ConfigFieldException) { e.fieldName }
    }
    assertNull(rejected("""{"max_tokens":512,"keep_alive_minutes":5}"""))
    assertEquals("max_tokens", rejected("""{"max_tokens":1000}"""))
    assertEquals("max_tokens", rejected("""{"max_tokens":512}""", sizes = emptyList()))
    assertEquals("temperature", rejected("""{"temperature":0.5}"""))
    assertEquals("max_tokens", rejected("""{"max_tokens":512}""", type = ModelType.TEXT_TO_SPEECH))
  }
}
