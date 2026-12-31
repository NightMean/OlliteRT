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
import com.ollitert.llm.server.diagnostics.Log
import com.google.ai.edge.litertlm.Backend
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.prefs.MIN_STORAGE_FOR_MODEL_INIT_BYTES
import com.ollitert.llm.server.data.prefs.bytesToMb
import com.ollitert.llm.server.data.storage.runtimeCachePrefix
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * At the first load on the CPU, the runtime writes the packed weights to a cache file. That file is
 * about as large as the main part of the model. When the storage gets full during that write, the
 * runtime aborts the complete app, so the space must be checked before the load.
 */
object CpuWeightCache {
  private const val TAG = "OlliteRT.WeightCache"

  private const val CACHE_EXTENSION = ".xnnpack_cache"

  /** The main part of a chat model and of an embedding model, with the start of the cache suffix. */
  private val MAIN_PARTS = listOf("tf_lite_prefill_decode" to "", "tf_lite_text_encoder" to ".text_encoder")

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
    return freeStorageError(context, required)
  }

  /** The same for a speech model. It has several main parts, and only their caches are in [cacheDir]. */
  fun speechStorageError(context: Context, accelerator: String, modelFile: File, cacheDir: File?): String? {
    val missing = if (accelerator == Accelerator.CPU.label) missingSpeechBytes(modelFile, cacheDir) else null
    return freeStorageError(context, missing ?: MIN_STORAGE_FOR_MODEL_INIT_BYTES)
  }

  private fun freeStorageError(context: Context, required: Long): String? {
    val available = try {
      StatFs(Environment.getDataDirectory().path).availableBytes
    } catch (e: IllegalArgumentException) {
      Log.w(TAG, "Failed to read the free storage", e)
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
    val (mainPart, cacheSuffix) = readHeader(modelFile)?.let(::mainPart) ?: return null
    val cacheName = "${runtimeCachePrefix(modelFile)}$cacheSuffix$CACHE_EXTENSION"
    return (mainPart - File(cacheDir, cacheName).length()).coerceAtLeast(0)
  }

  internal fun missingSpeechBytes(modelFile: File, cacheDir: File?): Long? {
    val models = readHeader(modelFile)?.let(ModelFileHeader::tfliteBytes) ?: return null
    // The GPU has its caches in the same directory.
    val caches = cacheDir?.listFiles { file -> file.name.endsWith(CACHE_EXTENSION) }?.sumOf { it.length() } ?: 0
    return (models - caches).coerceAtLeast(0)
  }

  private fun readHeader(modelFile: File): ByteArray? = try {
    RandomAccessFile(modelFile, "r").use(ModelFileHeader::read)
  } catch (e: IOException) {
    Log.w(TAG, "Failed to read the header of ${modelFile.name}", e)
    null
  }

  /** The size of the main model part and its cache suffix, or null for other formats. */
  private fun mainPart(header: ByteArray): Pair<Long, String>? = MAIN_PARTS.firstNotNullOfOrNull { (type, suffix) ->
    ModelFileHeader.partRange(header, type)?.let { it.last + 1 - it.first to suffix }
  }

  internal fun mainPartBytes(header: ByteArray): Long? = mainPart(header)?.first
}
