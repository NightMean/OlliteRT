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

package com.ollitert.llm.server.runtime

import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.protobuf.CodedOutputStream
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ChatTemplateCompatibilityTest {
  @get:Rule val folder = TemporaryFolder()

  @Test
  fun readsTheTemplateFromTheMetadataSection() {
    val file = modelFile(sectionType = 5, metadata = metadata(template = "{{ messages }} žltý"))

    assertEquals("{{ messages }} žltý", ChatTemplateCompatibility.readJinjaTemplate(file))
  }

  @Test
  fun returnsNullWithoutATemplate() {
    assertNull(ChatTemplateCompatibility.readJinjaTemplate(modelFile(sectionType = 5, metadata = metadata(null))))
    assertNull(ChatTemplateCompatibility.readJinjaTemplate(modelFile(sectionType = 3, metadata = metadata("x"))))
    assertNull(ChatTemplateCompatibility.readJinjaTemplate(folder.newFile().apply { writeBytes(ByteArray(64)) }))
  }

  @Test
  fun reportsADamagedFileAsIoException() {
    val file = modelFile(sectionType = 5, metadata = metadata("x"))
    val bytes = file.readBytes()
    file.writeBytes(bytes.copyOf(bytes.size - 1))
    assertThrows(IOException::class.java) { ChatTemplateCompatibility.readJinjaTemplate(file) }

    bytes.fill(0x7F, fromIndex = 32, toIndex = 48)
    file.writeBytes(bytes)
    assertThrows(IOException::class.java) { ChatTemplateCompatibility.readJinjaTemplate(file) }
  }

  @Test
  fun keepsAWorkingTemplateEvenWhenTheSystemPromptHasJson() {
    val created = mutableListOf<String?>()
    val healthy = conversation { probe -> """system: {"type": "object"} user: $probe""" }

    val result = create { template -> healthy.also { created += template } }

    assertEquals(ChatTemplateCompatibility.Result(healthy, null), result)
    assertEquals(listOf<String?>(null), created)
  }

  @Test
  fun adaptsATemplateThatFailsOrPrintsTheRawList() {
    val failing = conversation { throw LiteRtLmJniException("Failed to apply template") }
    val printing = conversation { probe -> """[{"type": "text", "text": "$probe"}]""" }
    for (broken in listOf(failing, printing)) {
      val adapted = conversation { probe -> "user: $probe" }

      val result = create { if (it == null) broken else adapted }

      assertSame(adapted, result.conversation)
      assertEquals(ChatTemplateCompatibility.withTextContent("{{ messages }}"), result.chatTemplate)
    }
  }

  @Test
  fun returnsToANewConversationWithTheOriginalTemplateWhenTheAdaptedOneDoesNotHelp() {
    for (isAdaptedRejected in listOf(false, true)) {
      val created = mutableListOf<Pair<String?, Conversation>>()

      val result = create { template ->
        if (template != null && isAdaptedRejected) throw LiteRtLmJniException("Failed to create conversation")
        conversation { throw LiteRtLmJniException("Failed to apply template") }.also { created += template to it }
      }

      // The first conversation is closed by now, so the result must be the last one.
      assertEquals(if (isAdaptedRejected) 2 else 3, created.size)
      assertEquals(null to result.conversation, created.last())
      assertNull(result.chatTemplate)
    }
  }

  private fun modelWithTemplate() = modelFile(sectionType = 5, metadata = metadata("{{ messages }}"))

  /** The rendered text of each fake conversation. The native renderer does not run in JVM tests. */
  private val rendered = mutableMapOf<Conversation, () -> String>()

  private fun conversation(render: (probe: String) -> String): Conversation =
    mockk<Conversation>(relaxed = true).also { rendered[it] = { render(ChatTemplateCompatibility.PROBE_TEXT) } }

  private fun create(create: (String?) -> Conversation) =
    ChatTemplateCompatibility.createConversation(modelWithTemplate(), { rendered.getValue(it)() }, create)

  private fun metadata(template: String?): ByteArray {
    val bytes = ByteArrayOutputStream()
    CodedOutputStream.newInstance(bytes).apply {
      writeInt32(5, 4096)
      template?.let { writeString(7, it) }
      flush()
    }
    return bytes.toByteArray()
  }

  /** Writes the FlatBuffers header by hand: root, sections table, one-element vector, section. */
  private fun modelFile(sectionType: Byte, metadata: ByteArray): File {
    val begin = 128L
    val header = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN)
    header.putInt(0, 12)
    header.putShort(4, 8).putShort(6, 8).putShort(8, 0).putShort(10, 4)
    header.putInt(12, 8).putInt(16, 8)
    // Sections table at 24, with its vtable at 20.
    header.putShort(20, 6).putShort(22, 4)
    header.putInt(24, 4).putInt(28, 4)
    header.putInt(32, 1).putInt(36, 16)
    // Section at 52, with its vtable at 40: items, begin_offset, end_offset, data_type.
    header.putShort(40, 12).putShort(42, 24).putShort(44, 0).putShort(46, 4).putShort(48, 12).putShort(50, 20)
    header.putInt(52, 12).putLong(56, begin).putLong(64, begin + metadata.size).put(72, sectionType)
    val file = ByteBuffer.allocate((begin + metadata.size).toInt()).order(ByteOrder.LITTLE_ENDIAN)
    file.put("LITERTLM".toByteArray()).putInt(1).putInt(5).putInt(0).putInt(0).putLong(32L + header.capacity())
    file.put(header.array()).put(metadata)
    return folder.newFile().apply { writeBytes(file.array()) }
  }
}
