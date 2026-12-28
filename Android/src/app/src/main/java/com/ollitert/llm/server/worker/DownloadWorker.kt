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

package com.ollitert.llm.server.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.describeError
import com.ollitert.llm.server.diagnostics.stackTraceOf
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.ollitert.llm.server.MainActivity
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.createDirectories
import com.ollitert.llm.server.common.isCausedByFullStorage
import com.ollitert.llm.server.data.storage.DOWNLOAD_FOREGROUND_UPDATE_INTERVAL_MS
import com.ollitert.llm.server.data.storage.DOWNLOAD_PROGRESS_UPDATE_INTERVAL_MS
import com.ollitert.llm.server.data.storage.DOWNLOAD_SPEED_ROLLING_BUFFER_SIZE
import com.ollitert.llm.server.data.allowlist.isHuggingFaceUrl
import com.ollitert.llm.server.data.allowlist.isSafePathSegment
import com.ollitert.llm.server.data.allowlist.configuredHfTokenOrNull
import com.ollitert.llm.server.data.allowlist.readErrorPrefix
import com.ollitert.llm.server.data.allowlist.modelScopeSiteForUrl
import com.ollitert.llm.server.data.allowlist.ModelScopeSite
import com.ollitert.llm.server.data.allowlist.ModelScopeRateLimitException
import com.ollitert.llm.server.data.allowlist.PublicHttpException
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.storage.DOWNLOAD_UNZIP_BUFFER_SIZE
import com.ollitert.llm.server.data.storage.KEY_MODEL_COMMIT_HASH
import com.ollitert.llm.server.data.storage.KEY_MODELSCOPE_ACCESS_DENIED_SITE
import com.ollitert.llm.server.data.storage.KEY_MODEL_DOWNLOAD_ERROR_MESSAGE
import com.ollitert.llm.server.data.storage.KEY_MODEL_DOWNLOAD_FILE_NAME
import com.ollitert.llm.server.data.storage.KEY_MODEL_DOWNLOAD_MODEL_DIR
import com.ollitert.llm.server.data.storage.KEY_MODEL_DOWNLOAD_RATE
import com.ollitert.llm.server.data.storage.KEY_MODEL_DOWNLOAD_RECEIVED_BYTES
import com.ollitert.llm.server.data.storage.KEY_MODEL_EXTRA_DATA_DOWNLOAD_FILE_NAMES
import com.ollitert.llm.server.data.storage.KEY_MODEL_EXTRA_DATA_URLS
import com.ollitert.llm.server.data.storage.KEY_MODEL_IS_ZIP
import com.ollitert.llm.server.data.storage.KEY_MODEL_NAME
import com.ollitert.llm.server.data.storage.KEY_MODEL_SOURCE
import com.ollitert.llm.server.data.repository.DiscoveredModelsRepository
import com.ollitert.llm.server.data.repository.isDownloadRegistered
import com.ollitert.llm.server.data.prefs.DefaultModelGuard
import com.ollitert.llm.server.data.storage.KEY_MODEL_START_UNZIPPING
import com.ollitert.llm.server.data.storage.KEY_MODEL_STAGE_UPDATE
import com.ollitert.llm.server.data.storage.KEY_MODEL_UPDATE_IN_PLACE
import com.ollitert.llm.server.data.storage.KEY_MODEL_TOTAL_BYTES
import com.ollitert.llm.server.data.storage.KEY_MODEL_FILE_BYTES
import com.ollitert.llm.server.data.storage.KEY_MODEL_EXTRA_FILE_BYTES
import com.ollitert.llm.server.data.storage.KEY_MODEL_UNZIPPED_DIR
import com.ollitert.llm.server.data.storage.KEY_MODEL_URL
import com.ollitert.llm.server.data.storage.ModelDownloadLocks
import com.ollitert.llm.server.data.storage.TMP_EXTRACT_EXT
import com.ollitert.llm.server.data.storage.TMP_FILE_EXT
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

