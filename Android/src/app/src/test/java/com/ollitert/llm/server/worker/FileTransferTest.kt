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

import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val PIECE = DEFAULT_BUFFER_SIZE
private const val LOST = "connection abort"

class FileTransferTest {
  @get:Rule val folder = TemporaryFolder()

  private val content = ByteArray(40 * PIECE) { (it / 7).toByte() }
  private val partial by lazy { File(folder.root, "model.tmp") }
  private val offsets = mutableListOf<Long>()
  private var waits = 0
  private var readMs = 0L
  private var canConnect = true

  private fun TestScope.transfer(isRestarted: Boolean = false) = FileTransfer(
    isRestarted, { canConnect }, onProgress = {}, onWaiting = { waits++ }, nowMs = { currentTime + readMs },
  )

  private suspend fun FileTransfer.receive(open: (offset: Long) -> HttpURLConnection) =
    receive(partial, isModelScope = false) { offsets += it; open(it) }

  /** @param lostAfter the bytes of this connection before it ends with an error */
  private fun server(
    offset: Long, lostAfter: Int = Int.MAX_VALUE, hasRanges: Boolean = true, msPerRead: Long = 0, body: ByteArray = content,
  ): HttpURLConnection = mockk(relaxUnitFun = true) {
    val start = if (hasRanges) offset.toInt() else 0
    every { responseCode } returns if (start > 0) HttpURLConnection.HTTP_PARTIAL else HttpURLConnection.HTTP_OK
    every { getHeaderField("Content-Range") } returns if (start > 0) "bytes $start-${body.size - 1}/${body.size}" else null
    every { getHeaderField("Accept-Ranges") } returns if (hasRanges) "bytes" else null
    every { inputStream } returns object : InputStream() {
      private var position = start
      override fun read(): Int = error("Not used")
      override fun read(buffer: ByteArray, off: Int, length: Int): Int {
        readMs += msPerRead
        if (position - start >= lostAfter) throw SocketException(LOST)
        if (position == body.size) return -1
        val count = minOf(length, body.size - position)
        body.copyInto(buffer, off, position, position + count)
        position += count
        return count
      }
    }
  }

  private fun status(code: Int): HttpURLConnection = mockk(relaxUnitFun = true) {
    every { responseCode } returns code
    every { errorStream } returns null
  }

  private suspend fun failureOf(block: suspend () -> Unit): IOException {
    try {
      block()
    } catch (e: IOException) {
      return e
    }
    fail("The download must fail")
    error("")
  }

  @Test
  fun continuesAfterEachKindOfInterruption() = runTest {
    val interruptions = listOf<(Long) -> HttpURLConnection>(
      { server(it, lostAfter = 3 * PIECE) },
      { throw UnknownHostException() },
      { throw SocketTimeoutException() },
      { throw IOException("unexpected end of stream on com.android.okhttp.Address@1") },
      { status(503) },
      { server(it, lostAfter = 2 * PIECE) },
      { server(it) },
    ).iterator()
    transfer().receive { interruptions.next()(it) }

    assertArrayEquals(content, partial.readBytes())
    assertEquals(listOf(0L) + List(5) { 3L * PIECE } + 5L * PIECE, offsets)
    assertEquals(6, waits)
  }

  /** The user waits for the result of a download that was just started. */
  @Test
  fun anErrorBeforeTheFirstByteIsFinalOnlyForANewDownload() = runTest {
    val offline = UnknownHostException()
    assertSame(offline, failureOf { transfer().receive { throw offline } })
    assertEquals(0, waits)

    val answers = listOf<(Long) -> HttpURLConnection>({ throw offline }, { server(it) }).iterator()
    transfer(isRestarted = true).receive { answers.next()(it) }
    assertArrayEquals(content, partial.readBytes())
  }

  @Test
  fun givesUpAfterALongTimeAndKeepsThePartialFile() = runTest {
    var isOnline = true
    val error = failureOf {
      transfer().receive { if (isOnline) server(it, lostAfter = PIECE).also { isOnline = false } else throw UnknownHostException() }
    }
    assertTrue(error is UnknownHostException)
    assertTrue("$currentTime", currentTime in MAX_RECONNECT_MS..MAX_RECONNECT_MS + 60_000)
    assertTrue("${offsets.size} requests", offsets.size < 50)
    assertEquals(PIECE.toLong(), partial.length())
  }

  @Test
  fun startsAgainOnlyForALimitedTimeIfTheServerCannotContinue() = runTest {
    val answers = listOf<(Long) -> HttpURLConnection>({ server(it, 2 * PIECE, hasRanges = false) }, { server(it, hasRanges = false) }).iterator()
    transfer().receive { answers.next()(it) }
    assertArrayEquals(content, partial.readBytes())

    partial.delete()
    val large = ByteArray(3 * MIN_PROGRESS_BYTES.toInt())
    val error = failureOf { transfer().receive { server(it, 2 * MIN_PROGRESS_BYTES.toInt(), hasRanges = false, body = large) } }
    assertEquals(LOST, error.message)
  }

  @Test
  fun waitsForANetworkThatTheUserAccepted() = runTest {
    val error = failureOf { transfer().receive { server(it, lostAfter = PIECE).also { canConnect = false } } }
    assertTrue(error is SocketException)
    assertEquals(listOf(0L), offsets)
  }

  @Test
  fun doesNotRepeatAFinalError() = runTest {
    val answers = listOf<(Long) -> HttpURLConnection>({ server(it, lostAfter = PIECE) }, { status(404) }).iterator()
    val error = failureOf { transfer().receive { answers.next()(it) } }
    assertEquals(404, (error as HttpErrorException).statusCode)
  }

  @Test
  fun replacesASlowConnectionAFewTimes() = runTest {
    val msPerRead = PIECE * 1000L / SLOW_CONNECTION_BYTES_PER_SECOND * 50
    transfer().receive { server(it, msPerRead = msPerRead) }
    assertArrayEquals(content, partial.readBytes())
    assertEquals(1 + MAX_SLOW_RECONNECTS, offsets.size)
    assertEquals(0, waits)

    offsets.clear()
    partial.delete()
    transfer().receive { server(it, msPerRead = msPerRead, hasRanges = false) }
    assertEquals(1, offsets.size)
  }
}
