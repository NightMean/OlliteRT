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
import com.ollitert.llm.server.data.model.Repository
import com.ollitert.llm.server.data.model.repoCacheFilename
import com.ollitert.llm.server.data.repository.ProtoDataStoreRepository

import android.content.Context
import android.net.Uri
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException

private const val TAG = "OlliteRT.ListImport"

/** [canRetry] is false when the same address would always give the same error. */
data class ModelListError(val message: String, val canRetry: Boolean = true)

/**
 * Handles model list import operations: URL fetch, file read, JSON validation,
 * disk cache persistence, and repository registration.
 *
 * Separated from ModelManagerViewModel to isolate I/O-heavy import logic
 * from UI state management and download orchestration.
 */
class ModelListImportManager(
  private val context: Context,
  private val protoDataStoreRepository: ProtoDataStoreRepository,
  private val allowlistLoader: AllowlistLoader,
) {

  /**
   * Import a model list from a URL. Returns an error or null on success.
   * Must be called from a background thread (performs network I/O).
   */
  suspend fun importFromUrl(url: String): ModelListError? {
    val normalizedUrl = url.trim().trimEnd('/')
    val parsed = try { java.net.URL(normalizedUrl) } catch (_: Exception) {
      return ModelListError(context.getString(R.string.import_model_list_error_invalid_url))
    }
    if (parsed.protocol != "https" && parsed.protocol != "http") {
      return ModelListError(context.getString(R.string.import_model_list_error_invalid_url))
    }
    val result = try {
      fetchBoundedResult(normalizedUrl, userAgent = "OlliteRT-ModelListImport")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to fetch model list from URL", e)
      null
    }
    if (result is FetchResult.PublicHttpRefused) {
      return ModelListError(context.getString(R.string.http_only_in_own_network), canRetry = false)
    }
    val body = (result as? FetchResult.Success)?.body
    if (body.isNullOrBlank()) return ModelListError(context.getString(R.string.import_model_list_error_fetch))
    return validateAndSave(body, repoUrl = normalizedUrl)?.let { ModelListError(it) }
  }

  /**
   * Import a model list from a content URI (file picker). Returns an error message or null on success.
   * Must be called from a background thread (performs file I/O).
   */
  suspend fun importFromUri(uri: Uri): String? {
    val fileSize = try {
      context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
    } catch (_: Exception) { 0L }
    if (fileSize > MAX_ALLOWLIST_RESPONSE_BYTES) {
      return context.getString(
        R.string.import_model_list_error_too_large,
        "${MAX_ALLOWLIST_RESPONSE_BYTES / 1024 / 1024}MB",
      )
    }
    val body = try {
      val inputStream = context.contentResolver.openInputStream(uri)
      if (inputStream == null) {
        null
      } else {
        // Content providers may report statSize == -1 for streamed/virtual files; enforce a hard
        // byte cap while reading so oversized inputs cannot exhaust heap memory.
        val bytes = inputStream.use { it.readBoundedBytes(MAX_ALLOWLIST_RESPONSE_BYTES) }
          ?: return context.getString(
            R.string.import_model_list_error_too_large,
            "${MAX_ALLOWLIST_RESPONSE_BYTES / 1024 / 1024}MB",
          )
        bytes.toString(Charsets.UTF_8)
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read model list file", e)
      return context.getString(R.string.import_model_list_error_read)
    }
    if (body.isNullOrBlank()) return context.getString(R.string.import_model_list_error_empty)
    return validateAndSave(body, repoUrl = "")
  }

  /**
   * Migrate legacy single-file disk cache to per-repo filename format.
   * Safe to call multiple times — no-ops if already migrated.
   */
  fun migrateDiskCacheIfNeeded() {
    val dir = context.getExternalFilesDir(null) ?: return
    migrateLegacyAllowlistCache(dir)
  }

  private suspend fun validateAndSave(body: String, repoUrl: String): String? {
    val allowlist: ModelAllowlist
    try {
      allowlist = ModelAllowlistJson.decode(body)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to parse model list JSON", e)
      return context.getString(R.string.import_model_list_error_invalid_json)
    }

    if (allowlist.models.isEmpty()) return context.getString(R.string.import_model_list_error_no_models)

    if (allowlist.schemaVersion > ModelAllowlist.SUPPORTED_SCHEMA_VERSION) {
      return context.getString(R.string.import_model_list_error_newer_version)
    }

    if (allowlist.hasOnlyRefusedDownloads()) return context.getString(R.string.model_list_http_refused)

    val repoId = UUID.randomUUID().toString()
    val cacheFilename = repoCacheFilename(repoId)
    allowlistLoader.saveToDisk(body, cacheFilename)
    if (allowlistLoader.readFromDiskCache(cacheFilename) == null) {
      Log.w(TAG, "Disk cache write failed for imported model list")
      return context.getString(R.string.import_model_list_error_read)
    }
    val repoName = allowlist.sourceName.ifEmpty {
      context.getString(R.string.import_model_list_default_name)
    }
    try {
      protoDataStoreRepository.addRepository(
        Repository(
          id = repoId,
          url = repoUrl,
          enabled = true,
          isBuiltIn = false,
          contentVersion = allowlist.contentVersion,
          lastRefreshMs = System.currentTimeMillis(),
          lastError = "",
          name = repoName,
          description = allowlist.sourceDescription,
          iconUrl = allowlist.sourceIconUrl,
          modelCount = allowlist.models.size,
        )
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // An uncaught storage error would end the process, and the server with it.
      Log.e(TAG, "Failed to save the imported model list", e)
      context.getExternalFilesDir(null)?.let { java.io.File(it, cacheFilename).delete() }
      return context.getString(R.string.import_model_list_error_read)
    }
    Log.d(TAG, "Imported model list as repo '$repoName' ($repoId) with ${allowlist.models.size} models")
    return null
  }
}


/**
 * Reads at most [maxBytes] bytes from this stream. Returns null if the stream exceeds [maxBytes]
 * without buffering unbounded data into memory.
 */
internal fun InputStream.readBoundedBytes(maxBytes: Long): ByteArray? {
  require(maxBytes >= 0)
  val output = ByteArrayOutputStream()
  val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
  var total = 0L
  while (true) {
    val read = read(buffer)
    if (read == -1) return output.toByteArray()
    total += read
    if (total > maxBytes) return null
    output.write(buffer, 0, read)
  }
}

/**
 * Migrate the legacy single-file allowlist cache to per-repo naming.
 *
 * Single shared implementation - the two previous copies had already drifted:
 * one gave up on a failed rename, the other fell back to copy+delete. This
 * version keeps the copy+delete fallback (handles locked targets and
 * cross-volume renames). Safe to call repeatedly: no-ops when already migrated
 * or when there is nothing to migrate.
 *
 * @return true when a migration was performed, false when not needed or failed.
 */
internal fun migrateLegacyAllowlistCache(externalFilesDir: File): Boolean {
  val officialFile = File(externalFilesDir, MODEL_ALLOWLIST_OFFICIAL_FILENAME)
  val legacyFile = File(externalFilesDir, MODEL_ALLOWLIST_FILENAME)
  if (officialFile.exists() || !legacyFile.exists()) return false
  if (legacyFile.renameTo(officialFile)) {
    Log.d(TAG, "Migrated disk cache: $MODEL_ALLOWLIST_FILENAME -> $MODEL_ALLOWLIST_OFFICIAL_FILENAME")
    return true
  }
  Log.w(TAG, "Legacy cache rename failed - falling back to copy+delete")
  return try {
    legacyFile.copyTo(officialFile, overwrite = true)
    legacyFile.delete()
    Log.d(TAG, "Migrated disk cache via copy+delete")
    true
  } catch (e: Exception) {
    Log.e(TAG, "Failed to migrate legacy allowlist cache", e)
    false
  }
}
