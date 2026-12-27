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

import com.ollitert.llm.server.data.prefs.ConfigKeys
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NpuLibraryStoreTest {
  @get:Rule val folder = TemporaryFolder()

  private val content = ByteArray(100_000) { (it % 251).toByte() }
  private val compressed = ByteArrayOutputStream().also { output ->
    DeflaterOutputStream(output, Deflater(Deflater.DEFAULT_COMPRESSION, true)).use { it.write(content) }
  }.toByteArray()
  private val file = NpuLibraryFile("libA.so", "https://example.test/package.aar", 40, compressed.size, content.size,
    content.sha256())

  private fun connection(status: Int = 206, body: ByteArray = compressed) = mockk<HttpURLConnection>(relaxed = true) {
    every { responseCode } returns status
    every { inputStream } answers { body.inputStream() }
  }

  private fun store(vararg answers: HttpURLConnection, waits: MutableList<Long> = mutableListOf()): NpuLibraryStore {
    val remaining = ArrayDeque(answers.toList())
    return NpuLibraryStore(folder.root, open = { remaining.removeFirst() }, sleep = { waits += it })
  }

  @Test fun installsCheckedReadOnlyFilesAndRemovesOtherVersions() {
    File(folder.root, "old").mkdir()
    File(folder.root, "old/libA.so").writeText("old")
    val store = store(connection())
    assertNull(store.find("new", listOf(file)))

    val installed = store.install("new", listOf(file))

    assertEquals(installed, store.find("new", listOf(file)))
    assertArrayEquals(content, File(installed, "libA.so").readBytes())
    assertFalse(File(installed, "libA.so").canWrite())
    assertEquals(listOf("new"), folder.root.list()?.toList())
  }

  @Test fun temporaryFailureIsRetried() {
    val waits = mutableListOf<Long>()
    store(connection(status = 503), connection(body = compressed.copyOf(10)), connection(), waits = waits).install("new", listOf(file))
    assertEquals(5_000L, waits.sum())
  }

  @Test fun requestsOnlyTheBytesOfTheFile() {
    val answer = connection()
    store(answer).install("new", listOf(file))
    verify { answer.setRequestProperty("Range", "bytes=40-${40 + compressed.size - 1}") }
  }

  @Test fun unusableDownloadsLeaveTheInstalledVersionInPlace() {
    val store = store(connection())
    val installed = store.install("old", listOf(file))
    val wrongContent = file.copy(sha256 = "0".repeat(64))
    // A server that ignores the range would send the start of the package.
    for (answer in listOf(connection(status = 200), connection(body = ByteArray(compressed.size) { 0x55 }))) {
      assertThrows(IOException::class.java) { store(*Array(6) { answer }).install("new", listOf(file)) }
    }
    val valid = connection()
    assertThrows(IOException::class.java) {
      store(*Array(7) { valid }).install("new", listOf(file, wrongContent.copy(name = "libB.so")))
    }

    assertEquals(listOf("old"), folder.root.list()?.toList())
    assertEquals(installed, store.find("old", listOf(file)))
  }

  @Test fun incompleteFolderIsReplaced() {
    File(folder.root, "new").mkdir()
    File(folder.root, "new/libA.so").writeText("cut off")
    val store = store(connection())
    assertNull(store.find("new", listOf(file)))
    assertTrue(File(store.install("new", listOf(file)), "libA.so").length() == content.size.toLong())
  }

  @Test fun stopEndsTheDownloadAndTheWaitForTheNextAttempt() {
    var requests = 0
    val stopped = NpuLibraryStore(folder.root, open = { requests++; connection() }, sleep = {}, isCancelled = { requests > 0 })
    assertThrows(IOException::class.java) { stopped.install("new", listOf(file)) }
    assertEquals(1, requests)

    var waited = 0L
    val store = NpuLibraryStore(folder.root, open = { connection(status = 503) }, sleep = { waited += it }, isCancelled = { waited >= 6_000 })
    assertThrows(IOException::class.java) { store.install("new", listOf(file)) }
    assertEquals(6_000L, waited)
    assertTrue(folder.root.list().isNullOrEmpty())
  }

  @Test fun cancelledInstallDoesNotStartANetworkRequest() {
    val store = NpuLibraryStore(folder.root, open = { error("Started a request after Stop") }, isCancelled = { true })
    assertThrows(IOException::class.java) { store.install("new", listOf(file)) }
    assertTrue(folder.root.list().isNullOrEmpty())
  }

  @Test fun stopDuringLastReadDoesNotPublishLibraries() {
    val input = compressed.inputStream()
    val answer = connection()
    every { answer.inputStream } returns input
    val store = NpuLibraryStore(folder.root, open = { answer }, isCancelled = { input.available() == 0 })

    assertThrows(IOException::class.java) { store.install("new", listOf(file)) }
    assertTrue(folder.root.list().isNullOrEmpty())
  }

  /** LiteRT loads a dispatch library only when it comes from the same version. */
  @Test fun libraryVersionMatchesTheVersionInGradle() {
    val versions = File("../gradle/libs.versions.toml").readText()
    val expected = Regex("""^litertNpuRuntime = "([^"]+)"""", RegexOption.MULTILINE).find(versions)!!.groupValues[1]
    assertEquals("Run scripts/update_qualcomm_npu_libraries.py", expected, QualcommNpuPackages.LITERT_VERSION)
  }

  @Test fun acceptedLicenseIsTheOneThatTheAppShows() {
    assertEquals(QualcommNpuPackages.LICENSE_ID, File("src/main/assets/${NpuRuntime.LICENSE_ASSET}").readBytes().sha256())
  }

  @Test fun textOrImagePartOnTheNpuNeedsTheLibraries() {
    fun uses(text: String, image: String) =
      usesNpu(mapOf(ConfigKeys.ACCELERATOR.id to text, ConfigKeys.VISION_ACCELERATOR.id to image))
    assertTrue(uses("NPU", "GPU"))
    assertTrue(uses("TPU", "GPU"))
    assertTrue(uses("CPU", "NPU"))
    assertFalse(uses("GPU", "CPU"))
    assertFalse(usesNpu(emptyMap()))
  }

  private fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }
}
