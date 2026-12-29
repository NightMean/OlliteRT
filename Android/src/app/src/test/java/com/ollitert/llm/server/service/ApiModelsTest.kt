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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for API compatibility: response schema compliance with OpenAI spec.
 */
class ApiModelsTest {
  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

  // ── Usage: total_tokens──────────────────────────────────────────────

  @Test
  fun usageTotalTokensIsSum() {
    val usage = Usage(prompt_tokens = 10, completion_tokens = 20)
    assertEquals(30, usage.total_tokens)
  }

  @Test
  fun usageTotalTokensDefaultsToSum() {
    val usage = Usage(prompt_tokens = 0, completion_tokens = 0)
    assertEquals(0, usage.total_tokens)
  }

  @Test
  fun usageSerializesAllThreeFields() {
    val usage = Usage(prompt_tokens = 5, completion_tokens = 15)
    val serialized = json.encodeToString(usage)
    val obj = json.parseToJsonElement(serialized).jsonObject
    assertEquals(5, obj["prompt_tokens"]!!.jsonPrimitive.int)
    assertEquals(15, obj["completion_tokens"]!!.jsonPrimitive.int)
    assertEquals(20, obj["total_tokens"]!!.jsonPrimitive.int)
  }

  // ── ChatResponse: object field and system_fingerprint ────────────

  @Test
  fun chatResponseHasObjectField() {
    val resp = ChatResponse(
      id = "test", created = 1000, model = "m",
      choices = emptyList(), usage = Usage(0, 0),
    )
    assertEquals("chat.completion", resp.`object`)
  }

  @Test
  fun chatResponseSerializesObjectField() {
    val resp = ChatResponse(
      id = "test", created = 1000, model = "m",
      choices = emptyList(), usage = Usage(0, 0),
    )
    val serialized = json.encodeToString(resp)
    assertTrue("Should contain object field", serialized.contains("\"object\":\"chat.completion\""))
  }

  @Test
  fun chatResponseHasSystemFingerprintNull() {
    val resp = ChatResponse(
      id = "test", created = 1000, model = "m",
      choices = emptyList(), usage = Usage(0, 0),
    )
    assertNull(resp.system_fingerprint)
    val serialized = json.encodeToString(resp)
    assertTrue("Should contain system_fingerprint:null", serialized.contains("\"system_fingerprint\":null"))
  }

  // ── LlmHttpModelItem: update_available ────────────────────────────────

  @Test
  fun modelItemUpdateAvailableDefaultsFalse() {
    val item = LlmHttpModelItem(id = "test-model")
    assertEquals(false, item.update_available)
  }

  @Test
  fun modelItemUpdateAvailableSerializes() {
    val item = LlmHttpModelItem(id = "test-model", update_available = true)
    val serialized = json.encodeToString(item)
    assertTrue(serialized.contains("\"update_available\":true"))
  }

  @Test
  fun modelItemUpdateAvailableFalseSerializes() {
    val item = LlmHttpModelItem(id = "test-model", update_available = false)
    val serialized = json.encodeToString(item)
    assertTrue(serialized.contains("\"update_available\":false"))
  }

  // ── LlmHttpModelItem: explicit created timestamp ──────────────────────

  @Test
  fun modelItemExplicitCreatedOverridesDefault() {
    val fixedTime = 1700000000L
    val item = LlmHttpModelItem(id = "test-model", created = fixedTime)
    assertEquals(fixedTime, item.created)
  }

  @Test
  fun modelItemExplicitCreatedSerializes() {
    val fixedTime = 1700000000L
    val item = LlmHttpModelItem(id = "test-model", created = fixedTime)
    val serialized = json.encodeToString(item)
    assertTrue(serialized.contains("\"created\":1700000000"))
  }

  // ── ChatRequest: stream_options──────────────────────────────────────

