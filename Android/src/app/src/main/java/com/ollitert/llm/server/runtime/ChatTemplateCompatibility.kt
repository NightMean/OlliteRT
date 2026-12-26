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

import android.util.Log
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.protobuf.CodedInputStream
import com.google.protobuf.WireFormat
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LiteRT-LM 0.18 and later give message content to the chat template as a list of
 * parts. Model files made before that have templates that join content as text, so
 * every request fails with "Failed to apply template". For those models only, the
 * app passes the model's own template with a prologue that turns the parts into text.
 */
internal object ChatTemplateCompatibility {
  private const val TAG = "OlliteRT.ChatTemplate"
  const val PROBE_TEXT = "OlliteRT template check"

  /** The header and the metadata are a few KB. The limit guards against a damaged file. */
  private const val MAX_SECTION_BYTES = 4L * 1024 * 1024
  private const val HEADER_MAGIC = "LITERTLM"
  private const val HEADER_END_POSITION = 24L
  private const val HEADER_START = 32L
  private const val LLM_METADATA_SECTION = 5
  private const val JINJA_TEMPLATE_FIELD = 7

  /** A conversation, and the template that later conversations of the same engine need. */
  data class Result(val conversation: Conversation, val chatTemplate: String?)

  /**
   * Creates the first conversation of a loaded model. [create] gets a template override,
   * or null for the model's own template. The override is kept only if it works.
   */
  fun createConversation(
    modelFile: File,
    renderProbe: (Conversation) -> String = ::renderProbe,
    create: (chatTemplate: String?) -> Conversation,
  ): Result {
    val original = create(null)
    if (acceptsContentParts(original, renderProbe)) return Result(original, null)
    val adaptedTemplate = readTemplate(modelFile)?.let(::withTextContent) ?: return Result(original, null)

    closeQuietly(original)
    try {
      val adapted = create(adaptedTemplate)
      if (acceptsContentParts(adapted, renderProbe)) {
        Log.i(TAG, "Adapted the text-only chat template of '${modelFile.name}'")
        return Result(adapted, adaptedTemplate)
      }
      closeQuietly(adapted)
    } catch (e: LiteRtLmJniException) {
      Log.w(TAG, "The adapted chat template was not accepted: ${e.message}")
    }
    Log.w(TAG, "Using the original chat template of '${modelFile.name}', although its check failed")
    return Result(create(null), null)
  }

  private fun readTemplate(modelFile: File): String? {
    val template = try {
      readJinjaTemplate(modelFile)
    } catch (e: IOException) {
      Log.w(TAG, "Could not read the chat template of '${modelFile.name}': ${e.message}")
      return null
    }
    if (template == null) Log.w(TAG, "'${modelFile.name}' has no chat template to adapt")
    return template
  }

  /**
   * A template that prints the raw list shows the text as a quoted JSON value. The rendered
   * text can also contain the user's system prompt, so only the check's own text is searched.
   */
  private fun acceptsContentParts(conversation: Conversation, renderProbe: (Conversation) -> String): Boolean = try {
    val rendered = renderProbe(conversation)
    PROBE_TEXT in rendered && "\"$PROBE_TEXT\"" !in rendered
  } catch (e: LiteRtLmJniException) {
    Log.i(TAG, "Template check failed: ${e.message}")
    false
  }

  @OptIn(ExperimentalApi::class)
  private fun renderProbe(conversation: Conversation): String =
    conversation.renderMessageIntoString(Message.user(PROBE_TEXT), emptyMap())

  private fun closeQuietly(conversation: Conversation) {
    try {
      conversation.close()
    } catch (e: Exception) {
      Log.w(TAG, "Conversation close failed: ${e.javaClass.simpleName}")
    }
  }

  /** Puts a prologue before [template] that replaces list content with its text. */
  fun withTextContent(template: String): String = TEXT_CONTENT_PROLOGUE + template

