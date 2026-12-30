/*
 * Copyright 2025 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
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

package com.ollitert.llm.server.data.storage
import com.ollitert.llm.server.data.model.IMPORTS_DIR
import com.ollitert.llm.server.data.prefs.bytesToMb

import com.ollitert.llm.server.diagnostics.Log
import java.io.File

private const val TAG = "OlliteRT.Storage"

internal fun File.deleteModelDirectory(
  relativeDirectory: String,
  deleteDirectory: (File) -> Boolean = { it.deleteRecursively() },
): Boolean {
  val root = canonicalFile.toPath()
  val target = File(this, relativeDirectory).canonicalFile
  val path = target.toPath()
  require(path != root && path.startsWith(root)) { "Invalid model directory" }
  return !target.exists() || (deleteDirectory(target) && !target.exists())
}

/** The start of the name of each cache that the runtime writes for [modelFile]. */
internal fun runtimeCachePrefix(modelFile: File) = "${modelFile.name}_${modelFile.lastModified() / 1000}_${modelFile.length()}"

/** [runtimeCachePrefix], then a suffix of the runtime. */
private val RUNTIME_CACHE_NAME = Regex("""(.+\.litertlm)_(\d+)_(\d+)\D.*""")

/**
 * The runtime writes caches next to an imported model, up to the size of the model. Deletes the
 * ones whose model was deleted, renamed or replaced: the runtime never uses or deletes them.
 */
internal fun deleteOrphanedCaches(importsDir: File) {
  importsDir.listFiles()?.forEach { file ->
    val (modelName, modified, size) = RUNTIME_CACHE_NAME.matchEntire(file.name)?.destructured ?: return@forEach
    if (file.name.endsWith(".litertlm")) return@forEach
    val model = File(importsDir, modelName)
    if (model.length().toString() == size && (model.lastModified() / 1000).toString() == modified) return@forEach
    val bytes = file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    Log.i(TAG, "Deleting orphaned model cache: ${file.name} (${bytes.bytesToMb()}MB)")
    if (!file.deleteRecursively()) Log.w(TAG, "Failed to delete orphaned model cache: ${file.name}")
  }
}

/**
 * Deletes orphaned caches and stale .tmp files left by interrupted or crashed model imports to reclaim storage.
 * Safe to call on every app start — no-ops if the imports directory doesn't exist.
 */
fun cleanupStaleImportTmpFiles(externalFilesDir: File?) {
  try {
    val importsDir = File(externalFilesDir ?: return, IMPORTS_DIR)
    if (!importsDir.exists()) return
    deleteOrphanedCaches(importsDir)
    val tmpFiles = importsDir.listFiles { _, name -> name.endsWith(".tmp") } ?: return
    for (file in tmpFiles) {
      Log.i(TAG, "Cleaning up stale import temp file: ${file.name} (${file.length().bytesToMb()}MB)")
      file.delete()
    }
  } catch (e: Exception) {
    Log.w(TAG, "Failed to clean up stale import temp files", e)
  }
}

/**
 * Sanitizes a model filename by replacing characters that are unsafe on Android filesystems
 * with underscores.
 */
fun ensureValidFileName(fileName: String): String {
  return fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
}
