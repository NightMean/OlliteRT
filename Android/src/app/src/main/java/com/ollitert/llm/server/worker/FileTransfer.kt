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

package com.ollitert.llm.server.worker

import android.os.SystemClock
import com.ollitert.llm.server.data.allowlist.readErrorPrefix
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.describeError
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

private const val TAG = "OlliteRT.Download"
private const val HTTP_RANGE_NOT_SATISFIABLE = 416
private const val HTTP_TOO_MANY_REQUESTS = 429

/** Enough for a restart of the router. After that, the user can continue the download by hand. */
internal const val MAX_RECONNECT_MS = 15 * 60_000L
private const val FIRST_RECONNECT_DELAY_MS = 1_000L
private const val MAX_RECONNECT_DELAY_MS = 30_000L
private const val NETWORK_CHECK_INTERVAL_MS = 2_000L

/** Fewer new bytes do not count, so that a server with a defect does not get requests without end. */
internal const val MIN_PROGRESS_BYTES = 1_000_000L

/** A content server can be slow for one connection and fast for the next one. */
internal const val SLOW_CONNECTION_BYTES_PER_SECOND = 100_000L
internal const val SLOW_CONNECTION_WINDOW_MS = 30_000L
/** The line of the user can also be slow, and a new connection does not help then. */
internal const val MAX_SLOW_RECONNECTS = 3

internal class HttpErrorException(
  val statusCode: Int,
  val isRepoNotFound: Boolean = false,
  val isModelScope: Boolean = false,
) : IOException("HTTP error code: $statusCode")

private class SlowConnectionException : IOException("The connection is too slow")

/**
 * Receives the files of one download, and connects again after a lost or very slow connection. Each
 * new connection continues after the bytes that the partial file already has.
 *
 * @param isRestarted if Android already ran this download before. Otherwise an error before the first
 *   byte is final, because the user waits for the result then, for example without a network
 * @param canConnect if the network is one that the user accepted for this download
 * @param onProgress gets the bytes of all files so far
 * @param onWaiting called before the wait for a new connection
 */
