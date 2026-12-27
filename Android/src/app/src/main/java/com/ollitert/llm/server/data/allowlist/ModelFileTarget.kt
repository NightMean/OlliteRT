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

import com.google.protobuf.CodedInputStream
import com.ollitert.llm.server.common.chipProductNameOf
import com.ollitert.llm.server.common.hasMediaTekNpu
import com.ollitert.llm.server.common.hexagonNpuOf
import com.ollitert.llm.server.data.prefs.MIN_MAX_TOKENS
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale

/** The hardware a model file was built for, according to the file's own contents. */
internal sealed interface ModelFileTarget {
  /**
   * The file contains no compiled NPU code, so it runs on the GPU or CPU. [suggestedContextTokens]
   * is the default context size that its author chose. The model can support a larger one.
   */
  data class Portable(val suggestedContextTokens: Int? = null) : ModelFileTarget

  /**
   * The file contains compiled NPU code, so it cannot run on the GPU or CPU. [contextTokens] is the
   * context size that the code was compiled for, or null if the file does not show it.
   */
  sealed interface NpuOnly : ModelFileTarget {
    val contextTokens: Int?
  }

  /** NPU code that only runs on [chip]. */
  data class Compiled(val manufacturer: String, val chip: String, override val contextTokens: Int? = null) : NpuOnly

  /** NPU code for a chip that the file does not name. */
  data class UnnamedChip(override val contextTokens: Int? = null) : NpuOnly

  /** The file could not be checked. */
  data object Unknown : ModelFileTarget
}

/** Checks which chip a file on this phone needs. */
internal fun readModelFileTarget(file: FileChannel): ModelFileTarget = readModelFileTarget { offset, length ->
  val buffer = ByteBuffer.allocate(length)
  while (buffer.hasRemaining() && file.read(buffer, offset + buffer.position()) >= 0) Unit
  buffer.array().copyOf(buffer.position())
}

private const val HEAD_BYTES = 64 * 1024
private const val SECTION_SAMPLE_BYTES = 48 * 1024
private const val MAX_HEADER_BYTES = 1024 * 1024
private const val MAX_SECTIONS = 64
private const val HEADER_END_OFFSET = 24
private const val HEADER_START = 32
private const val TFLITE_SECTION = 3
private const val METADATA_SECTION = 5
private const val METADATA_SAMPLE_BYTES = 64 * 1024
/** Protobuf tag of `int32 max_num_tokens = 5` in LiteRT-LM's `LlmMetadata`. */
private const val MAX_NUM_TOKENS_TAG = 5 shl 3
private const val STAMP_MANUFACTURER_BYTES = 125
private const val STAMP_CHIP_BYTES = 125
private val FILE_MAGIC = "LITERTLM".toByteArray(Charsets.US_ASCII)
private val KV_CACHE_NAME = "kv_cache_".toByteArray(Charsets.US_ASCII)
private val STAMP_NAME = "LiteRtStamp".toByteArray(Charsets.US_ASCII)
/** The operator that passes compiled code to the NPU. Files for the GPU or CPU do not have it. */
private val NPU_OPERATOR_NAME = "DISPATCH_OP".toByteArray(Charsets.US_ASCII)

