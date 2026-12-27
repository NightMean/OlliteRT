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

import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelDataFile
import com.ollitert.llm.server.worker.openDirectDownloadConnection
import io.mockk.every
import io.mockk.mockk
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses numeric addresses only, so no test asks a name server. */
class LocalNetworkHttpTest {

  private fun connection(status: Int, location: String? = null) = mockk<HttpURLConnection>(relaxed = true).also {
    every { it.responseCode } returns status
    every { it.getHeaderField("Location") } returns location
  }

  @Test fun httpIsAllowedOnlyInTheOwnNetwork() {
    val own = listOf(
      "127.0.0.1", "10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.1.5", "169.254.1.1",
      "100.64.0.1", "100.127.255.255", "[::1]", "[fe80::1]", "[fd12::1]", "[::ffff:192.168.1.5]",
    )
    val public = listOf(
      "8.8.8.8", "172.15.0.1", "172.32.0.1", "192.169.0.1", "100.63.255.255", "100.128.0.1",
      "[2001:4860:4860::8888]", "[::ffff:8.8.8.8]",
    )
    val allowed = (own + public).filter { host ->
      try {
        requireOwnNetworkForHttp(URL("http://$host:8080/list.json"))
        true
      } catch (_: PublicHttpException) {
        false
      }
    }
    assertEquals(own, allowed)
    requireOwnNetworkForHttp(URL("https://8.8.8.8/list.json"))
  }

  @Test fun aListInTheOwnNetworkCannotRedirectToPublicHttp() {
    val opened = mutableListOf<String>()
    val result = fetchBoundedResult("http://192.168.1.5/list.json", "TestAgent") {
      opened += it
      connection(302, "http://8.8.8.8/list.json")
    }
    assertEquals(FetchResult.PublicHttpRefused, result)
    assertEquals(listOf("http://192.168.1.5/list.json"), opened)
  }

  @Test fun aFileInTheOwnNetworkCannotRedirectToPublicHttp() {
    val opened = mutableListOf<String>()
    assertThrows(PublicHttpException::class.java) {
      openDirectDownloadConnection(URL("http://192.168.1.5/model.litertlm"), 0) {
        opened += it.host
        connection(302, "http://8.8.8.8/model.litertlm")
      }
    }
    assertEquals(listOf("192.168.1.5"), opened)
  }

  @Test fun aFileDownloadFollowsRedirectsAndKeepsTheRange() {
    val storage = connection(206)
    var range: String? = null
    every { storage.setRequestProperty("Range", any()) } answers { range = secondArg() }
    val result = openDirectDownloadConnection(URL("https://example.test/model.litertlm"), 123) {
      if (it.host == "example.test") connection(302, "https://storage.example.test/file") else storage
    }
    assertSame(storage, result)
    assertEquals("bytes=123-", range)
  }

  @Test fun hasOnlyRefusedDownloadsSkipsInvalidAcceleratorsWithoutCrashing() = runTest {
    val invalidAccelerator = AllowedModel(
      name = "InvalidAccel",
      modelId = "test/invalid",
      modelFile = "invalid.litertlm",
      description = "test",
      sizeInBytes = 100,
      defaultConfig = DefaultConfig(accelerators = "vulkan"),
      url = "http://8.8.8.8/invalid.litertlm",
    )
    val emptyAccelerator = invalidAccelerator.copy(
      name = "EmptyAccel",
      defaultConfig = DefaultConfig(accelerators = ""),
    )
    val refusedValid = AllowedModel(
      name = "RefusedValid",
      modelId = "test/refused",
      modelFile = "refused.litertlm",
      description = "test",
      sizeInBytes = 100,
      defaultConfig = DefaultConfig(accelerators = "cpu"),
      url = "http://8.8.8.8/refused.litertlm",
    )

    assertFalse(ModelAllowlist(models = listOf(invalidAccelerator, emptyAccelerator)).hasOnlyRefusedDownloads())
    assertTrue(ModelAllowlist(models = listOf(invalidAccelerator, refusedValid)).hasOnlyRefusedDownloads())
  }

  @Test fun markRefusedDownloadsChecksExtraDataFileUrls() = runTest {
    val httpsWithRefusedExtra = Model(
      name = "ExtraRefused",
      url = "https://example.test/main.litertlm",
      extraDataFiles = listOf(ModelDataFile("http://8.8.8.8/extra.bin", "extra.bin", 10L)),
    )
    val httpsWithLanExtra = Model(
      name = "ExtraLan",
      url = "https://example.test/main.litertlm",
      extraDataFiles = listOf(ModelDataFile("http://192.168.1.5/extra.bin", "extra.bin", 10L)),
    )

    val marked = listOf(httpsWithRefusedExtra, httpsWithLanExtra).markRefusedDownloads()
    assertTrue(marked[0].downloadRefused)
    assertFalse(marked[1].downloadRefused)
  }
}