internal class FileTransfer(
  private val isRestarted: Boolean,
  private val canConnect: () -> Boolean,
  private val onProgress: suspend (receivedBytes: Long) -> Unit,
  private val onWaiting: suspend (receivedBytes: Long) -> Unit,
  private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
  private var finishedBytes = 0L
  private var receivedBytes = 0L

  /** Only bytes after this point are progress. A server that cannot continue a file sends all its bytes again. */
  private var countedBytes = 0L
  private var hasReceived = false
  private var lastProgressMs = nowMs()
  private var failures = 0
  private var slowReconnects = 0

  fun addFinishedFile(bytes: Long) {
    finishedBytes += bytes
  }

  /** Fills [partialFile]. The caller checks it, and then calls [addFinishedFile]. */
  suspend fun receive(partialFile: File, isModelScope: Boolean, open: (offset: Long) -> HttpURLConnection) {
    while (true) {
      receivedBytes = finishedBytes + partialFile.length()
      try {
        if (hasReceived || failures > 0) waitForNetwork()
        return receiveOnce(partialFile, isModelScope, open)
      } catch (e: SlowConnectionException) {
        slowReconnects++
        Log.w(TAG, "Slow download, connecting again at $receivedBytes bytes")
      } catch (e: IOException) {
        if (!isConnectionProblem(e) || !(hasReceived || isRestarted) || isTimeOver()) throw e
        val delayMs = (FIRST_RECONNECT_DELAY_MS shl failures.coerceAtMost(10)).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        failures++
        // Without the error itself, because the system log would show its text with the secrets of signed links.
        Log.w(TAG, "Download interrupted (${describeError(e)}), connecting again in $delayMs ms at $receivedBytes bytes")
        onWaiting(receivedBytes)
        delay(delayMs)
      }
    }
  }

  /** A check of the network sends nothing, so it can be frequent. */
  private suspend fun waitForNetwork() {
    if (canConnect()) return
    Log.w(TAG, "Download waits for a suitable network at $receivedBytes bytes")
    onWaiting(receivedBytes)
    while (!canConnect()) {
      if (isTimeOver()) throw SocketException("No suitable network")
      delay(NETWORK_CHECK_INTERVAL_MS)
    }
  }

  private fun isTimeOver() = nowMs() - lastProgressMs >= MAX_RECONNECT_MS

  private suspend fun receiveOnce(partialFile: File, isModelScope: Boolean, open: (offset: Long) -> HttpURLConnection) {
    val offset = partialFile.length()
    val connection = open(offset)
    try {
      val status = connection.responseCode
      if (status != HttpURLConnection.HTTP_OK && status != HttpURLConnection.HTTP_PARTIAL) {
        val repoNotFound = !isModelScope && connection.readErrorPrefix()?.contains("Repository Not Found", ignoreCase = true) == true
        Log.w(TAG, "Download failed: HTTP $status")
        // The partial file does not match the file on the server. The next try starts again.
        if (status == HTTP_RANGE_NOT_SATISFIABLE) partialFile.delete()
        throw HttpErrorException(status, isRepoNotFound = repoNotFound, isModelScope = isModelScope)
      }
      val contentRange = connection.getHeaderField("Content-Range")
      if (contentRange != null) {
        val startByte = contentRange.substringAfter("bytes ").substringBefore('-').toLongOrNull()
          ?: throw IOException("Invalid start offset in Content-Range")
        if (startByte != offset) {
          Log.w(TAG, "Content-Range start ($startByte) != local file size ($offset) — restarting from scratch")
          partialFile.delete()
          throw IOException("Resume mismatch: server offset $startByte != local $offset")
        }
      } else if (partialFile.exists()) {
        partialFile.delete()
      }
      val canContinue = contentRange != null || connection.getHeaderField("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
      write(connection, partialFile, canReconnect = canContinue)
    } finally {
      connection.disconnect()
    }
  }

  private suspend fun write(connection: HttpURLConnection, partialFile: File, canReconnect: Boolean) {
    receivedBytes = finishedBytes + partialFile.length()
    if (!hasReceived) countedBytes = receivedBytes
    var windowStartMs = nowMs()
    var windowBytes = 0L
    connection.inputStream.use { input ->
      FileOutputStream(partialFile, true).use { output ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
          val count = input.read(buffer)
          if (count == -1) break
          currentCoroutineContext().ensureActive()
          output.write(buffer, 0, count)
          receivedBytes += count
          countProgress()
          onProgress(receivedBytes)

          windowBytes += count
          val windowMs = nowMs() - windowStartMs
          if (windowMs >= SLOW_CONNECTION_WINDOW_MS) {
            val isSlow = windowBytes * 1000 / windowMs < SLOW_CONNECTION_BYTES_PER_SECOND
            if (isSlow && canReconnect && slowReconnects < MAX_SLOW_RECONNECTS) throw SlowConnectionException()
            windowStartMs += windowMs
            windowBytes = 0
          }
        }
      }
    }
  }

  private fun countProgress() {
    if (!hasReceived) {
      hasReceived = true
      lastProgressMs = nowMs()
    }
    if (receivedBytes - countedBytes < MIN_PROGRESS_BYTES) return
    countedBytes = receivedBytes
    lastProgressMs = nowMs()
    failures = 0
  }

  private fun isConnectionProblem(error: IOException): Boolean = when (error) {
    is SocketException, is SocketTimeoutException, is UnknownHostException, is SSLException, is ProtocolException, is EOFException -> true
    is HttpErrorException -> error.statusCode >= 500 ||
      error.statusCode == HttpURLConnection.HTTP_CLIENT_TIMEOUT || error.statusCode == HTTP_TOO_MANY_REQUESTS
    // Android has no own type for a connection that ends before the answer starts.
    else -> error.message.orEmpty().startsWith("unexpected end of stream")
  }
}
