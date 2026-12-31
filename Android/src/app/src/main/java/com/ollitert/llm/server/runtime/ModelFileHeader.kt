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

import com.ollitert.llm.server.diagnostics.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads the start of a `.litertlm` file: a fixed block of 32 bytes, then a FlatBuffer with the list
 * of all model parts.
 */
internal object ModelFileHeader {
  private const val TAG = "OlliteRT.ModelFileHeader"
  private const val MAGIC = "LITERTLM"
  private const val HEADER_END_OFFSET = 24
  private const val HEADER_START = 32
  private const val MAX_HEADER_BYTES = 1L shl 20
  private const val NPU_BUILD_STAMP = "LiteRtStamp"
  private const val STAMP_SEARCH_BYTES = 48 * 1024L
  private const val TFLITE_DATA_TYPE = 3
  const val VISION_PART_TYPE = "tf_lite_vision_encoder"
  const val AUDIO_PART_TYPE = "tf_lite_audio_encoder_hw"

  /**
   * Whether a part of the model is compiled for an NPU, so that no other chip can run it. Files do
   * not declare this for vision and audio, and the runtime then reports CPU and GPU as supported.
   * NPU compilers add a build stamp near the start of each part they compile.
   */
  fun isCompiledForNpu(modelFile: File, partType: String): Boolean = try {
    RandomAccessFile(modelFile, "r").use { file ->
      val part = read(file)?.let { partRange(it, partType) } ?: return false
      if (part.first >= file.length()) return false
      val start = ByteArray(minOf(STAMP_SEARCH_BYTES, part.last + 1 - part.first, file.length() - part.first).toInt())
      file.seek(part.first)
      file.readFully(start)
      NPU_BUILD_STAMP in String(start, Charsets.ISO_8859_1)
    }
  } catch (e: IOException) {
    Log.w(TAG, "Failed to check $partType in ${modelFile.name}", e)
    false
  }

  fun read(file: RandomAccessFile): ByteArray? {
    val start = ByteArray(HEADER_START)
    if (file.length() < HEADER_START) return null
    file.readFully(start)
    val end = ByteBuffer.wrap(start).order(ByteOrder.LITTLE_ENDIAN).getLong(HEADER_END_OFFSET)
    if (end !in HEADER_START + 1L..minOf(MAX_HEADER_BYTES, file.length())) return null
    return start + ByteArray(end.toInt() - HEADER_START).also(file::readFully)
  }

  /** The position of the first part of [type] in the file, or null for other formats. */
  fun partRange(header: ByteArray, type: String): LongRange? = try {
    if (header.decodeToString(0, MAGIC.length) != MAGIC) null else FlatBuffer(header).partRange(type)
  } catch (_: IndexOutOfBoundsException) {
    null
  }

  /** The size of all TFLite models in the file, or null for other formats. */
  fun tfliteBytes(header: ByteArray): Long? = try {
    if (header.decodeToString(0, MAGIC.length) != MAGIC) null else FlatBuffer(header).tfliteBytes()
  } catch (_: IndexOutOfBoundsException) {
    null
  }

  /** The numbers are the field positions in the LiteRT-LM header schema. */
  private class FlatBuffer(private val header: ByteArray) {
    private val buffer =
      ByteBuffer.wrap(header, HEADER_START, header.size - HEADER_START).slice().order(ByteOrder.LITTLE_ENDIAN)

    fun partRange(type: String): LongRange? =
      sections()?.firstOrNull { modelType(it).equals(type, ignoreCase = true) }?.let(::range)

    fun tfliteBytes(): Long? = sections()
      ?.filter { section -> field(section, 3)?.let { buffer.get(it).toInt() } == TFLITE_DATA_TYPE }
      ?.sumOf { section -> range(section)?.let { it.last + 1 - it.first } ?: 0 }

    private fun sections(): List<Int>? = table(target(0), 1)?.let { table(it, 0) }?.let(::elements)

    private fun range(section: Int): LongRange? {
      val begin = buffer.getLong(field(section, 1) ?: return null)
      val end = buffer.getLong(field(section, 2) ?: return null)
      return (begin until end).takeIf { begin >= 0 && !it.isEmpty() }
    }

    private fun modelType(section: Int): String? {
      val item = table(section, 0)?.let(::elements)?.firstOrNull { text(it) == "model_type" } ?: return null
      return field(item, 2)?.let { text(target(it)) }
    }

    /** The first field of [table] as text. */
    private fun text(table: Int): String? {
      val position = table(table, 0) ?: return null
      val start = HEADER_START + position + Int.SIZE_BYTES
      return header.decodeToString(start, start + count(position))
    }

    private fun elements(vector: Int): List<Int> =
      List(count(vector)) { target(vector + Int.SIZE_BYTES * (it + 1)) }

    /** A damaged file must not cause a very large allocation. */
    private fun count(position: Int): Int = buffer.getInt(position).also {
      if (it !in 0..buffer.limit()) throw IndexOutOfBoundsException("Bad element count: $it")
    }

    private fun table(table: Int, index: Int): Int? = field(table, index)?.let(::target)

    private fun target(position: Int): Int = position + buffer.getInt(position)

    private fun field(table: Int, index: Int): Int? {
      val offsets = table - buffer.getInt(table)
      val entry = 2 * Short.SIZE_BYTES + index * Short.SIZE_BYTES
      if (entry >= buffer.getShort(offsets)) return null
      return buffer.getShort(offsets + entry).toInt().takeIf { it != 0 }?.let { table + it }
    }
  }
}
