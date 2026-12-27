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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DownloadWorkerSecurityTest {

  private lateinit var tempDir: File
  private lateinit var externalDir: File

  @Before
  fun setUp() {
    tempDir = createTempDirectory("download_worker_security").toFile()
    externalDir = File(tempDir, "files").also { it.mkdirs() }
  }

  @After
  fun tearDown() {
    tempDir.deleteRecursively()
  }

  @Test
  fun validateDownloadPathsAcceptsContainedSegments() {
    val modelDir = validateDownloadPaths(
      externalFilesDir = externalDir,
      modelDir = "Gemma3_1B",
      version = "abc123",
      fileNames = listOf("model.litertlm", "extra.bin"),
      extractedDirectory = "unpacked",
    )
    assertTrue(modelDir.canonicalPath.startsWith(externalDir.canonicalPath + File.separator))
  }

  @Test
  fun validateDownloadPathsAllowsEmptyVersionSegment() {
    val modelDir = validateDownloadPaths(
      externalFilesDir = externalDir,
      modelDir = "DirectModel",
      version = "",
      fileNames = listOf("model.litertlm"),
    )
    assertTrue(modelDir.canonicalPath.startsWith(externalDir.canonicalPath + File.separator))
  }

  @Test
  fun validateDownloadPathsRejectsTraversalInAnySegment() {
    assertThrows(IOException::class.java) {
      validateDownloadPaths(externalDir, "../escape", "v1", listOf("model.litertlm"))
    }
    assertThrows(IOException::class.java) {
      validateDownloadPaths(externalDir, "Gemma", "../other", listOf("model.litertlm"))
    }
    assertThrows(IOException::class.java) {
      validateDownloadPaths(externalDir, "Gemma", "v1", listOf("../../evil.litertlm"))
    }
    assertThrows(IOException::class.java) {
      validateDownloadPaths(externalDir, "Gemma", "v1", listOf("model.litertlm", "../extra.bin"))
    }
    assertThrows(IOException::class.java) {
      validateDownloadPaths(externalDir, "Gemma", "v1", listOf("model.zip"), extractedDirectory = "../escape")
    }
  }

  @Test
  fun extractZipArchiveRejectsEntryCountOverflow() {
    val archive = File(tempDir, "many_entries.zip")
    ZipOutputStream(FileOutputStream(archive)).use { zip ->
      repeat(5) { idx ->
        zip.putNextEntry(ZipEntry("file_$idx.txt"))
        zip.write("ok".toByteArray())
        zip.closeEntry()
      }
    }
    val destination = File(externalDir, "out_entries")

    assertThrows(SecurityException::class.java) {
      runBlocking {
        extractZipArchive(archive, destination, maxEntries = 3, maxTotalBytes = 1024L)
      }
    }
    assertFalse(destination.exists())
  }

  @Test
  fun extractZipArchiveRejectsUncompressedSizeOverflow() {
    val archive = File(tempDir, "bomb.zip")
    ZipOutputStream(FileOutputStream(archive)).use { zip ->
      zip.putNextEntry(ZipEntry("big.bin"))
      zip.write(ByteArray(4096) { 'A'.code.toByte() })
      zip.closeEntry()
    }
    val destination = File(externalDir, "out_size")

    assertThrows(SecurityException::class.java) {
      runBlocking {
        extractZipArchive(archive, destination, maxEntries = 10, maxTotalBytes = 1024L)
      }
    }
    assertFalse(destination.exists())
  }

  @Test
  fun gitHubReleaseClientRejectsOversizedResponseBody() {
    val oversized = "x".repeat(GitHubReleaseClient.MAX_GITHUB_RESPONSE_CHARS + 1)
    val connection = mockk<HttpURLConnection>(relaxed = true).also {
      every { it.responseCode } returns HttpURLConnection.HTTP_OK
      every { it.getHeaderField("Content-Length") } returns null
      every { it.inputStream } returns ByteArrayInputStream(oversized.toByteArray())
    }

    assertThrows(IOException::class.java) {
      GitHubReleaseClient.fetchGitHub("https://api.github.com/repos/test/repo/releases/latest", null) { connection }
    }
  }
}
