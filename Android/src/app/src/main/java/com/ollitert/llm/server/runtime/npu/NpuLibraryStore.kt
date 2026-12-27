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
package com.ollitert.llm.server.runtime.npu

import com.ollitert.llm.server.worker.configureDownloadRequest
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** One compressed file inside a published package. [sha256] and [size] describe the unpacked file. */
internal data class NpuLibraryFile(
  val name: String,
  val packageUrl: String,
  val offset: Long,
  val compressedSize: Int,
  val size: Int,
  val sha256: String,
)

private const val TEMPORARY_SUFFIX = ".tmp"

/** One minute in total, because Wi-Fi can connect after the server starts when the phone restarts. */
internal val STARTUP_RETRY_DELAYS_MS = listOf(1_000L, 4_000L, 10_000L, 15_000L, 30_000L)
private const val CANCEL_CHECK_MS = 500L

/**
 * Downloads NPU libraries into a subfolder of [root] and checks them.
 *
 * Only the needed files are read out of the packages, because one package is much larger than the
 * files for one phone. All files are complete and checked before the folder gets its final name.
 */
internal class NpuLibraryStore(
  private val root: File,
  private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
  private val sleep: (Long) -> Unit = Thread::sleep,
  private val retryDelaysMs: List<Long> = STARTUP_RETRY_DELAYS_MS,
  /** Receives the number of downloaded bytes of all files together. It goes back when a file starts again. */
  private val onProgress: (Long) -> Unit = {},
  private val isCancelled: () -> Boolean = { false },
) {
  /** Returns the folder [id] when it holds all [files]. */
  fun find(id: String, files: List<NpuLibraryFile>): File? =
    File(root, id).takeIf { folder -> files.all { File(folder, it.name).length() == it.size.toLong() } }

  /** Returns the folder [id] after downloading [files], and removes the folders of other versions. */
  fun install(id: String, files: List<NpuLibraryFile>): File {
    val target = File(root, id)
    val temporary = File(root, id + TEMPORARY_SUFFIX)
    delete(temporary)
    if (!temporary.mkdirs()) throw IOException("Could not create the library folder")
    try {
      var finishedBytes = 0L
      for (file in files) {
        val output = File(temporary, file.name)
        val content = downloadWithRetry(file) { onProgress(finishedBytes + it) }
        finishedBytes += file.compressedSize
        FileOutputStream(output).use {
          it.write(content)
          // find() checks only the size, so the content must be on the disk before the rename.
          it.fd.sync()
        }
        // Android 17 loads only read-only libraries for apps that target it.
        if (!output.setReadOnly()) throw IOException("Could not protect ${file.name}")
      }
      // Stop can arrive while the final file is being synced. Keep the old installation then.
      checkNotCancelled()
      delete(target)
      if (!temporary.renameTo(target)) throw IOException("Could not save the libraries")
    } catch (e: Exception) {
      temporary.deleteRecursively()
      throw e
    }
    root.listFiles { file -> file != target }?.forEach { it.deleteRecursively() }
    return target
  }

  private fun delete(folder: File) {
    if (folder.exists() && !folder.deleteRecursively()) throw IOException("Could not remove an old library folder")
  }

  private fun downloadWithRetry(file: NpuLibraryFile, onProgress: (Int) -> Unit): ByteArray {
    for (delay in retryDelaysMs) {
      try {
        return download(file, onProgress)
      } catch (e: IOException) {
        if (isCancelled()) throw e
        waitFor(delay)
      }
    }
    return download(file, onProgress)
  }

  private fun waitFor(delay: Long) {
    var remaining = delay
    while (remaining > 0) {
      checkNotCancelled()
      val step = minOf(remaining, CANCEL_CHECK_MS)
      try {
        sleep(step)
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("The download was stopped", e)
      }
      remaining -= step
    }
  }

  private fun checkNotCancelled() {
    if (isCancelled()) throw IOException("The download was stopped")
  }

  private fun download(file: NpuLibraryFile, onProgress: (Int) -> Unit): ByteArray {
    checkNotCancelled()
    val connection = open(URL(file.packageUrl))
    val compressed = try {
      connection.configureDownloadRequest(file.offset, file.compressedSize)
      connection.instanceFollowRedirects = false
      checkNotCancelled()
      val status = connection.responseCode
      if (status != HttpURLConnection.HTTP_PARTIAL) throw IOException("${file.name}: expected HTTP 206, received $status")
      connection.inputStream.use { input ->
        val bytes = ByteArray(file.compressedSize)
        var count = 0
        while (count < bytes.size) {
          checkNotCancelled()
          val read = input.read(bytes, count, bytes.size - count)
          if (read < 0) throw IOException("${file.name}: the download ended early")
          count += read
          onProgress(count)
        }
        bytes
      }
    } finally {
      connection.disconnect()
    }
    checkNotCancelled()
    val unpacked = unpack(file, compressed)
    val sha256 = MessageDigest.getInstance("SHA-256").digest(unpacked).joinToString("") { "%02x".format(it) }
    if (sha256 != file.sha256) throw IOException("${file.name}: wrong checksum")
    return unpacked
  }

  private fun unpack(file: NpuLibraryFile, compressed: ByteArray): ByteArray {
    val inflater = Inflater(/* nowrap = */ true)
    try {
      inflater.setInput(compressed)
      val unpacked = ByteArray(file.size)
      var count = 0
      while (count < unpacked.size) {
        val written = inflater.inflate(unpacked, count, unpacked.size - count)
        if (written == 0) throw IOException("${file.name}: the unpacked file is too small")
        count += written
      }
      return unpacked
    } catch (e: DataFormatException) {
      throw IOException("${file.name}: the download is damaged", e)
    } finally {
      inflater.end()
    }
  }
}