/**
 * Finds the chip a `.litertlm` file was compiled for without downloading the whole file.
 *
 * The file header lists the position of each section but does not name a chip. NPU compilers
 * instead add a LiteRT build stamp near the start of each TFLite section they compile, and a file
 * can also hold sections that were left uncompiled. Every TFLite section must therefore be
 * sampled before the file can be called portable. Some published NPU files have no stamp, so the
 * NPU operator is also checked.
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

  val readPart = { start: Long, length: Int ->
    if (start + length <= head.size) head.copyOfRange(start.toInt(), start.toInt() + length) else read(start, length)
  }

  val sections = readSections(header, TFLITE_SECTION)
  if (sections.isEmpty()) throw IOException("LiteRT-LM file has no TFLite section")
  var compiled: ModelFileTarget.Compiled? = null
  var hasNpuCode = false
  var contextTokens: Int? = null
  for (section in sections) {
    val length = minOf(section.last - section.first, SECTION_SAMPLE_BYTES.toLong()).toInt()
    val sample = try {
      readPart(section.first, length)
    } catch (e: IOException) {
      // The chip decides if the file can run, so a failed read after it was found must not hide it.
      if (compiled != null || hasNpuCode) break else throw e
    }
    // A cut-off answer could hide the stamp, so it must not be taken for a portable file.
    if (sample.size < length && compiled == null && !hasNpuCode) throw IOException("LiteRT-LM section is incomplete")
    if (contextTokens == null) contextTokens = findContextTokens(sample)
    if (compiled == null) compiled = findStamp(sample)
    if (compiled == null && !hasNpuCode) hasNpuCode = sample.indexOf(NPU_OPERATOR_NAME) >= 0
    if (compiled != null && contextTokens != null) break
  }
  return when {
    compiled != null -> compiled.copy(contextTokens = contextTokens)
    hasNpuCode -> ModelFileTarget.UnnamedChip(contextTokens)
    else -> ModelFileTarget.Portable(readSuggestedContextTokens(header, readPart))
  }
}

/** The value is only a suggestion, so a file without it, or a failed read, must not fail the file check. */
private fun readSuggestedContextTokens(header: ByteArray, readPart: (Long, Int) -> ByteArray): Int? = try {
  readSections(header, METADATA_SECTION).firstOrNull()?.let { section ->
    val length = minOf(section.last - section.first, METADATA_SAMPLE_BYTES.toLong()).toInt()
    val metadata = CodedInputStream.newInstance(readPart(section.first, length))
    var tag = metadata.readTag()
    while (tag != 0 && tag != MAX_NUM_TOKENS_TAG) tag = if (metadata.skipField(tag)) metadata.readTag() else 0
    if (tag == 0) null else metadata.readInt32().takeIf { it > MIN_MAX_TOKENS }
  }
} catch (_: IOException) {
  null
}

/** Reads tables of a FlatBuffer. An invalid position throws [IndexOutOfBoundsException]. */
private class FlatBufferReader(bytes: ByteArray) {
  val buffer: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

  fun follow(position: Int) = position + buffer.getInt(position)

  fun field(table: Int, index: Int): Int? {
    val vtable = table - buffer.getInt(table)
    val entry = 4 + 2 * index
    if (entry >= buffer.getShort(vtable)) return null
    return buffer.getShort(vtable + entry).toInt().takeIf { it != 0 }?.let { table + it }
  }

  /** Returns the position of each element of a vector field with 4-byte elements. */
  fun elements(table: Int, index: Int, limit: Int = Int.MAX_VALUE): List<Int> {
    val vector = follow(field(table, index) ?: return emptyList())
    val count = buffer.getInt(vector)
    if (count < 0 || count > minOf(limit, (buffer.capacity() - vector) / 4)) throw IndexOutOfBoundsException()
    return List(count) { vector + 4 + 4 * it }
  }

  fun tables(table: Int, index: Int, limit: Int = Int.MAX_VALUE): List<Int> = elements(table, index, limit).map(::follow)

  fun hasPrefix(table: Int, index: Int, prefix: ByteArray): Boolean {
    val text = follow(field(table, index) ?: return false)
    return buffer.getInt(text) >= prefix.size && prefix.indices.all { buffer.get(text + 4 + it) == prefix[it] }
  }
}

/**
 * Returns the context size from the start of a TFLite section, or null if the section does not show it.
 *
 * The length of the KV cache is the context size. A file can hold signatures for several sizes, and
 * the runtime changes to a larger one when it needs to, so the largest one is the limit. The runtime
 * finds the limit in the same way.
 */