private const val TAG = "OlliteRT.Download"
private const val HTTP_RANGE_NOT_SATISFIABLE = 416
internal const val MAX_ZIP_ENTRIES = 1_000
internal const val MIN_ZIP_UNCOMPRESSED_LIMIT_BYTES = 4L * 1024 * 1024 * 1024
internal const val MAX_ZIP_UNCOMPRESSED_BYTES = 16L * 1024 * 1024 * 1024

internal fun maxZipUncompressedBytes(archiveSize: Long): Long {
  val safeSize = archiveSize.coerceAtLeast(0L)
  val scaled = if (safeSize > MAX_ZIP_UNCOMPRESSED_BYTES / 10L) MAX_ZIP_UNCOMPRESSED_BYTES else safeSize * 10L
  return scaled.coerceIn(MIN_ZIP_UNCOMPRESSED_LIMIT_BYTES, MAX_ZIP_UNCOMPRESSED_BYTES)
}

internal class UnsafeDownloadPathException(message: String) : IOException(message)

/**
 * Resolves [segments] under [root] and verifies the canonical target lies strictly inside [root].
 * Throws [UnsafeDownloadPathException] (an [IOException]) if the path equals [root] or escapes it.
 */
internal fun requireContainedFile(root: File, vararg segments: String): File {
  val rootCanonical = root.canonicalFile
  val rootPrefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
  var current = rootCanonical
  for (segment in segments) {
    if (segment.isNotEmpty()) {
      current = File(current, segment)
    }
  }
  val resolved = current.canonicalFile
  if (!resolved.path.startsWith(rootPrefix)) {
    throw UnsafeDownloadPathException("Download path escapes target directory")
  }
  return resolved
}

/**
 * Validates that every download input segment is a safe single path component and resolves
 * strictly inside [externalFilesDir]. Returns the canonical model directory.
 */
internal fun validateDownloadPaths(
  externalFilesDir: File,
  modelDir: String,
  version: String,
  fileNames: List<String>,
  extractedDirectory: String? = null,
): File {
  if (!isSafePathSegment(modelDir)) {
    throw UnsafeDownloadPathException("Unsafe model directory segment")
  }
  if (version.isNotEmpty() && !isSafePathSegment(version)) {
    throw UnsafeDownloadPathException("Unsafe model version segment")
  }
  val modelDirectory = requireContainedFile(externalFilesDir, modelDir)
  val versionDir = if (version.isEmpty()) modelDirectory else requireContainedFile(modelDirectory, version)
  // Confirm versionDir stays strictly inside externalFilesDir as well.
  requireContainedFile(externalFilesDir, modelDir, version)
  for (name in fileNames) {
    if (!isSafePathSegment(name)) {
      throw UnsafeDownloadPathException("Unsafe download file name")
    }
    requireContainedFile(versionDir, name)
    requireContainedFile(externalFilesDir, modelDir, version, name)
  }
  if (extractedDirectory != null) {
    if (!isSafePathSegment(extractedDirectory)) {
      throw UnsafeDownloadPathException("Unsafe extraction directory name")
    }
    requireContainedFile(versionDir, extractedDirectory)
    requireContainedFile(externalFilesDir, modelDir, version, extractedDirectory)
  }
  return modelDirectory
}

internal suspend fun extractZipArchive(
  archive: File,
  destination: File,
  maxEntries: Int = MAX_ZIP_ENTRIES,
  maxTotalBytes: Long = maxZipUncompressedBytes(archive.length()),
) {
  val staging = File("${destination.absolutePath}.$TMP_EXTRACT_EXT")
  if (staging.exists()) staging.deleteRecursively()
  if (!staging.mkdirs()) throw IOException("Could not create archive extraction directory")
  try {
    val parent = staging.canonicalPath + File.separator
    var entryCount = 0
    var totalUncompressedBytes = 0L
    val buffer = ByteArray(DOWNLOAD_UNZIP_BUFFER_SIZE)
    ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { input ->
      var entry: ZipEntry? = input.nextEntry
      while (entry != null) {
        currentCoroutineContext().ensureActive()
        if (++entryCount > maxEntries) {
          throw SecurityException("Zip archive exceeds maximum entry count ($maxEntries)")
        }
        val target = File(staging, entry.name).canonicalFile
        if (!target.path.startsWith(parent)) throw SecurityException("Zip entry outside target directory")
        if (entry.isDirectory) {
          target.mkdirs()
        } else {
          target.parentFile?.mkdirs()
          FileOutputStream(target).use { output ->
            while (true) {
              currentCoroutineContext().ensureActive()
              val bytesRead = input.read(buffer)
              if (bytesRead == -1) break
              totalUncompressedBytes += bytesRead
              // Measure actual decompressed bytes while streaming rather than trusting entry.size.
              if (totalUncompressedBytes > maxTotalBytes) {
                throw SecurityException("Zip archive exceeds maximum uncompressed size")
              }
              output.write(buffer, 0, bytesRead)
            }
          }
        }
        input.closeEntry()
        entry = input.nextEntry
      }
    }
    currentCoroutineContext().ensureActive()
    finalizeDownloadedDirectory(staging, destination)
  } finally {
    if (staging.exists()) staging.deleteRecursively()
  }
  archive.delete()
}

