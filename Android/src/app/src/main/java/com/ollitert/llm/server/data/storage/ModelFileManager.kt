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
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelDownloadStatus
import com.ollitert.llm.server.data.model.ModelDownloadStatusType

import android.content.Context
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.R
import java.io.File
import java.io.IOException

private const val TAG = "OlliteRT.FileMgr"

/**
 * Manages model file operations: existence checks, downloads status,
 * deletion of model files and import directories.
 *
 * Separated from ModelManagerViewModel to isolate file system concerns
 * from download orchestration, UI state, and model initialization.
 */
class ModelFileManager(
  private val context: Context,
  private val externalFilesDir: File?,
) {

  /**
   * Delete stale .tmp files left by interrupted model imports.
   * Delegates to the data-layer function in ModelStorageUtils.kt.
   */
  fun cleanupStaleImportTmpFiles() {
    cleanupStaleImportTmpFiles(externalFilesDir)
  }

  private fun resolveInExternalFilesDir(fileName: String): File? {
    val root = try {
      externalFilesDir?.canonicalFile
    } catch (_: IOException) {
      return null
    } ?: return null
    if (fileName.isBlank()) return null
    val target = try {
      File(root, fileName).canonicalFile
    } catch (_: IOException) {
      return null
    }
    val rootPrefix = root.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
    return target.takeIf { it.path.startsWith(rootPrefix) }
  }

  fun isFileInExternalFilesDir(fileName: String): Boolean {
    return resolveInExternalFilesDir(fileName)?.exists() == true
  }

  fun deleteFileFromExternalFilesDir(fileName: String) {
    val file = resolveInExternalFilesDir(fileName) ?: return
    if (file.exists()) {
      file.delete()
    }
  }

  /**
   * Deletes files from the model imports directory whose canonical paths start with a given prefix.
   */
  fun deleteFilesFromImportDir(fileName: String) {
    val dir = context.getExternalFilesDir(null) ?: return
    val importsDir = try {
      File(dir, IMPORTS_DIR).canonicalFile
    } catch (_: IOException) {
      return
    }
    val importsPrefix = importsDir.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
    val prefixCanonicalPath = try {
      File(dir, fileName).canonicalPath
    } catch (_: IOException) {
      return
    }
    if (!prefixCanonicalPath.startsWith(importsPrefix)) return
    val filesToDelete =
      importsDir.listFiles { dirFile, name ->
        try {
          File(dirFile, name).canonicalPath.startsWith(prefixCanonicalPath, ignoreCase = true)
        } catch (_: IOException) {
          false
        }
      } ?: arrayOf()
    for (file in filesToDelete) {
      Log.d(TAG, "Deleting file: ${file.name}")
      // The caches of an embedding model are in a directory.
      file.deleteRecursively()
    }
  }

  fun renameImportedFile(oldFileName: String, newFileName: String): Boolean {
    val dir = context.getExternalFilesDir(null) ?: return false
    val importsDir = File(dir, IMPORTS_DIR)
    val oldFile = File(importsDir, oldFileName)
    val newFile = File(importsDir, newFileName)
    if (!oldFile.exists()) return false
    if (newFile.exists()) return false
    return oldFile.renameTo(newFile)
  }

  fun deleteDirFromExternalFilesDir(dir: String): Boolean = externalFilesDir?.deleteModelDirectory(dir) == true

  fun isModelPartiallyDownloaded(model: Model): Boolean {
    if (model.localModelFilePathOverride.isNotEmpty()) {
      return false
    }
    val tmpFilePath =
      model.getPath(context = context, fileName = "${model.downloadFileName}.$TMP_FILE_EXT")
    return File(tmpFilePath).exists()
  }

  fun isModelDownloaded(model: Model): Boolean {
    // The same catalog model can have been resolved to an older installed version already.
    model.latestModelFile?.let {
      model.version = it.commitHash
      model.downloadFileName = it.fileName
    }
    model.updatable = false

    // Check if the current (latest) version is downloaded.
    if (checkIfModelDownloaded(model, model.version)) return true

    // Check if any previous version from updatableModelFiles is on disk.
    for (updatableFile in model.updatableModelFiles) {
      if (updatableFile.commitHash.isEmpty()) continue
      if (checkIfModelDownloaded(model, updatableFile.commitHash, updatableFile.fileName)) {
        model.version = updatableFile.commitHash
        model.downloadFileName = updatableFile.fileName
        model.updatable = true
        model.applyUpdateHints(context.getString(R.string.config_hint_requires_model_update))
        return true
      }
    }

    return false
  }

  private fun checkIfModelDownloaded(
    model: Model,
    version: String,
    fileName: String = model.downloadFileName,
  ): Boolean {
    if (model.imported) return fileName.isNotEmpty() && isFileInExternalFilesDir(fileName)
    val modelRelativePath =
      listOf(model.normalizedName, version, fileName)
        .joinToString(File.separator)
    val downloadedFileExists =
      fileName.isNotEmpty() &&
        ((model.localModelFilePathOverride.isEmpty() &&
          isFileInExternalFilesDir(modelRelativePath)) ||
          (model.localModelFilePathOverride.isNotEmpty() &&
            File(model.localModelFilePathOverride).exists()))

    val unzippedDirectoryExists =
      model.isZip &&
        model.unzipDir.isNotEmpty() &&
        isFileInExternalFilesDir(
          listOf(model.normalizedName, version, model.unzipDir).joinToString(File.separator)
        )

    return downloadedFileExists || unzippedDirectoryExists
  }

  fun getModelDownloadStatus(model: Model): ModelDownloadStatus {
    Log.d(TAG, "Checking model ${model.name} download status...")

    if (model.localFileRelativeDirPathOverride.isNotEmpty()) {
      Log.d(TAG, "Model has localFileRelativeDirPathOverride set. Set status to SUCCEEDED")
      return ModelDownloadStatus(
        status = ModelDownloadStatusType.SUCCEEDED,
        receivedBytes = 0,
        totalBytes = 0,
      )
    }

    var status = ModelDownloadStatusType.NOT_DOWNLOADED
    var receivedBytes = 0L
    var totalBytes = 0L

    if (isModelDownloaded(model = model)) {
      status = ModelDownloadStatusType.SUCCEEDED
      Log.d(TAG, "${model.name} has been downloaded.")
    } else if (isModelPartiallyDownloaded(model = model)) {
      status = ModelDownloadStatusType.PARTIALLY_DOWNLOADED
      val tmpFilePath =
        model.getPath(context = context, fileName = "${model.downloadFileName}.$TMP_FILE_EXT")
      val tmpFile = File(tmpFilePath)
      receivedBytes = tmpFile.length()
      totalBytes = model.totalBytes
      Log.d(TAG, "${model.name} is partially downloaded. $receivedBytes/$totalBytes")
    } else {
      Log.d(TAG, "${model.name} has not been downloaded.")
    }

    return ModelDownloadStatus(
      status = status,
      receivedBytes = receivedBytes,
      totalBytes = totalBytes,
    )
  }
}
