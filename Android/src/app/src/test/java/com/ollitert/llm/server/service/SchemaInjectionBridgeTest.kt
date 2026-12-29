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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SchemaInjectionBridgeTest {

  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun toolSpecsToProviders_convertsValidSpec() {
    val spec = ToolSpec(
      type = "function",
      function = ToolFunctionDef(
        name = "get_weather",
        description = "Get weather for a city",
        parameters = buildJsonObject {
          put("type", JsonPrimitive("object"))
          putJsonObject("properties") {
            putJsonObject("city") {
              put("type", JsonPrimitive("string"))
            }
          }
        },
      ),
    )
    val providers = SchemaInjectionBridge.toolSpecsToProviders(listOf(spec))
    assertEquals(1, providers.size)
    val descriptionObj = json.parseToJsonElement(SchemaInjectionBridge.toolSpecDescriptionJson(spec)).jsonObject
    assertEquals("get_weather", descriptionObj["name"]!!.jsonPrimitive.content)
    assertEquals("Get weather for a city", descriptionObj["description"]!!.jsonPrimitive.content)
    val cityProp = descriptionObj["parameters"]!!.jsonObject["properties"]!!.jsonObject["city"]!!.jsonObject
    assertEquals("string", cityProp["type"]!!.jsonPrimitive.content)
  }

  @Test
  fun toolSpecsToProviders_emptyList_returnsEmpty() {
    val providers = SchemaInjectionBridge.toolSpecsToProviders(emptyList())
    assertEquals(0, providers.size)
  }

  @Test
  fun convertNativeToolCalls_mapsFieldsCorrectly() {
    val nativeCalls = listOf(
      com.google.ai.edge.litertlm.ToolCall(
        name = "get_weather",
        arguments = mapOf("city" to "London", "units" to "celsius"),
      ),
    )
    val result = SchemaInjectionBridge.convertNativeToolCalls(nativeCalls)
    assertEquals(1, result.size)
    assertEquals("get_weather", result[0].function.name)
    assertTrue(result[0].function.arguments.contains("London"))
    assertTrue(result[0].function.arguments.contains("celsius"))
    assertEquals("function", result[0].type)
    assertNotNull(result[0].id)
  }

  @Test
  fun convertNativeToolCalls_emptyArguments() {
    val nativeCalls = listOf(
      com.google.ai.edge.litertlm.ToolCall(
        name = "stop_music",
        arguments = emptyMap(),
      ),
    )
    val result = SchemaInjectionBridge.convertNativeToolCalls(nativeCalls)
    assertEquals("{}", result[0].function.arguments)
  }

  @Test
  fun systemInstructionPreservesClientInstructionsAndOrder() {
    val messages = listOf(
      ChatMessage("system", ChatContent("First instruction")),
      ChatMessage("user", ChatContent("Hello")),
      ChatMessage("developer", ChatContent("Developer instruction")),
      ChatMessage("system", ChatContent("Last instruction")),
    )
    assertEquals(
      "Model instruction\n\nFirst instruction\n\nDeveloper instruction\n\nLast instruction",
      SchemaInjectionBridge.systemInstructionText("Model instruction", messages),
    )
    assertEquals(
      "First instruction\n\nDeveloper instruction\n\nLast instruction",
      SchemaInjectionBridge.systemInstructionText("", messages),
    )
    assertEquals(null, SchemaInjectionBridge.systemInstructionText(" ", emptyList()))
  }

  @Test
  fun conversationMessagesKeepTurnsAndHandleInstructionOnlyRequests() {
    val system = ChatMessage("system", ChatContent("Instruction"))
    val user = ChatMessage("user", ChatContent("Question"))
    val developer = ChatMessage("developer", ChatContent("More instructions"))
    assertEquals(listOf(user), SchemaInjectionBridge.conversationMessages(listOf(system, user, developer)))
    assertEquals(listOf(system), SchemaInjectionBridge.conversationMessages(listOf(system)))
    assertTrue(SchemaInjectionBridge.conversationMessages(emptyList()).isEmpty())
  }

  @Test
  fun buildInitialMessages_skipsSystemAndDropsLast() {
    val msgs = listOf(
      ChatMessage(role = "system", content = ChatContent("You are helpful")),
      ChatMessage(role = "user", content = ChatContent("Hello")),
      ChatMessage(role = "assistant", content = ChatContent("Hi there")),
      ChatMessage(role = "user", content = ChatContent("What's the weather?")),
    )
    val result = SchemaInjectionBridge.buildInitialMessages(msgs)
    assertEquals(2, result.size)
    assertEquals("Hello", result[0].toString())
    assertEquals("Hi there", result[1].toString())
  }

  @Test
  fun buildInitialMessagesReplacesHistoricalMediaWithPlaceholders() {
    val msgs = listOf(
      ChatMessage(
        role = "user",
        content = ChatContent(
          text = "Earlier photo",
          parts = listOf(
            ContentPart(type = "image_url", image_url = ImageUrl("data:image/png;base64,AAAA")),
            ContentPart(type = "input_audio", input_audio = InputAudio(data = "BBBB", format = "wav")),
            ContentPart(type = "text", text = "Earlier photo"),
          ),
        ),
      ),
      ChatMessage(role = "assistant", content = ChatContent("Got it")),
      ChatMessage(role = "user", content = ChatContent("Follow-up")),
    )
    val initial = SchemaInjectionBridge.buildInitialMessages(msgs)
    assertEquals(2, initial.size)
    assertEquals("[image] [audio] Earlier photo", initial[0].toString())
    assertEquals(listOf(msgs.last()), SchemaInjectionBridge.lastTurnMessages(msgs))
    // Some clients end with the start of the answer. The media of the question must still be sent.
    assertEquals(msgs.take(2), SchemaInjectionBridge.lastTurnMessages(msgs.take(2)))
    // Others send the image and the question in two messages.
    val imageThenQuestion = listOf(msgs[0], msgs[2])
    assertEquals(imageThenQuestion, SchemaInjectionBridge.lastTurnMessages(imageThenQuestion))
  }

  @Test
  fun buildLastUserInputInterleavesImagePlaceholdersWhenRequested() {
    val msgs = listOf(
      ChatMessage(
        role = "user",
        content = ChatContent(
          text = "What is this?",
          parts = listOf(
            ContentPart(type = "text", text = "What is this?"),
            ContentPart(type = "image_url", image_url = ImageUrl("data:image/jpeg;base64,AAAA")),
          ),
        ),
      ),
    )
    val withMarks = SchemaInjectionBridge.buildLastUserInput(msgs, interleaveImagePlaceholders = true)
    val withoutMarks = SchemaInjectionBridge.buildLastUserInput(msgs, interleaveImagePlaceholders = false)
    assertEquals("${PromptBuilder.IMAGE_PLACEHOLDER}What is this?", withMarks)
    assertFalse(withoutMarks.contains(PromptBuilder.IMAGE_PLACEHOLDER))
    assertEquals("What is this?", withoutMarks)
    // The image of an earlier message needs its own mark, or it takes the mark of the last message.
    assertEquals(
      "${PromptBuilder.IMAGE_PLACEHOLDER}$withMarks",
      SchemaInjectionBridge.buildLastUserInput(msgs + msgs, interleaveImagePlaceholders = true),
    )
  }

  @Test
  fun buildInitialMessages_singleMessage_returnsEmpty() {
    val msgs = listOf(
      ChatMessage(role = "user", content = ChatContent("Hello")),
    )
    val result = SchemaInjectionBridge.buildInitialMessages(msgs)
    assertEquals(0, result.size)
  }

  @Test
  fun toolResultsBeforeNewUserTextAreSentAsText() {
    val call = ToolCall(id = "call-1", function = ToolCallFunction("lookup", "{}"))
    val msgs = listOf(
      ChatMessage("user", ChatContent("Look it up")),
      ChatMessage("assistant", tool_calls = listOf(call)),
      ChatMessage("tool", ChatContent("42"), tool_call_id = "call-1"),
      ChatMessage("user", ChatContent("Answer in one word")),
    )

    assertEquals(2, SchemaInjectionBridge.buildInitialMessages(msgs).size)
    val input = SchemaInjectionBridge.buildLastUserInput(msgs)
    assertTrue(input, input.contains("lookup: 42") && input.endsWith("Answer in one word"))
  }

  /** A conversation that is built again must read like the live one, or the answers depend on other clients. */
  @Test
  fun historyHasToolResultsAndAnswersAsInTheLiveConversation() {
    val call = ToolCall(id = "call-1", function = ToolCallFunction("lookup", "{}"))
    val asked = listOf(
      ChatMessage("user", ChatContent("Look it up")),
      ChatMessage("assistant", ChatContent("<think>Which tool?</think>"), tool_calls = listOf(call)),
      ChatMessage("tool", ChatContent("42"), tool_call_id = "call-1"),
      ChatMessage("tool", ChatContent("43"), tool_call_id = "call-1"),
    )
    val followUp = ChatMessage("user", ChatContent("Shorter"))
    for (sent in listOf(asked, asked + followUp)) {
      val history = sent + ChatMessage("assistant", ChatContent("<think>Easy</think>It is 42")) + followUp
      val expected = listOf("Look it up", "", SchemaInjectionBridge.buildLastUserInput(sent), "It is 42")
      assertEquals(expected, SchemaInjectionBridge.buildInitialMessages(history).map { it.toString() })
    }
  }

  @Test
  fun eachImageOfEarlierToolResultsBecomesANote() {
    fun call(id: String) = ToolCall(id, function = ToolCallFunction("tool_$id", "{}"))
    val image = ChatContent("", listOf(ContentPart(type = "image_url", image_url = ImageUrl("data:image/png;base64,AAAA"))))
    for (results in listOf(listOf(image, ChatContent("text")), listOf(ChatContent("text"), image))) {
      val msgs = listOf(ChatMessage("user", ChatContent("Look")), ChatMessage("assistant", tool_calls = listOf(call("a"), call("b")))) +
        results.zip(listOf("a", "b")) { content, id -> ChatMessage("tool", content, tool_call_id = id) } +
        ChatMessage("assistant", ChatContent("done")) + ChatMessage("user", ChatContent("next"))
      val history = SchemaInjectionBridge.buildInitialMessages(msgs)[2].toString()
      assertTrue(history, ": [image]" in history && ": text" in history)
    }
  }

  @Test
  fun buildLastUserInput_normalMessage() {
    val msgs = listOf(
      ChatMessage(role = "user", content = ChatContent("Hello")),
      ChatMessage(role = "assistant", content = ChatContent("Hi")),
      ChatMessage(role = "user", content = ChatContent("What's up?")),
    )
    val result = SchemaInjectionBridge.buildLastUserInput(msgs)
    assertEquals("What's up?", result)
  }

  @Test
  fun buildLastUserInput_toolResultMessages_includesWorkaround() {
    val msgs = listOf(
      ChatMessage(role = "user", content = ChatContent("Turn on the lights")),
      ChatMessage(
        role = "assistant",
        content = ChatContent(""),
        tool_calls = listOf(
          ToolCall(id = "call_1", type = "function", function = ToolCallFunction("turn_on", "{\"entity_id\":\"light.living_room\"}"))
        ),
      ),
      ChatMessage(role = "tool", content = ChatContent("{\"success\": true}"), tool_call_id = "call_1"),
    )
    val result = SchemaInjectionBridge.buildLastUserInput(msgs)
    assertTrue(result.contains("function's return value"))
    assertTrue(result.contains("turn_on"))
    assertTrue(result.contains("{\"success\": true}"))
  }
}