private sealed interface DownloadOutcome {
  data object Completed : DownloadOutcome
  data class Failed(val output: Data = Data.EMPTY, val cause: Exception? = null) : DownloadOutcome
}

private class DownloadFile(val url: String, val fileName: String, val expectedBytes: Long)

/** Without the error itself, because the system log would show its text with the secrets of signed links. */
private fun logDownloadFailure(operation: String, error: Exception) =
  Log.e(TAG, "$operation: ${describeError(error)}\n${stackTraceOf(error)}")

private class InvalidArtifactException(val problem: ArtifactProblem) : IOException("Invalid downloaded artifact: $problem")

private class HttpErrorException(
  val statusCode: Int,
  val isRepoNotFound: Boolean = false,
  val isModelScope: Boolean = false,
) : IOException("HTTP error code: $statusCode")

private const val FOREGROUND_NOTIFICATION_CHANNEL_ID = "model_download_channel_foreground"
private var channelCreated = false

// A complete file that could not get its final name stays for the next try.
internal fun isStorageFull(error: Exception): Boolean =
  error !is DownloadFinalizationException && error.isCausedByFullStorage()

@HiltWorker
class DownloadWorker @AssistedInject internal constructor(
  @Assisted context: Context,
  @Assisted params: WorkerParameters,
  private val completionNotifier: DownloadCompletionNotifier,
  private val discoveredModelsRepository: DiscoveredModelsRepository,
) : CoroutineWorker(context, params) {
  private val externalFilesDir = context.getExternalFilesDir(null)

  private val notificationManager =
    context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

  // Unique notification id.
  private val notificationId: Int = params.id.hashCode()

  init {
    if (!channelCreated) {
      // Create a notification channel for showing notifications for model downloading progress.
      val channel =
        NotificationChannel(
            FOREGROUND_NOTIFICATION_CHANNEL_ID,
            applicationContext.getString(R.string.notif_channel_download_worker_name),
            // Make it silent.
            NotificationManager.IMPORTANCE_LOW,
          )
          .apply { description = applicationContext.getString(R.string.notif_channel_download_worker_desc) }
      notificationManager?.createNotificationChannel(channel)
      channelCreated = true
    }
  }

  override suspend fun doWork(): Result {
    val modelName = inputData.getString(KEY_MODEL_NAME) ?: "Model"
    Log.noteWithState(TAG, "Download started: $modelName, ${inputData.getLong(KEY_MODEL_TOTAL_BYTES, 0L)} bytes, attempt ${runAttemptCount + 1}")
    val outcome = try {
      ModelDownloadLocks.withModel(modelName) { download(modelName) }
    } catch (e: CancellationException) {
      val reason = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ", WorkManager stop reason $stopReason" else ""
      Log.note(TAG, "Download stopped: $modelName$reason")
      throw e
    } catch (e: Exception) {
      logDownloadFailure("Model download did not complete", e)
      DownloadOutcome.Failed(workDataOf(KEY_MODEL_DOWNLOAD_ERROR_MESSAGE to applicationContext.getString(R.string.error_unknown)), e)
    }
    currentCoroutineContext().ensureActive()
    when (outcome) {
      DownloadOutcome.Completed -> Log.note(TAG, "Download finished: $modelName")
      is DownloadOutcome.Failed -> reportFailure(modelName, outcome)
    }
    if (!isStopped) completionNotifier.post(modelName, succeeded = outcome == DownloadOutcome.Completed)
    return when (outcome) {
      DownloadOutcome.Completed -> Result.success()
      is DownloadOutcome.Failed -> Result.failure(outcome.output)
    }
  }

  private fun reportFailure(modelName: String, failure: DownloadOutcome.Failed) {
    val message = failure.output.getString(KEY_MODEL_DOWNLOAD_ERROR_MESSAGE) ?: failure.output.getString("error") ?: applicationContext.getString(R.string.error_unknown)
    RequestLogStore.addEvent(
      "Download failed: $modelName: $message",
      level = LogLevel.ERROR,
      modelName = modelName,
      category = EventCategory.MODEL,
      body = listOfNotNull(
        failure.cause?.let { "cause: ${describeError(it)}" },
        "size: ${inputData.getLong(KEY_MODEL_TOTAL_BYTES, 0L)} bytes",
        "free storage: ${externalFilesDir?.usableSpace} bytes",
      ).joinToString("\n"),
    )
  }

  private suspend fun download(modelName: String): DownloadOutcome {
    val fileUrl = inputData.getString(KEY_MODEL_URL)
    val version = inputData.getString(KEY_MODEL_COMMIT_HASH)
      ?: return DownloadOutcome.Failed(workDataOf("error" to "Missing commit hash in download input"))
    val fileName = inputData.getString(KEY_MODEL_DOWNLOAD_FILE_NAME)
    val modelDir = inputData.getString(KEY_MODEL_DOWNLOAD_MODEL_DIR)
      ?: return DownloadOutcome.Failed(workDataOf("error" to "Missing model directory in download input"))
    val isZip = inputData.getBoolean(KEY_MODEL_IS_ZIP, false)
    val stageUpdate = inputData.getBoolean(KEY_MODEL_STAGE_UPDATE, false)
    val updateInPlace = inputData.getBoolean(KEY_MODEL_UPDATE_IN_PLACE, false)
    val unzippedDir = inputData.getString(KEY_MODEL_UNZIPPED_DIR)
    val extraDataFileUrls = inputData.getString(KEY_MODEL_EXTRA_DATA_URLS)?.split(",") ?: listOf()
    val extraDataFileNames =
      inputData.getString(KEY_MODEL_EXTRA_DATA_DOWNLOAD_FILE_NAMES)?.split(",") ?: listOf()
    val totalBytes = inputData.getLong(KEY_MODEL_TOTAL_BYTES, 0L)
    // Older persisted WorkManager requests have no per-file sizes.
    val fileBytes = inputData.getLong(
      KEY_MODEL_FILE_BYTES,
      if (extraDataFileUrls.isEmpty()) totalBytes else 0L,
    )
    val extraFileBytes = inputData.getString(KEY_MODEL_EXTRA_FILE_BYTES)?.split(",") ?: emptyList()
    val hfAccess = huggingFaceDownloadAccess(inputData)

    return withContext(Dispatchers.IO) {
      if (fileUrl == null || fileName == null) {
        DownloadOutcome.Failed()
      } else if (externalFilesDir == null) {
        DownloadOutcome.Failed(workDataOf("error" to "External storage unavailable"))
      } else {
        // A stale activity can enqueue work after another activity removes the import.
        // The worker holds the same model lock as removal while checking the registry.
        val registered = try {
          discoveredModelsRepository.isDownloadRegistered(inputData.getString(KEY_MODEL_SOURCE), modelName)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.e(TAG, "Could not verify the registered download", e)
          return@withContext DownloadOutcome.Failed(
            workDataOf(KEY_MODEL_DOWNLOAD_ERROR_MESSAGE to applicationContext.getString(R.string.repository_imports_error)),
          )
        }
        if (!registered) {
          return@withContext DownloadOutcome.Failed(
            workDataOf(KEY_MODEL_DOWNLOAD_ERROR_MESSAGE to applicationContext.getString(R.string.repository_download_not_registered)),
          )
        }
        // Track all .tmp files created during this download session so we can
        // clean them up if the failure is disk-space related (see catch block).
        val createdTmpFiles: MutableList<File> = mutableListOf()
        return@withContext try {
          // Set the worker as a foreground service immediately.
          showProgressNotification(progress = 0, modelName = modelName)

          // Collect data for all files.
          if (extraDataFileUrls.size != extraDataFileNames.size) {
            throw UnsafeDownloadPathException("Mismatched extra data file metadata")
          }
          val allFiles: MutableList<DownloadFile> = mutableListOf()
          allFiles.add(DownloadFile(url = fileUrl, fileName = fileName, expectedBytes = fileBytes))
          for (index in extraDataFileUrls.indices) {
            allFiles.add(
              DownloadFile(url = extraDataFileUrls[index], fileName = extraDataFileNames[index],
                expectedBytes = extraFileBytes.getOrNull(index)?.toLongOrNull() ?: 0L)
            )
          }
          Log.d(TAG, "Starting download of ${allFiles.size} file(s)")

          val extractedDirectory = unzippedDir?.takeIf { isZip && it.isNotEmpty() }
          val modelDirectory = validateDownloadPaths(
            externalFilesDir = externalFilesDir,
            modelDir = modelDir,
            version = version,
            fileNames = allFiles.map { it.fileName },
            extractedDirectory = extractedDirectory,
          )
          val update = if (stageUpdate) ModelUpdateFiles(modelDirectory, version, updateInPlace) else null
          if (update?.isPublished(fileName, extractedDirectory, extraDataFileNames) == true) {
            DefaultModelGuard.finishRemoval(modelName, true)
            return@withContext DownloadOutcome.Completed
          }
          val outputDir = update?.stagingDirectory ?: File(modelDirectory, version)
          // Verify staging/output directory stays strictly inside externalFilesDir before creating it.
          val externalRoot = externalFilesDir.canonicalFile
          val externalPrefix = externalRoot.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
          if (!outputDir.canonicalFile.path.startsWith(externalPrefix)) {
            throw UnsafeDownloadPathException("Download output directory escapes external files directory")
          }
          createDirectories(outputDir)

          // Sequential download -- parallel would speed up multi-file models but complicates progress tracking
          var downloadedBytes = 0L
          val bytesReadSizeBuffer: MutableList<Long> = mutableListOf()
          val bytesReadLatencyBuffer: MutableList<Long> = mutableListOf()
          for (file in allFiles) {
            val originalFile = requireContainedFile(outputDir, file.fileName)
            if (update != null && originalFile.isFile && validateDownloadedArtifact(originalFile, file.expectedBytes) == null) {
              downloadedBytes += originalFile.length()
              continue
            }
            val url = URL(file.url)

            // Read the tmp file and see if it is partially downloaded.
            val outputTmpFile = requireContainedFile(outputDir, "${file.fileName}.$TMP_FILE_EXT")
            createdTmpFiles.add(outputTmpFile)
            // The process can end between the last byte and the rename. A server answers a
            // request for the bytes after the end with an error, so do not ask it.
            if (file.expectedBytes > 0 && outputTmpFile.length() >= file.expectedBytes) {
              if (validateDownloadedArtifact(outputTmpFile, file.expectedBytes) == null) {
                currentCoroutineContext().ensureActive()
                finalizeDownloadedFile(outputTmpFile, originalFile)
                downloadedBytes += originalFile.length()
                continue
              }
              if (!outputTmpFile.delete()) Log.w(TAG, "Could not remove invalid staging file: ${outputTmpFile.name}")
            }
            val outputFileBytes = outputTmpFile.length()

            val originalSite = modelScopeSiteForUrl(file.url)
            // Resolve the current site token at execution time, including resumed work.
            val siteToken = originalSite?.let {
              ServerPrefs.getModelScopeToken(applicationContext, it == ModelScopeSite.INTERNATIONAL).trim().takeIf(String::isNotEmpty)
            }
            val connection = when {
              originalSite != null -> openModelScopeDownloadConnection(url, siteToken, outputFileBytes)
              isHuggingFaceUrl(file.url) -> openHuggingFaceDownloadConnection(url, outputFileBytes, hfAccess, getToken = {
                configuredHfTokenOrNull(ServerPrefs.getHfToken(applicationContext))
              })
              else -> openDirectDownloadConnection(url, outputFileBytes)
            }
            try {
              Log.d(TAG, "response code: ${connection.responseCode}")

              if (
                connection.responseCode == HttpURLConnection.HTTP_OK ||
                  connection.responseCode == HttpURLConnection.HTTP_PARTIAL
              ) {
                val contentRange = connection.getHeaderField("Content-Range")

                if (contentRange != null) {
                  // Parse the Content-Range header
                  val rangeParts = contentRange.substringAfter("bytes ").split("/")
                  val byteRange = rangeParts[0].split("-")
                  val startByte = byteRange.getOrNull(0)?.toLongOrNull()
                    ?: throw IOException("Invalid start offset in Content-Range")
                  val endByte = byteRange.getOrNull(1)?.toLongOrNull()
                    ?: throw IOException("Invalid end offset in Content-Range")

                  Log.d(
                    TAG,
                    "Content-Range offsets: $startByte to $endByte",
                  )

                  // Validate that the server resumed from where we left off
                  if (startByte != outputFileBytes) {
                    Log.w(TAG, "Content-Range start ($startByte) != local file size ($outputFileBytes) — restarting from scratch")
                    outputTmpFile.delete()
                    throw IOException("Resume mismatch: server offset $startByte != local $outputFileBytes")
                  }

                  downloadedBytes += startByte
                } else {
                  Log.d(TAG, "Download starts from beginning.")
                  if (outputTmpFile.exists()) {
                    outputTmpFile.delete()
                  }
                }
              } else {
                val repoNotFound = originalSite == null &&
                  connection.readErrorPrefix()?.contains("Repository Not Found", ignoreCase = true) == true
                Log.w(TAG, "Download failed: HTTP ${connection.responseCode}")
                // The partial file does not match the file on the server. The next try starts again.
                if (connection.responseCode == HTTP_RANGE_NOT_SATISFIABLE) outputTmpFile.delete()
                throw HttpErrorException(connection.responseCode, isRepoNotFound = repoNotFound, isModelScope = originalSite != null)
              }

              val appendMode = outputTmpFile.exists() && outputTmpFile.length() > 0
              connection.inputStream.use { inputStream ->
              FileOutputStream(outputTmpFile, appendMode).use { outputStream ->

               val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
               var bytesRead: Int
               var lastSetProgressTs: Long = 0
               var lastForegroundUpdateTs: Long = 0
               var deltaBytes = 0L
              while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                currentCoroutineContext().ensureActive()
                outputStream.write(buffer, 0, bytesRead)
                downloadedBytes += bytesRead
                deltaBytes += bytesRead

                // Report progress every 200 ms.
                val curTs = SystemClock.elapsedRealtime()
                if (curTs - lastSetProgressTs > DOWNLOAD_PROGRESS_UPDATE_INTERVAL_MS) {
                  // Calculate download rate.
                  var bytesPerMs = 0f
                  if (lastSetProgressTs != 0L) {
                    if (bytesReadSizeBuffer.size == DOWNLOAD_SPEED_ROLLING_BUFFER_SIZE) {
                      bytesReadSizeBuffer.removeAt(0)
                    }
                    bytesReadSizeBuffer.add(deltaBytes)
                    if (bytesReadLatencyBuffer.size == DOWNLOAD_SPEED_ROLLING_BUFFER_SIZE) {
                      bytesReadLatencyBuffer.removeAt(0)
                    }
                    bytesReadLatencyBuffer.add(curTs - lastSetProgressTs)
                    deltaBytes = 0L
                    bytesPerMs = bytesReadSizeBuffer.sum().toFloat() / bytesReadLatencyBuffer.sum()
                  }

                  setProgress(
                    Data.Builder()
                      .putLong(KEY_MODEL_DOWNLOAD_RECEIVED_BYTES, downloadedBytes)
                      .putLong(KEY_MODEL_DOWNLOAD_RATE, (bytesPerMs * 1000).toLong())
                      .build()
                  )
                  // setForeground re-posts the foreground notification; doing it on
                  // every progress tick (~200ms) churns the notification for no
                  // benefit. The worker is already in foreground state — refresh
                  // the visible progress far less often.
                  if (curTs - lastForegroundUpdateTs > DOWNLOAD_FOREGROUND_UPDATE_INTERVAL_MS) {
                    lastForegroundUpdateTs = curTs
                    showProgressNotification(
                      progress = if (totalBytes > 0) (downloadedBytes * 100 / totalBytes).toInt() else 0,
                      modelName = modelName,
                    )
                  }
                  Log.d(TAG, "downloadedBytes: $downloadedBytes")
                  lastSetProgressTs = curTs
                }
              }

              } }
            } finally {
              connection.disconnect()
            }

            val problem = validateDownloadedArtifact(outputTmpFile, file.expectedBytes)
            if (problem != null) {
              if (!outputTmpFile.delete()) Log.w(TAG, "Could not remove invalid staging file: ${outputTmpFile.name}")
              throw InvalidArtifactException(problem)
            }

            // Same-directory atomic replacement preserves a previous valid file
            // if finalization fails and keeps the staging file resumable.
            currentCoroutineContext().ensureActive()
            finalizeDownloadedFile(outputTmpFile, originalFile)
            Log.d(TAG, "Download done")

          }
          if (extractedDirectory != null) {
            setProgress(Data.Builder().putBoolean(KEY_MODEL_START_UNZIPPING, true).build())
            extractDownloadedModel(
              requireContainedFile(outputDir, fileName),
              requireContainedFile(outputDir, extractedDirectory),
            )
          }
          currentCoroutineContext().ensureActive()
          update?.publish(extractedDirectory ?: fileName, extraDataFileNames)
          // The worker holds the model lock; a successful download makes a
          // previously interrupted removal's model usable as a default again.
          DefaultModelGuard.finishRemoval(modelName, true)
          DownloadOutcome.Completed
        } catch (e: CancellationException) {
          throw e
        } catch (e: SecurityException) {
          logDownloadFailure("Download blocked by a security check", e)

          for (tmpFile in createdTmpFiles) {
            if (tmpFile.exists()) {
              tmpFile.delete()
              Log.i(TAG, "Deleted partial download after zip security error: ${tmpFile.name}")
            }
          }

          DownloadOutcome.Failed(
            Data.Builder().putString(
              KEY_MODEL_DOWNLOAD_ERROR_MESSAGE,
              applicationContext.getString(R.string.download_error_zip_corrupted)
            ).build(),
            e,
          )
        } catch (e: IOException) {
          logDownloadFailure("Download I/O failed", e)

          val isDiskFull = isStorageFull(e)
          if (isDiskFull) deletePartialFiles(createdTmpFiles)

          val errorMessage = if (isDiskFull) {
            applicationContext.getString(R.string.download_error_disk_full)
          } else {
            when (e) {
              is InvalidArtifactException -> applicationContext.getString(
                if (e.problem == ArtifactProblem.HTML) R.string.download_error_html else R.string.download_error_size_mismatch
              )
              is DownloadFinalizationException ->
                applicationContext.getString(R.string.download_error_finalize)
              is PublicHttpException -> applicationContext.getString(R.string.http_only_in_own_network)
              is ModelScopeRateLimitException -> applicationContext.getString(R.string.modelscope_rate_limited)
              is ModelScopeDownloadAccessException -> applicationContext.getString(R.string.modelscope_access_denied)
              is HttpErrorException -> when {
                e.isRepoNotFound -> applicationContext.getString(R.string.download_error_not_found)
                e.statusCode == HttpURLConnection.HTTP_NOT_FOUND -> applicationContext.getString(R.string.download_error_not_found)
                e.isModelScope && (e.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED || e.statusCode == HttpURLConnection.HTTP_FORBIDDEN) ->
                  applicationContext.getString(R.string.download_error_server, e.statusCode)
                e.statusCode == HttpURLConnection.HTTP_UNAUTHORIZED || e.statusCode == HttpURLConnection.HTTP_FORBIDDEN ->
                  applicationContext.getString(R.string.download_error_unauthorized)
                else -> applicationContext.getString(R.string.download_error_server, e.statusCode)
              }
              is SocketTimeoutException -> applicationContext.getString(R.string.download_error_timeout)
              is UnknownHostException -> applicationContext.getString(R.string.download_error_no_internet)
              is SocketException -> applicationContext.getString(R.string.download_error_connection_lost)
              else -> applicationContext.getString(R.string.download_error_network)
            }
          }

          val deniedSite = if (!isDiskFull) (e as? ModelScopeDownloadAccessException)?.site?.name else null
          DownloadOutcome.Failed(
            Data.Builder().putString(KEY_MODEL_DOWNLOAD_ERROR_MESSAGE, errorMessage)
              .putString(KEY_MODELSCOPE_ACCESS_DENIED_SITE, deniedSite).build(),
            e,
          )
        } catch (e: Exception) {
          logDownloadFailure("Unexpected error during download", e)
          // The progress goes to a database, which can be the first to find that the storage is full.
          val isDiskFull = isStorageFull(e)
          if (isDiskFull) deletePartialFiles(createdTmpFiles)
          DownloadOutcome.Failed(
            Data.Builder().putString(
              KEY_MODEL_DOWNLOAD_ERROR_MESSAGE,
              applicationContext.getString(if (isDiskFull) R.string.download_error_disk_full else R.string.download_error_network)
            ).build(),
            e,
          )
        }
      }
    }
  }

  /**
   * On a full phone, partial files use the space that the user needs, and the download cannot
   * continue. After all other errors they stay, so that the download can resume.
   */
  private fun deletePartialFiles(files: List<File>) {
    var freedBytes = 0L
    for (file in files) {
      val size = file.length()
      if (file.exists() && file.delete()) freedBytes += size
    }
    Log.i(TAG, "Storage full, deleted $freedBytes bytes of partial downloads")
  }

  private suspend fun extractDownloadedModel(archive: File, destination: File) {
    extractZipArchive(archive, destination)
  }

  private var isForegroundRefused = false

  /**
   * Android can refuse a foreground service, for example when WorkManager starts a waiting
   * download while the app is closed. The download then continues without the notification.
   */
  private suspend fun showProgressNotification(progress: Int, modelName: String) {
    if (isForegroundRefused) return
    try {
      setForeground(createForegroundInfo(progress = progress, modelName = modelName))
    } catch (e: CancellationException) {
      throw e
    } catch (e: IllegalStateException) {
      isForegroundRefused = true
      Log.w(TAG, "Foreground service not allowed, the download continues without it", e)
    }
  }

  override suspend fun getForegroundInfo(): ForegroundInfo {
    // Initial progress is 0
    return createForegroundInfo(0)
  }

  /**
   * Creates a [ForegroundInfo] object for the download worker's ongoing notification. This
   * notification is used to keep the worker running in the foreground, indicating to the user that
   * an active download is in progress.
   */
  private fun createForegroundInfo(progress: Int, modelName: String? = null): ForegroundInfo {
    // Create a notification for the foreground service
    var title = applicationContext.getString(R.string.download_notif_title_generic)
    if (modelName != null) {
      title = applicationContext.getString(R.string.download_notif_title_named, modelName)
    }
    val content = applicationContext.getString(R.string.download_notif_progress, progress)

    val intent = MainActivity.openIntent(applicationContext)
    val pendingIntent =
      PendingIntent.getActivity(
        applicationContext,
        0,
        intent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )

    val notification =
      NotificationCompat.Builder(applicationContext, FOREGROUND_NOTIFICATION_CHANNEL_ID)
        .setContentTitle(title)
        .setContentText(content)
        .setSmallIcon(R.mipmap.ic_launcher_monochrome)
        .setOngoing(true) // Makes the notification non-dismissable
        .setProgress(100, progress, false) // Show progress
        .setContentIntent(pendingIntent)
        .build()

    return ForegroundInfo(
      notificationId,
      notification,
      ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )
  }
}
