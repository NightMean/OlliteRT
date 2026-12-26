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

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.prefs.MIN_STORAGE_FOR_MODEL_INIT_BYTES
import com.ollitert.llm.server.data.prefs.bytesToMb
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * At the first load on the CPU, the runtime writes the packed weights to a cache file. That file is
 * about as large as the main part of the model. When the storage gets full during that write, the
 * runtime aborts the complete app, so the space must be checked before the load.
 */
object CpuWeightCache {
  private const val TAG = "OlliteRT.WeightCache"
  private const val MAGIC = "LITERTLM"
  private const val HEADER_END_OFFSET = 24
  private const val HEADER_START = 32
  private const val MAX_HEADER_BYTES = 1L shl 20
  private const val MAIN_PART_TYPE = "tf_lite_prefill_decode"

  /**
   * Returns an error text when the free storage is too small to load the model on [backend].
   * Vision and audio parts have their own, smaller caches: [hasMediaParts] keeps a reserve for them.
   */
  fun storageError(
    context: Context,
    backend: Backend,
    modelFile: File,
    cacheDir: File?,
    hasMediaParts: Boolean,
  ): String? {
    val missing = if (backend is Backend.CPU) missingBytes(modelFile, cacheDir ?: modelFile.parentFile) else null
    val required = when {
      missing == null -> MIN_STORAGE_FOR_MODEL_INIT_BYTES
      hasMediaParts -> missing + MIN_STORAGE_FOR_MODEL_INIT_BYTES
      else -> missing
    }
    val available = try {
      StatFs(Environment.getDataDirectory().path).availableBytes
    } catch (e: IllegalArgumentException) {
      Log.w(TAG, "Failed to read the free storage: ${e.message}")
      return null
    }
    if (available >= required) return null
    return context.getString(
      R.string.error_storage_insufficient,
      available.bytesToMb().toString(),
      required.bytesToMb().toString(),
    )
  }

  /**
   * The part of the cache that is not on the storage yet, or null for an unknown model format. The
   * runtime overwrites an incomplete or outdated cache, so the space of that file counts as free.
   */
  internal fun missingBytes(modelFile: File, cacheDir: File?): Long? {
    val mainPart = try {
      RandomAccessFile(modelFile, "r").use(::readHeader)?.let(::mainPartBytes)
    } catch (e: IOException) {
      Log.w(TAG, "Failed to read the header of ${modelFile.name}: ${e.message}")
      null
    } ?: return null
    val cacheName = "${modelFile.name}_${modelFile.lastModified() / 1000}_${modelFile.length()}.xnnpack_cache"
    return (mainPart - File(cacheDir, cacheName).length()).coerceAtLeast(0)
  }

  private fun readHeader(file: RandomAccessFile): ByteArray? {
    val start = ByteArray(HEADER_START)
    if (file.length() < HEADER_START) return null
    file.readFully(start)
    val end = ByteBuffer.wrap(start).order(ByteOrder.LITTLE_ENDIAN).getLong(HEADER_END_OFFSET)
    if (end !in HEADER_START + 1L..minOf(MAX_HEADER_BYTES, file.length())) return null
    return start + ByteArray(end.toInt() - HEADER_START).also(file::readFully)
  }

  /**
   * Reads the size of the main model part from the start of a `.litertlm` file: a fixed block of
   * 32 bytes, then a FlatBuffer with the list of all parts. Returns null for other formats.
   */
  internal fun mainPartBytes(header: ByteArray): Long? = try {
    if (header.decodeToString(0, MAGIC.length) != MAGIC) null else FlatBuffer(header).mainPartBytes()
  } catch (_: IndexOutOfBoundsException) {
    null
  }

  /** The numbers are the field positions in the LiteRT-LM header schema. */
  private class FlatBuffer(private val header: ByteArray) {
    private val buffer =
      ByteBuffer.wrap(header, HEADER_START, header.size - HEADER_START).slice().order(ByteOrder.LITTLE_ENDIAN)

    fun mainPartBytes(): Long? {
      val sections = table(table(target(0), 1) ?: return null, 0) ?: return null
      val main = elements(sections).firstOrNull { modelType(it).equals(MAIN_PART_TYPE, ignoreCase = true) } ?: return null
      val begin = buffer.getLong(field(main, 1) ?: return null)
      val end = buffer.getLong(field(main, 2) ?: return null)
      return (end - begin).takeIf { it > 0 }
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
