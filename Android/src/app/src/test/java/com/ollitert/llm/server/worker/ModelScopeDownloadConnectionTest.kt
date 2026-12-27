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
import io.mockk.verify
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import com.ollitert.llm.server.data.allowlist.ModelFileSection
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.allowlist.ModelScopeRateLimitException
import com.ollitert.llm.server.data.allowlist.TFLITE_SECTION
import com.ollitert.llm.server.data.allowlist.modelFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelScopeDownloadConnectionTest {
  private fun connection(status: Int, location: String? = null) = mockk<HttpURLConnection>(relaxed = true).also {
    every { it.responseCode } returns status
    every { it.getHeaderField("Location") } returns location
  }

  @Test fun redirectToStorageNeverReceivesSiteCredentialsAndKeepsRange() {
    val origin = connection(302, "https://storage.example.test/file")
    val storage = connection(206)
    val result = openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), "ms-example", 123) {
      if (it.host == "modelscope.cn") origin else storage
    }
    assertSame(storage, result)
    verify { origin.setRequestProperty("Cookie", "m_session_id=ms-example") }
    verify { origin.setRequestProperty("Authorization", "Bearer ms-example") }
    verify(exactly = 0) { storage.setRequestProperty("Cookie", any()) }
    verify(exactly = 0) { storage.setRequestProperty("Authorization", any()) }
    verify { storage.setRequestProperty("Range", "bytes=123-") }
    verify { origin.disconnect() }
  }

  @Test fun fileCheckReusesStorageLinkWithoutCredentialsAndRenewsItWhenExpired() {
    val requests = mutableListOf<String>()
    val storageUrl = URL("https://storage.example.test/file")
    val storageStatuses = ArrayDeque(listOf(206, 206, 403, 206))
    val token = "ms-example"
    val file = modelFile(
      ModelFileSection(16_384, 20_000, TFLITE_SECTION),
      ModelFileSection(70_000, 71_000, TFLITE_SECTION),
      ModelFileSection(80_000, 81_000, TFLITE_SECTION),
    )
    val target = readModelScopeFileTarget(URL("https://modelscope.cn/file"), token) { url ->
      val headers = mutableMapOf<String, String>()
      val storage = url.host == storageUrl.host
      connection(if (storage) storageStatuses.removeFirst() else 302, storageUrl.toString().takeUnless { storage }).also { connection ->
        every { connection.url } returns url
        every { connection.setRequestProperty(any(), any()) } answers { headers[firstArg()] = secondArg() }
        every { connection.inputStream } answers {
          val (start, end) = headers.getValue("Range").removePrefix("bytes=").split("-").map { it.toInt() }
          file.copyOfRange(start, end + 1).inputStream()
        }
        every { connection.disconnect() } answers {
          requests += "${url.host} ${headers["Range"]} ${listOf("Authorization", "Cookie").count { it in headers }}"
        }
      }
    }
    assertEquals(ModelFileTarget.Portable(), target)
    assertEquals(
      listOf(
        "modelscope.cn bytes=0-65535 2",
        "storage.example.test bytes=0-65535 0",
        "storage.example.test bytes=70000-70999 0",
        // The stored link has expired, so the provider is asked again.
        "storage.example.test bytes=80000-80999 0",
        "modelscope.cn bytes=80000-80999 2",
        "storage.example.test bytes=80000-80999 0",
      ),
      requests,
    )
  }

  @Test fun downgradeRedirectIsRejected() {
    val origin = connection(302, "http://storage.example.test/file")
    assertThrows(IOException::class.java) {
      openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), "ms-example", 0) { origin }
    }
    verify { origin.disconnect() }
  }

  @Test fun unauthorizedTokenRetriesPublicFileAnonymously() {
    val rejected = connection(401)
    every { rejected.errorStream } returns "{}".byteInputStream()
    val public = connection(200)
    var calls = 0
    val result = openModelScopeDownloadConnection(URL("https://www.modelscope.ai/file"), "ms-example", 0) {
      if (calls++ == 0) rejected else public
    }
    assertSame(public, result)
    verify(exactly = 0) { public.setRequestProperty("Authorization", any()) }
    verify(exactly = 0) { public.setRequestProperty("Cookie", any()) }
  }

  @Test fun rateLimitDoesNotTriggerAnAnonymousRetry() {
    val limited = connection(403)
    val bytes = """{"Code":10013201001}""".toByteArray()
    every { limited.errorStream } answers { object : java.io.InputStream() {
      var index = 0
      override fun read(): Int = if (index < bytes.size) bytes[index++].toInt() and 0xff else -1
      override fun read(target: ByteArray, offset: Int, length: Int): Int {
        val value = read()
        if (value < 0) return -1
        target[offset] = value.toByte()
        return 1
      }
    } }
    var calls = 0
    assertThrows(ModelScopeRateLimitException::class.java) {
      openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), "ms-example", 0) {
        calls++
        limited
      }
    }
    org.junit.Assert.assertEquals(1, calls)
  }

  @Test fun hiddenFileAfterAuthRejectionReportsAccessFailure() {
    val denied = connection(403)
    every { denied.errorStream } returns "{}".byteInputStream()
    val hidden = connection(404)
    var calls = 0
    assertThrows(ModelScopeDownloadAccessException::class.java) {
      openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), "ms-example", 0) {
        if (calls++ == 0) denied else hidden
      }
    }
  }

  @Test fun accessDeniedWithoutTokenReportsModelScopeAccessFailure() {
    val denied = connection(403)
    every { denied.errorStream } returns "{}".byteInputStream()
    assertThrows(ModelScopeDownloadAccessException::class.java) {
      openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), null, 0) { denied }
    }
  }

  @Test fun sameSiteRedirectKeepsCredentialsAndRedirectLoopStops() {
    val origin = connection(302, "https://www.modelscope.cn/next")
    val redirected = connection(200)
    openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), "ms-example", 0) {
      if (it.host == "modelscope.cn") origin else redirected
    }
    verify { redirected.setRequestProperty("Authorization", "Bearer ms-example") }
    val loop = connection(302, "https://modelscope.cn/file")
    assertThrows(IOException::class.java) {
      openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), "ms-example", 0) { loop }
    }
  }



  @Test fun storageAccessDenialIsNotReportedAsProviderTokenDenial() {
    val origin = connection(302, "https://storage.example.test/file")
    val storage = connection(403)
    val result = openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), null, 0) {
      if (it.host == "modelscope.cn") origin else storage
    }
    assertSame(storage, result)
  }

  @Test fun redirectOffSiteAndBackNeverReattachesCredentials() {
    val origin = connection(302, "https://storage.example.test/hop")
    val offSite = connection(302, "https://modelscope.cn/bounced")
    val bounced = connection(200)
    val result = openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), "ms-example", 0) {
      when {
        it.host == "storage.example.test" -> offSite
        it.path == "/bounced" -> bounced
        else -> origin
      }
    }
    assertSame(bounced, result)
    verify { origin.setRequestProperty("Authorization", "Bearer ms-example") }
    verify { origin.setRequestProperty("Cookie", "m_session_id=ms-example") }
    verify(exactly = 0) { offSite.setRequestProperty("Authorization", any()) }
    verify(exactly = 0) { offSite.setRequestProperty("Cookie", any()) }
    verify(exactly = 0) { bounced.setRequestProperty("Authorization", any()) }
    verify(exactly = 0) { bounced.setRequestProperty("Cookie", any()) }
  }

  @Test fun accessDenialRecordsTheSiteThatRejectedTheRequest() {
    val denied = connection(403)
    every { denied.errorStream } returns "{}".byteInputStream()
    val error = assertThrows(ModelScopeDownloadAccessException::class.java) {
      openModelScopeDownloadConnection(URL("https://modelscope.cn/file"), null, 0) { denied }
    }
    org.junit.Assert.assertEquals(com.ollitert.llm.server.data.allowlist.ModelScopeSite.CHINA, error.site)
  }

  @Test fun providerDenialsAndNetworkFailuresAreNeverInferredToBeDiskFailures() {
    val site = com.ollitert.llm.server.data.allowlist.ModelScopeSite.CHINA
    // All system error numbers are 0 in a JVM test, so another number cannot be tested here.
    val noSpace = android.system.ErrnoException("write", android.system.OsConstants.ENOSPC)
    org.junit.Assert.assertFalse(isStorageFull(ModelScopeDownloadAccessException(site)))
    org.junit.Assert.assertFalse(isStorageFull(ModelScopeRateLimitException()))
    org.junit.Assert.assertFalse(isStorageFull(java.net.ProtocolException("unexpected end of stream")))
    org.junit.Assert.assertFalse(isStorageFull(javax.net.ssl.SSLException("Connection reset by peer")))
    org.junit.Assert.assertFalse(isStorageFull(java.io.EOFException()))
    org.junit.Assert.assertFalse(isStorageFull(IOException("unexpected end of stream")))
    org.junit.Assert.assertFalse(isStorageFull(DownloadFinalizationException("not renamed", noSpace)))
    org.junit.Assert.assertTrue(isStorageFull(IOException("write failed", noSpace)))
  }
}