  @Test
  fun chatRequestDeserializesStreamOptions() {
    val input = """{"messages":[],"stream":true,"stream_options":{"include_usage":true}}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertEquals(true, req.stream_options?.include_usage)
  }

  @Test
  fun chatRequestStreamOptionsDefaultsToNull() {
    val input = """{"messages":[]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertNull(req.stream_options)
  }

  @Test
  fun chatRequestIgnoresUnknownFields() {
    // Clients like Open WebUI send extra fields (metadata, chat_id, etc.)
    val input = """{"messages":[],"stream":true,"metadata":{"chat_id":"abc"},"some_future_field":42}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertEquals(true, req.stream)
  }

  // ── Unique IDs: verify BridgeUtils production functions─────────────

  @Test
  fun generateChatCompletionIdHasCorrectPrefix() {
    val id = BridgeUtils.generateChatCompletionId()
    assertTrue("Should start with chatcmpl-", id.startsWith("chatcmpl-"))
    assertTrue("Should include UUID (length > 30)", id.length > 30)
  }

  @Test
  fun generateResponseIdHasCorrectPrefix() {
    val id = BridgeUtils.generateResponseId()
    assertTrue("Should start with resp-", id.startsWith("resp-"))
    assertTrue("Should include UUID (length > 30)", id.length > 30)
  }

  @Test
  fun generateCompletionIdHasCorrectPrefix() {
    val id = BridgeUtils.generateCompletionId()
    assertTrue("Should start with cmpl-", id.startsWith("cmpl-"))
    assertTrue("Should include UUID (length > 30)", id.length > 30)
  }

  @Test
  fun generatedIdsAreUnique() {
    val id1 = BridgeUtils.generateChatCompletionId()
    val id2 = BridgeUtils.generateChatCompletionId()
    assertTrue("Consecutive IDs should be unique", id1 != id2)
  }

  // ── CompletionRequest deserialization────────────────────────────

  @Test
  fun completionRequestDeserializesMinimal() {
    val input = """{"prompt":"Hello"}"""
    val req = json.decodeFromString<CompletionRequest>(input)
    assertEquals("Hello", req.prompt)
    assertNull(req.model)
    assertNull(req.stream)
    assertNull(req.max_tokens)
  }

  @Test
  fun completionRequestDeserializesFullFields() {
    val input = """{"model":"test","prompt":"Hi","max_tokens":100,"temperature":0.5,"top_p":0.9,"stream":false,"seed":42}"""
    val req = json.decodeFromString<CompletionRequest>(input)
    assertEquals("test", req.model)
    assertEquals("Hi", req.prompt)
    assertEquals(100, req.max_tokens)
    assertEquals(0.5, req.temperature!!, 0.001)
    assertEquals(0.9, req.top_p!!, 0.001)
    assertEquals(false, req.stream)
    assertEquals(42L, req.seed)
  }

  @Test
  fun completionRequestIgnoresUnknownFields() {
    val input = """{"prompt":"test","some_future_field":"value","extra":123}"""
    val req = json.decodeFromString<CompletionRequest>(input)
    assertEquals("test", req.prompt)
  }

  // ── CompletionResponse serialization─────────────────────────────

  @Test
  fun completionResponseSerializesCorrectly() {
    val resp = CompletionResponse(
      id = "cmpl-test", created = 1000, model = "m",
      choices = listOf(CompletionChoice(text = "world", index = 0, finish_reason = "stop")),
      usage = Usage(5, 10),
    )
    val serialized = json.encodeToString(resp)
    assertTrue(serialized.contains("\"object\":\"text_completion\""))
    assertTrue(serialized.contains("\"id\":\"cmpl-test\""))
    assertTrue(serialized.contains("\"text\":\"world\""))
    assertTrue(serialized.contains("\"finish_reason\":\"stop\""))
    assertTrue(serialized.contains("\"total_tokens\":15"))
    assertTrue(serialized.contains("\"system_fingerprint\":null"))
  }

  @Test
  fun completionResponseEmptyPrompt() {
    val resp = CompletionResponse(
      id = "cmpl-empty", created = 1000, model = "m",
      choices = listOf(CompletionChoice(text = "", index = 0, finish_reason = "stop")),
      usage = Usage(0, 0),
    )
    val serialized = json.encodeToString(resp)
    assertTrue(serialized.contains("\"text\":\"\""))
    assertTrue(serialized.contains("\"total_tokens\":0"))
  }

  @Test
  fun completionIdGeneratorProducesUniquePrefixedIds() {
    val id1 = BridgeUtils.generateCompletionId()
    val id2 = BridgeUtils.generateCompletionId()
    assertTrue(id1.startsWith("cmpl-"))
    assertTrue(id1.length > "cmpl-".length + 30)
    assertTrue("Consecutive completion IDs should be unique", id1 != id2)
  }

  // ── ChatMessage with tool_call_id and name ──────────────────────

  @Test
  fun chatMessageDeserializesToolCallId() {
    val input = """{"role":"tool","content":"result","tool_call_id":"call_abc","name":"get_weather"}"""
    val msg = json.decodeFromString<ChatMessage>(input)
    assertEquals("tool", msg.role)
    assertEquals("call_abc", msg.tool_call_id)
    assertEquals("get_weather", msg.name)
    assertEquals("result", msg.content.text)
  }

  @Test
  fun chatMessageToolCallIdDefaultsToNull() {
    val input = """{"role":"user","content":"hello"}"""
    val msg = json.decodeFromString<ChatMessage>(input)
    assertNull(msg.tool_call_id)
    assertNull(msg.name)
  }

  @Test
  fun chatMessageSerializesToolCallId() {
    val msg = ChatMessage(
      role = "tool",
      content = ChatContent("{\"temp\":72}"),
      tool_call_id = "call_xyz",
      name = "get_weather",
    )
    val serialized = json.encodeToString(msg)
    assertTrue(serialized.contains("\"tool_call_id\":\"call_xyz\""))
    assertTrue(serialized.contains("\"name\":\"get_weather\""))
  }

  // ── Polymorphic tool_choice─────────────────────────────────────

  @Test
  fun chatRequestToolChoiceAsString() {
    val input = """{"messages":[],"tool_choice":"auto"}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertNotNull(req.tool_choice)
  }

  @Test
  fun chatRequestToolChoiceAsObject() {
    val input = """{"messages":[],"tool_choice":{"type":"function","function":{"name":"get_weather"}}}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertNotNull(req.tool_choice)
    // Verify it's a JsonObject by checking it contains the expected structure
    val obj = req.tool_choice!!.jsonObject
    assertEquals("function", obj["type"]!!.jsonPrimitive.content)
  }

  @Test
  fun chatRequestToolChoiceDefaultsToNull() {
    val input = """{"messages":[]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertNull(req.tool_choice)
  }

  @Test
  fun chatRequestParallelToolCallsAccepted() {
    val input = """{"messages":[],"parallel_tool_calls":true}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertEquals(true, req.parallel_tool_calls)
  }

  // ── StopDeserializer edge cases ──────────────────────────────────────────

  @Test
  fun stopDeserializerHandlesNull() {
    val input = """{"messages":[],"stop":null}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertTrue("stop should be empty for null, got: ${req.stop}", req.stop.isEmpty())
  }

  @Test
  fun stopDeserializerHandlesString() {
    val input = """{"messages":[],"stop":"END"}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertEquals(listOf("END"), req.stop)
  }

  @Test
  fun stopDeserializerHandlesArray() {
    val input = """{"messages":[],"stop":["END","STOP"]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertEquals(listOf("END", "STOP"), req.stop)
  }

  @Test
  fun stopDeserializerHandlesEmptyArray() {
    val input = """{"messages":[],"stop":[]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertTrue(req.stop.isEmpty())
  }

  @Test
  fun stopDeserializerHandlesAbsent() {
    val input = """{"messages":[]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertTrue(req.stop.isEmpty())
  }

  // ── ContentPart / input_audio deserialization ────────────────────────────

  @Test
  fun inputAudioContentPartParsesValidPayload() {
    val input = """{"messages":[{"role":"user","content":[{"type":"input_audio","input_audio":{"data":"SGVsbG8=","format":"wav"}}]}]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    val parts = req.messages.first().content.parts
    assertEquals(1, parts.size)
    val part = parts.first()
    assertEquals("input_audio", part.type)
    assertNotNull(part.input_audio)
    assertEquals("SGVsbG8=", part.input_audio!!.data)
    assertEquals("wav", part.input_audio.format)
  }

  @Test
  fun inputAudioContentPartHandlesMissingDataField() {
    // `data` absent — should default to "" rather than crash
    val input = """{"messages":[{"role":"user","content":[{"type":"input_audio","input_audio":{"format":"mp3"}}]}]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    val part = req.messages.first().content.parts.first()
    assertEquals("input_audio", part.type)
    assertNotNull(part.input_audio)
    assertEquals("", part.input_audio!!.data)
    assertEquals("mp3", part.input_audio.format)
  }

  @Test
  fun inputAudioContentPartHandlesNullInputAudioObject() {
    // `input_audio` key present but null — should not crash, field should be null
    val input = """{"messages":[{"role":"user","content":[{"type":"input_audio","input_audio":null}]}]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    val part = req.messages.first().content.parts.first()
    assertEquals("input_audio", part.type)
    assertNull(part.input_audio)
  }

  @Test
  fun inputAudioContentPartHandlesAbsentFormat() {
    // `format` omitted — should default to null
    val input = """{"messages":[{"role":"user","content":[{"type":"input_audio","input_audio":{"data":"dGVzdA=="}}]}]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    val part = req.messages.first().content.parts.first()
    assertNotNull(part.input_audio)
    assertEquals("dGVzdA==", part.input_audio!!.data)
    assertNull(part.input_audio.format)
  }

  @Test
  fun mixedContentPartsTextImageAudio() {
    // All three content part types in a single message
    val input = """{"messages":[{"role":"user","content":[
      {"type":"text","text":"describe this"},
      {"type":"image_url","image_url":{"url":"data:image/png;base64,abc"}},
      {"type":"input_audio","input_audio":{"data":"SGVsbG8=","format":"wav"}}
    ]}]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    val parts = req.messages.first().content.parts
    assertEquals(3, parts.size)

    val textPart = parts[0]
    assertEquals("text", textPart.type)
    assertEquals("describe this", textPart.text)
    assertNull(textPart.image_url)
    assertNull(textPart.input_audio)

    val imagePart = parts[1]
    assertEquals("image_url", imagePart.type)
    assertNotNull(imagePart.image_url)
    assertEquals("data:image/png;base64,abc", imagePart.image_url!!.url)
    assertNull(imagePart.input_audio)

    val audioPart = parts[2]
    assertEquals("input_audio", audioPart.type)
    assertNotNull(audioPart.input_audio)
    assertEquals("SGVsbG8=", audioPart.input_audio!!.data)
    assertEquals("wav", audioPart.input_audio.format)
    assertNull(audioPart.text)
    assertNull(audioPart.image_url)
  }

  @Test
  fun existingTextAndImageUrlDeserializationUnchanged() {
    // Regression check: existing text + image_url parsing still works after adding input_audio
    val input = """{"messages":[{"role":"user","content":[
      {"type":"text","text":"hello"},
      {"type":"image_url","image_url":{"url":"https://example.com/img.png"}}
    ]}]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    val parts = req.messages.first().content.parts
    assertEquals(2, parts.size)
    assertEquals("hello", parts[0].text)
    assertEquals("https://example.com/img.png", parts[1].image_url?.url)
    assertTrue(parts.all { it.input_audio == null })
  }

  // ── ChatContent null serialization ───────────────────────────────────────

  @Test
  fun chatMessageEmptyContentSerializesAsNull() {
    val msg = ChatMessage(role = "assistant", content = ChatContent(""))
    val serialized = json.encodeToString(msg)
    assertTrue("Empty content should serialize as null, got: $serialized", serialized.contains("\"content\":null"))
  }

  @Test
  fun chatMessageToolCallsContentSerializesAsNull() {
    val msg = ChatMessage(
      role = "assistant",
      content = ChatContent(""),
      tool_calls = listOf(ToolCall(id = "call_1", function = ToolCallFunction(name = "get_weather", arguments = "{}"))),
    )
    val serialized = json.encodeToString(msg)
    assertTrue("Tool call content should serialize as null, got: $serialized", serialized.contains("\"content\":null"))
  }

  @Test
  fun chatMessageNonEmptyContentSerializesAsString() {
    val msg = ChatMessage(role = "assistant", content = ChatContent("hello"))
    val serialized = json.encodeToString(msg)
    assertTrue("Non-empty content should serialize as string, got: $serialized", serialized.contains("\"content\":\"hello\""))
  }

  @Test
  fun chatResponseToolCallsHasNullContent() {
    val resp = ChatResponse(
      id = "test", created = 1000, model = "m",
      choices = listOf(ChatChoice(
        index = 0,
        message = ChatMessage(
          role = "assistant",
          content = ChatContent(""),
          tool_calls = listOf(ToolCall(id = "call_1", function = ToolCallFunction(name = "fn", arguments = "{}"))),
        ),
        finish_reason = "tool_calls",
      )),
      usage = Usage(5, 10),
    )
    val serialized = json.encodeToString(resp)
    assertTrue("Tool call response content should be null, got: $serialized", serialized.contains("\"content\":null"))
  }

  @Test
  fun chatMessageDeserializesNullContentAsEmpty() {
    val input = """{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"fn","arguments":"{}"}}]}"""
    val msg = json.decodeFromString<ChatMessage>(input)
    assertEquals("assistant", msg.role)
    assertEquals("", msg.content.text)
    assertTrue(msg.content.parts.isEmpty())
    assertNotNull(msg.tool_calls)
  }

  @Test
  fun chatMessageSerializeDeserializeRoundTrip() {
    val original = ChatMessage(
      role = "assistant",
      content = ChatContent(""),
      tool_calls = listOf(ToolCall(id = "call_1", function = ToolCallFunction(name = "fn", arguments = "{}"))),
    )
    val serialized = json.encodeToString(original)
    assertTrue("Should contain null content", serialized.contains("\"content\":null"))
    val deserialized = json.decodeFromString<ChatMessage>(serialized)
    assertEquals("assistant", deserialized.role)
    assertEquals("", deserialized.content.text)
    assertNotNull(deserialized.tool_calls)
    assertEquals(1, deserialized.tool_calls!!.size)
  }

  // ── response_format: json_schema constrained decoding ────────────────────

  @Test
  fun jsonSchemaResponseFormatExtractsSchemaString() {
    val input = """{"model":"m","messages":[{"role":"user","content":"hi"}],"response_format":{
      "type":"json_schema","json_schema":{"name":"out","strict":true,
      "schema":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}}}"""
    val req = json.decodeFromString<ChatRequest>(input)
    val schema = req.response_format!!.constrainedJsonSchema()
    assertNotNull(schema)
    assertTrue(schema!!.contains("\"city\""))
    assertTrue(schema.startsWith("{"))
  }

  @Test
  fun jsonObjectResponseTypeIsNotConstrained() {
    val input = """{"model":"m","messages":[{"role":"user","content":"hi"}],"response_format":{"type":"json_object"}}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertNull(req.response_format!!.constrainedJsonSchema())
  }

  @Test
  fun jsonSchemaWithoutSchemaObjectIsNotConstrained() {
    val input = """{"model":"m","messages":[{"role":"user","content":"hi"}],"response_format":{"type":"json_schema"}}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertNull(req.response_format!!.constrainedJsonSchema())
  }

  @Test
  fun missingResponseFormatIsNotConstrained() {
    val input = """{"model":"m","messages":[{"role":"user","content":"hi"}]}"""
    val req = json.decodeFromString<ChatRequest>(input)
    assertNull(req.response_format)
  }

  @Test
  fun theDiagnosticLogGetsNoKeyThatAClientSentAsAName() {
    val key = BridgeUtils.generateBearerToken()
    val uuid = "0f8fad5b-d9cb-469f-a165-70867728950e"
    listOf(key, "/v1/models/$key", uuid, "sk-1234").forEach { assertFalse(it, it in BridgeUtils.safeClientLabel(it)) }
    listOf("/v1/chat/completions", "litert-community/gemma-4-E2B-it-litert-lm", "ask-weather", "getCurrentWeatherForLocation").forEach {
      assertEquals(it, BridgeUtils.safeClientLabel(it))
    }
  }

  @Test
  fun theDiagnosticLogGetsOnlyTheProgramsAndVersionsOfAClient() {
    val key = BridgeUtils.generateBearerToken()
    mapOf(
      "Mozilla/5.0 (Linux; Android 14; SM-S911B Build/UP1A.231005.007) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0" to null,
      "MyBot/1.0 (+https://example.org; contact: me@example.org) httpx/0.28" to "MyBot/1.0 (+https://example.org; contact: … httpx/0.28",
      "MyBot (me@example.org;https://example.org/hook/private)" to "MyBot …//example.org/…",
      "MyBot/1.0 me%40example.org" to "MyBot/1.0 …",
      "MyBot/$key python/3.13" to "MyBot/… python/3.13",
      "MyBot (sk-1234) key=AIza12" to "MyBot … …",
      // The limit of the length must not cut a word before the check.
      "${"a ".repeat(99)}me@example.org b" to "${"a ".repeat(99)}… ",
    ).forEach { (userAgent, expected) -> assertEquals(expected ?: userAgent, BridgeUtils.safeClientProgram(userAgent)) }
  }
}
