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
package com.ollitert.llm.server.data.allowlist

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** The hardware a model file was built for, according to the file's own contents. */
internal sealed interface ModelFileTarget {
  /** The file contains no compiled NPU code, so it runs on the GPU or CPU. */
  data object Portable : ModelFileTarget

  /** The file contains NPU code that only runs on [chip]. */
  data class Compiled(val manufacturer: String, val chip: String) : ModelFileTarget

  /** The file could not be checked. */
  data object Unknown : ModelFileTarget
}

private const val HEAD_BYTES = 64 * 1024
private const val SECTION_SAMPLE_BYTES = 48 * 1024
private const val MAX_HEADER_BYTES = 1024 * 1024
private const val MAX_SECTIONS = 64
private const val HEADER_END_OFFSET = 24
private const val HEADER_START = 32
private const val TFLITE_SECTION = 3
private const val STAMP_MANUFACTURER_BYTES = 125
private const val STAMP_CHIP_BYTES = 125
private val FILE_MAGIC = "LITERTLM".toByteArray(Charsets.US_ASCII)
private val STAMP_NAME = "LiteRtStamp".toByteArray(Charsets.US_ASCII)

/**
 * Finds the chip a `.litertlm` file was compiled for without downloading the whole file.
 *
 * The file header lists the position of each section but does not name a chip. NPU compilers
 * instead add a LiteRT build stamp near the start of each TFLite section they compile, and a file
 * can also hold sections that were left uncompiled. Every TFLite section must therefore be
 * sampled before the file can be called portable.
 *
 * [read] returns the bytes at an offset, and may return fewer only at the end of the file.
 */
internal fun readModelFileTarget(read: (offset: Long, length: Int) -> ByteArray): ModelFileTarget {
  val head = read(0, HEAD_BYTES)
  if (head.size < HEADER_START || !head.startsWith(FILE_MAGIC)) throw IOException("Not a LiteRT-LM file")
  val headerEnd = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getLong(HEADER_END_OFFSET)
  if (headerEnd !in (HEADER_START + 1L)..MAX_HEADER_BYTES) throw IOException("Invalid LiteRT-LM header size")
  val header = if (headerEnd <= head.size) head.copyOfRange(HEADER_START, headerEnd.toInt())
    else read(HEADER_START.toLong(), (headerEnd - HEADER_START).toInt())

  val sections = readTfliteSections(header)
  if (sections.isEmpty()) throw IOException("LiteRT-LM file has no TFLite section")
  for (section in sections) {
    val length = minOf(section.last - section.first, SECTION_SAMPLE_BYTES.toLong()).toInt()
    val start = section.first
    val sample = if (start + length <= head.size) head.copyOfRange(start.toInt(), start.toInt() + length) else read(start, length)
    // A cut-off answer could hide the stamp, so it must not be taken for a portable file.
    if (sample.size < length) throw IOException("LiteRT-LM section is incomplete")
    findStamp(sample)?.let { return it }
  }
  return ModelFileTarget.Portable
}

/** Returns the start and end offsets of the TFLite sections in the FlatBuffer file header. */
private fun readTfliteSections(header: ByteArray): List<LongRange> {
  val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
  try {
    fun follow(position: Int) = position + buffer.getInt(position)
    fun field(table: Int, index: Int): Int? {
      val vtable = table - buffer.getInt(table)
      val entry = 4 + 2 * index
      if (entry >= buffer.getShort(vtable)) return null
      return buffer.getShort(vtable + entry).toInt().takeIf { it != 0 }?.let { table + it }
    }
    val metadata = follow(field(follow(0), 1) ?: throw IOException("LiteRT-LM header has no sections"))
    val sections = follow(field(metadata, 0) ?: throw IOException("LiteRT-LM header has no sections"))
    val count = buffer.getInt(sections)
    if (count !in 1..MAX_SECTIONS) throw IOException("Invalid LiteRT-LM section count")
    return (0 until count).mapNotNull { index ->
      val section = follow(sections + 4 + 4 * index)
      if (field(section, 3)?.let { buffer.get(it).toInt() } != TFLITE_SECTION) return@mapNotNull null
      val begin = field(section, 1)?.let(buffer::getLong) ?: 0
      val end = field(section, 2)?.let(buffer::getLong) ?: 0
      if (begin <= 0 || end <= begin) throw IOException("Invalid LiteRT-LM section range")
      begin..end
    }
  } catch (e: IndexOutOfBoundsException) {
    throw IOException("Invalid LiteRT-LM header", e)
  }
}

/** The stamp holds two fixed-size, zero-padded text fields: the chip maker and the chip. */
private fun findStamp(bytes: ByteArray): ModelFileTarget.Compiled? {
  val name = bytes.indexOf(STAMP_NAME)
  if (name < 0) return null
  for (start in name + STAMP_NAME.size..bytes.size - STAMP_MANUFACTURER_BYTES - STAMP_CHIP_BYTES) {
    if (bytes[start - 1] != 0.toByte()) continue
    val manufacturer = bytes.paddedText(start, STAMP_MANUFACTURER_BYTES) ?: continue
    val chip = bytes.paddedText(start + STAMP_MANUFACTURER_BYTES, STAMP_CHIP_BYTES) ?: continue
    return ModelFileTarget.Compiled(manufacturer, chip)
  }
  throw IOException("LiteRT build stamp has no chip name")
}

private fun ByteArray.paddedText(start: Int, size: Int): String? {
  var end = start
  while (end < start + size && this[end] in 0x20..0x7e) end++
  if (end - start < 2 || end == start + size || (end until start + size).any { this[it] != 0.toByte() }) return null
  return String(this, start, end - start, Charsets.US_ASCII)
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean = prefix.indices.all { this[it] == prefix[it] }

private fun ByteArray.indexOf(pattern: ByteArray): Int =
  (0..size - pattern.size).firstOrNull { start -> pattern.indices.all { this[start + it] == pattern[it] } } ?: -1

/**
 * OlliteRT can only use the NPU of Google Tensor chips, so a file for another chip maker does not
 * run even when it was compiled for this exact phone.
 */
internal fun ModelFileTarget.Compiled.runsOn(soc: String): Boolean =
  manufacturer.equals("Google", ignoreCase = true) && chip.chipKey() == soc.chipKey()

/** Android reports "Tensor G5" where compiled files say "Tensor_G5". */
private fun String.chipKey(): String = lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

/** Chip name for people, such as "Tensor G5" or "Qualcomm QCS8275". */
internal val ModelFileTarget.Compiled.displayName: String
  get() {
    val name = chipDisplayName(chip)
    val maker = if (manufacturer == "IntelOpenVINO") "Intel" else manufacturer
    return if (maker == "Google" || name.startsWith(maker, ignoreCase = true)) name else "$maker $name"
  }

/** Turns a chip ID such as "tensor g5", "Tensor_G5", or "sm8750" into "Tensor G5" or "SM8750". */
internal fun chipDisplayName(id: String): String = id.split('_', ' ').filter { it.isNotEmpty() }.joinToString(" ") { word ->
  if (word.length <= 3 || word.any { it.isDigit() }) word.uppercase(Locale.ROOT)
  else word.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
}