  /** Reads the Jinja template from the metadata section of a `.litertlm` file. */
  @Throws(IOException::class)
  fun readJinjaTemplate(modelFile: File): String? = RandomAccessFile(modelFile, "r").use { file ->
    val start = file.readBuffer(0, HEADER_START)
    val magic = ByteArray(HEADER_MAGIC.length).also(start::get)
    if (String(magic, Charsets.US_ASCII) != HEADER_MAGIC) return null
    val header = file.readBuffer(HEADER_START, start.getLong(HEADER_END_POSITION.toInt()))
    val (begin, end) = try {
      findMetadataSection(header) ?: return null
    } catch (e: IndexOutOfBoundsException) {
      throw IOException("Damaged model file header", e)
    }
    readTemplateField(file.readBuffer(begin, end).array())
  }

  private fun RandomAccessFile.readBuffer(begin: Long, end: Long): ByteBuffer {
    if (begin < 0 || end <= begin || end - begin > MAX_SECTION_BYTES || end > length()) {
      throw IOException("Unexpected section range $begin-$end")
    }
    val bytes = ByteArray((end - begin).toInt())
    seek(begin)
    readFully(bytes)
    return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
  }

  /**
   * Walks the FlatBuffers header: root.section_metadata.objects[], each with
   * begin_offset, end_offset and data_type. The schema keeps this order for all 1.x files.
   */
  private fun findMetadataSection(header: ByteBuffer): Pair<Long, Long>? {
    val root = header.getInt(0)
    val sections = header.child(root, field = 1) ?: return null
    val objects = header.child(sections, field = 0) ?: return null
    repeat(header.getInt(objects)) { index ->
      val slot = objects + Int.SIZE_BYTES * (index + 1)
      val section = slot + header.getInt(slot)
      val type = header.fieldPosition(section, field = 3)?.let(header::get)?.toInt()
      if (type == LLM_METADATA_SECTION) {
        val begin = header.fieldPosition(section, field = 1)?.let(header::getLong) ?: 0L
        val end = header.fieldPosition(section, field = 2)?.let(header::getLong) ?: return null
        return begin to end
      }
    }
    return null
  }

  private fun ByteBuffer.fieldPosition(table: Int, field: Int): Int? {
    val vtable = table - getInt(table)
    val entry = Short.SIZE_BYTES * (2 + field)
    if (entry >= getShort(vtable)) return null
    return getShort(vtable + entry).toInt().takeIf { it != 0 }?.let { table + it }
  }

  private fun ByteBuffer.child(table: Int, field: Int): Int? =
    fieldPosition(table, field)?.let { it + getInt(it) }

  private fun readTemplateField(metadata: ByteArray): String? {
    val input = CodedInputStream.newInstance(metadata)
    while (true) {
      val tag = input.readTag()
      if (tag == 0) return null
      if (WireFormat.getTagFieldNumber(tag) == JINJA_TEMPLATE_FIELD) return input.readStringRequireUtf8()
      input.skipField(tag)
    }
  }

  // Tool results are parts with a `response` instead of a `text`. The `list` filter makes a
  // real list, which templates can index. The last line keeps the template's leading whitespace.
  private val TEXT_CONTENT_PROLOGUE = """
    {%- set ollitert_out = namespace(messages=[]) -%}
    {%- for m in messages -%}
      {%- if m.content is defined and m.content is not none and m.content is not string -%}
        {%- set ollitert_part = namespace(text='') -%}
        {%- for p in m.content -%}
          {%- if p.text is defined -%}
            {%- set ollitert_part.text = ollitert_part.text ~ p.text -%}
          {%- elif p.response is defined -%}
            {%- set ollitert_part.text = ollitert_part.text ~ (p.response if p.response is string else p.response | tojson) -%}
          {%- endif -%}
        {%- endfor -%}
        {%- set ollitert_out.messages = (ollitert_out.messages + [dict(m, content=ollitert_part.text)]) | list -%}
      {%- else -%}
        {%- set ollitert_out.messages = (ollitert_out.messages + [m]) | list -%}
      {%- endif -%}
    {%- endfor -%}
    {%- set messages = ollitert_out.messages -%}
    {{- '' }}
  """.trimIndent()
}