private fun findContextTokens(section: ByteArray): Int? = try {
  val reader = FlatBufferReader(section)
  val model = reader.follow(0)
  val subgraphs = reader.tables(model, 2)
  // The limits keep a damaged file from causing endless work.
  reader.tables(model, 7, limit = 256).flatMap { signature ->
    val subgraph = subgraphs[reader.field(signature, 4)?.let(reader.buffer::getInt) ?: 0]
    val tensors = reader.elements(subgraph, 0)
    reader.tables(signature, 0, limit = 1024).filter { reader.hasPrefix(it, 0, KV_CACHE_NAME) }.flatMap { input ->
      val tensor = reader.follow(tensors[reader.field(input, 1)?.let(reader.buffer::getInt) ?: 0])
      reader.elements(tensor, 0, limit = 8).map(reader.buffer::getInt)
    }
  }.maxOrNull()?.takeIf { it > MIN_MAX_TOKENS }
} catch (_: IndexOutOfBoundsException) {
  // The sample ends before the tables, or the section has another format.
  null
}

/** Returns the start and end offsets of the sections of one [type] in the FlatBuffer file header. */
private fun readSections(header: ByteArray, type: Int): List<LongRange> {
  val reader = FlatBufferReader(header)
  val buffer = reader.buffer
  try {
    val metadata = reader.follow(reader.field(reader.follow(0), 1) ?: throw IOException("LiteRT-LM header has no sections"))
    val sections = reader.follow(reader.field(metadata, 0) ?: throw IOException("LiteRT-LM header has no sections"))
    val count = buffer.getInt(sections)
    if (count !in 1..MAX_SECTIONS) throw IOException("Invalid LiteRT-LM section count")
    return (0 until count).mapNotNull { index ->
      val section = reader.follow(sections + 4 + 4 * index)
      if (reader.field(section, 3)?.let { buffer.get(it).toInt() } != type) return@mapNotNull null
      val begin = reader.field(section, 1)?.let(buffer::getLong) ?: 0
      val end = reader.field(section, 2)?.let(buffer::getLong) ?: 0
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
 * OlliteRT can use the NPU of Google Tensor, Qualcomm, and MediaTek chips, so a file for another chip
 * maker does not run even when it was compiled for this exact phone. A file for a Qualcomm chip also runs on
 * other chips with the same Hexagon version.
 */
internal fun ModelFileTarget.Compiled.runsOn(soc: String): Boolean = when (manufacturer.lowercase(Locale.ROOT)) {
  "google" -> chip.chipKey() == soc.chipKey()
  "qualcomm" -> hexagonNpuOf(chip)?.let { hexagonNpuOf(soc)?.canRunFilesFor(it) } == true
  "mediatek" -> hasMediaTekNpu(chip) && chip.equals(soc, ignoreCase = true)
  else -> false
}

/** Android reports "Tensor G5" where compiled files say "Tensor_G5". */
private fun String.chipKey(): String = lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

/** Chip name for people, such as "Tensor G5", "Snapdragon 8 Gen 3", or "Qualcomm QCS8275". */
internal val ModelFileTarget.Compiled.displayName: String
  get() {
    chipProductNameOf(chip)?.let { return it }
    val name = chipDisplayName(chip)
    val maker = if (manufacturer == "IntelOpenVINO") "Intel" else manufacturer
    return if (maker == "Google" || name.startsWith(maker, ignoreCase = true)) name else "$maker $name"
  }

/** Turns a chip ID such as "tensor g5", "sm8650", or "mt6886" into "Tensor G5", "Snapdragon 8 Gen 3", or "MT6886". */
internal fun chipDisplayName(id: String): String = chipProductNameOf(id) ?: id.split('_', ' ').filter { it.isNotEmpty() }.joinToString(" ") { word ->
  if (word.length <= 3 || word.any { it.isDigit() }) word.uppercase(Locale.ROOT)
  else word.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
}
