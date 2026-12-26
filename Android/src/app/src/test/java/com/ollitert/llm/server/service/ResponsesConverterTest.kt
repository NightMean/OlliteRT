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

import com.ollitert.llm.server.service.http.ResponsesConverter
import com.ollitert.llm.server.service.http.ResponsesRequest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ResponsesConverterTest {
  private val json = Json { ignoreUnknownKeys = true }

  private fun request(body: String) = json.decodeFromString<ResponsesRequest>(body)

  /** The items as the OpenAI SDK sends them in the second request of a tool conversation. */
  @Test
  fun toolConversationBecomesChatMessages() {
    val messages = ResponsesConverter.toChatMessages(
      request(
        """{"instructions":"Be short","input":[
          {"role":"user","content":[{"type":"input_text","text":"What is this?"},{"type":"input_image","detail":"auto","image_url":"data:image/png;base64,AA=="}]},
          {"type":"reasoning","id":"rs_1","summary":[]},
          {"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"I look it up","annotations":[]}]},
          {"type":"function_call","id":"fc_1","call_id":"c1","name":"a","arguments":"{\"x\":1}"},
          {"type":"function_call","id":"fc_2","call_id":"c2","name":"b","arguments":"{}"},
          {"type":"function_call_output","call_id":"c1","output":"one"},
          {"type":"function_call_output","call_id":"c2","output":[{"type":"input_text","text":"two"}]}]}""",
      ),
    )

    assertEquals(listOf("system", "user", "assistant", "tool", "tool"), messages.map { it.role })
    assertEquals(listOf("Be short", "What is this?", "I look it up", "one", "two"), messages.map { it.content.text })
    assertEquals("data:image/png;base64,AA==", messages[1].content.parts[1].image_url?.url)
    assertEquals(listOf("c1", "c2"), messages[2].tool_calls?.map { it.id })
    assertEquals(listOf("c1", "c2"), messages.drop(3).map { it.tool_call_id })
  }

  @Test
  fun toolsInBothFormatsAreRead() {
    val tools = ResponsesConverter.toToolSpecs(
      request(
        """{"tools":[{"type":"function","name":"flat","description":null,"parameters":{"type":"object"},"strict":true},
          {"type":"function","function":{"name":"nested","description":"d"}},{"type":"web_search"}]}""",
      ).tools,
    )
    assertEquals(listOf("flat", "nested"), tools.map { it.function.name })
    assertEquals(listOf(null, "d"), tools.map { it.function.description })
  }

  @Test
  fun unusableItemsAreRejected() {
    for (item in listOf(
      """{"type":"item_reference","id":"x"}""",
      """{"content":"no role"}""",
      """{"role":"user","content":[{"type":"input_file","file_id":"f"}]}""",
      """{"role":"user","content":[{"type":"input_image","file_id":"f"}]}""",
    )) {
      assertThrows(item, IllegalArgumentException::class.java) {
        ResponsesConverter.toChatMessages(request("""{"input":[$item]}"""))
      }
    }
  }
}
