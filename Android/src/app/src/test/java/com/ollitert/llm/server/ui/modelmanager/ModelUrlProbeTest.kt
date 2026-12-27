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

package com.ollitert.llm.server.ui.modelmanager

import com.ollitert.llm.server.data.prefs.HTTP_CONNECT_TIMEOUT_MS
import com.ollitert.llm.server.data.prefs.HTTP_READ_TIMEOUT_MS
import com.ollitert.llm.server.data.allowlist.ModelUrlResult
import com.ollitert.llm.server.data.allowlist.probeModelUrl
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.net.HttpURLConnection
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelUrlProbeTest {
  @Test fun aProbeFailureDoesNotExposeTheDownloadUrl() {
    val signedUrl = "https://example.com/model?signature=example-signature"
    val result = probeModelUrl(signedUrl, null) {
      throw java.io.IOException("Could not connect to $signedUrl")
    }
    assertEquals(ModelUrlResult.Error("IOException"), result)
  }

  @Test
  fun redirectProbeBoundsBothConnections() {
    val initialConnection = mockk<HttpURLConnection>(relaxed = true)
    val redirectConnection = mockk<HttpURLConnection>(relaxed = true)
    every { initialConnection.responseCode } returns HttpURLConnection.HTTP_MOVED_TEMP
    every { initialConnection.getHeaderField("Location") } returns "https://cdn.example/model.bin"
    every { redirectConnection.contentType } returns "application/octet-stream"
    every { redirectConnection.responseCode } returns HttpURLConnection.HTTP_OK

    val result = probeModelUrl(
      modelUrl = "https://example.com/model.bin",
      accessToken = "token",
      openConnection = { url ->
        if (url.contains("cdn.example")) redirectConnection else initialConnection
      },
    )

    assertEquals(ModelUrlResult.Success(HttpURLConnection.HTTP_OK), result)
    verify { initialConnection.connectTimeout = HTTP_CONNECT_TIMEOUT_MS }
    verify { initialConnection.readTimeout = HTTP_READ_TIMEOUT_MS }
    verify { redirectConnection.connectTimeout = HTTP_CONNECT_TIMEOUT_MS }
    verify { redirectConnection.readTimeout = HTTP_READ_TIMEOUT_MS }
    verify { initialConnection.disconnect() }
    verify { redirectConnection.disconnect() }
  }

  @Test fun redirectWithoutLocationIsNotAnAuthenticationFailure() {
    val connection = mockk<HttpURLConnection>(relaxed = true)
    every { connection.responseCode } returns HttpURLConnection.HTTP_MOVED_TEMP
    every { connection.getHeaderField("Location") } returns null
    assertEquals(ModelUrlResult.UnexpectedResponse, probeModelUrl("https://example.com/model", null) { connection })
  }

  @Test fun htmlErrorKeepsItsActualStatus() {
    val initial = mockk<HttpURLConnection>(relaxed = true)
    val redirect = mockk<HttpURLConnection>(relaxed = true)
    every { initial.responseCode } returns HttpURLConnection.HTTP_MOVED_TEMP
    every { initial.getHeaderField("Location") } returns "https://cdn.example/model"
    every { redirect.responseCode } returns HttpURLConnection.HTTP_INTERNAL_ERROR
    every { redirect.contentType } returns "text/html"
    assertEquals(ModelUrlResult.Success(HttpURLConnection.HTTP_INTERNAL_ERROR),
      probeModelUrl("https://example.com/model", null) { if (it.contains("cdn.example")) redirect else initial })
  }

  @Test fun successfulHtmlIsNotTreatedAsAModelOrAuthenticationFailure() {
    val initial = mockk<HttpURLConnection>(relaxed = true)
    val redirect = mockk<HttpURLConnection>(relaxed = true)
    every { initial.responseCode } returns HttpURLConnection.HTTP_MOVED_TEMP
    every { initial.getHeaderField("Location") } returns "https://cdn.example/model"
    every { redirect.responseCode } returns HttpURLConnection.HTTP_OK
    every { redirect.contentType } returns "text/html"
    assertEquals(ModelUrlResult.UnexpectedResponse,
      probeModelUrl("https://example.com/model", "example") { if (it.contains("cdn.example")) redirect else initial })
  }

  @Test fun redirectedAuthenticationErrorsDoNotDiagnoseTheProviderToken() {
    val initial = mockk<HttpURLConnection>(relaxed = true)
    val redirect = mockk<HttpURLConnection>(relaxed = true)
    every { initial.responseCode } returns HttpURLConnection.HTTP_MOVED_TEMP
    every { initial.getHeaderField("Location") } returns "https://cdn.example/model"
    for (status in listOf(HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN)) {
      every { redirect.responseCode } returns status
      every { redirect.getHeaderField("X-Error-Code") } returns "GatedRepo"
      assertEquals(ModelUrlResult.UnexpectedResponse,
        probeModelUrl("https://huggingface.co/org/repo/resolve/main/model", "example") {
          if (it.contains("cdn.example")) redirect else initial
        })
    }
    verify(exactly = 0) { redirect.setRequestProperty("Authorization", any()) }
  }

  @Test fun onlyTheOriginalTrustedHttpsHostCanReportAGatedRepository() {
    val connection = mockk<HttpURLConnection>(relaxed = true)
    every { connection.responseCode } returns HttpURLConnection.HTTP_FORBIDDEN
    every { connection.getHeaderField("X-Error-Code") } returns "GatedRepo"
    assertEquals(ModelUrlResult.Success(HttpURLConnection.HTTP_FORBIDDEN, gatedRepository = true),
      probeModelUrl("https://huggingface.co/org/repo/resolve/main/model", "example") { connection })
    for (url in listOf("https://example.com/model", "http://127.0.0.1/model", "https://huggingface.co.example/model")) {
      assertEquals(ModelUrlResult.Success(HttpURLConnection.HTTP_FORBIDDEN),
        probeModelUrl(url, "example") { connection })
    }
    verify(exactly = 1) { connection.setRequestProperty("Authorization", "Bearer example") }
  }

  @Test fun rejectsPublicHttpUrlBeforeOpeningConnection() {
    val opened = mutableListOf<String>()
    val result = probeModelUrl("http://8.8.8.8/model.litertlm", "example") { url ->
      opened += url
      mockk(relaxed = true)
    }
    assertEquals(ModelUrlResult.Error("PublicHttpException"), result)
    assertEquals(emptyList<String>(), opened)
  }

  @Test fun rejectsRedirectFromOwnNetworkHttpToPublicHttp() {
    val initial = mockk<HttpURLConnection>(relaxed = true)
    every { initial.responseCode } returns HttpURLConnection.HTTP_MOVED_TEMP
    every { initial.getHeaderField("Location") } returns "http://8.8.8.8/model.litertlm"
    val opened = mutableListOf<String>()

    val result = probeModelUrl("http://192.168.1.5/model.litertlm", null) { url ->
      opened += url
      initial
    }
    assertEquals(ModelUrlResult.Error("PublicHttpException"), result)
    assertEquals(listOf("http://192.168.1.5/model.litertlm"), opened)
  }

  @Test fun aRelativeRenameKeepsTheTrustedHubAccessDecision() {
    val original = "https://huggingface.co/org/old/resolve/main/model"
    val renamed = "https://huggingface.co/org/new/resolve/main/model"
    val initial = mockk<HttpURLConnection>(relaxed = true)
    val redirect = mockk<HttpURLConnection>(relaxed = true)
    every { initial.responseCode } returns HttpURLConnection.HTTP_MOVED_TEMP
    every { initial.getHeaderField("Location") } returns "/org/new/resolve/main/model"
    every { redirect.responseCode } returns HttpURLConnection.HTTP_FORBIDDEN
    every { redirect.getHeaderField("X-Error-Code") } returns "GatedRepo"
    assertEquals(ModelUrlResult.Success(HttpURLConnection.HTTP_FORBIDDEN, gatedRepository = true),
      probeModelUrl(original, "example") { if (it == original) initial else {
        assertEquals(renamed, it)
        redirect
      } })
    verify { redirect.setRequestProperty("Authorization", "Bearer example") }
  }
}
