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

import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.allowlist.readModelFileTarget
import com.ollitert.llm.server.data.storage.HuggingFaceDownloadAccess
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Checks which chip a Hugging Face file needs by reading small parts of it. */
internal fun readHuggingFaceFileTarget(
  url: URL,
  getToken: () -> String?,
  open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
): ModelFileTarget = readModelFileTarget(rangeReader(url, open) { offset, length ->
  openHuggingFaceDownloadConnection(url, offset, HuggingFaceDownloadAccess.IF_REQUIRED, getToken, length, open)
})

/** Checks which chip a ModelScope file needs by reading small parts of it. */
internal fun readModelScopeFileTarget(
  url: URL,
  token: String?,
  open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
): ModelFileTarget = readModelFileTarget(rangeReader(url, open) { offset, length ->
  openModelScopeDownloadConnection(url, token, offset, length, open)
})

/**
 * Reads ranges of one file. Both providers redirect to a signed storage link that stays valid for a
 * while, so later reads go directly there instead of using up the provider's request limit.
 */
private fun rangeReader(
  url: URL,
  open: (URL) -> HttpURLConnection,
  openFromProvider: (offset: Long, length: Int) -> HttpURLConnection,
): (Long, Int) -> ByteArray {
  var storageUrl: URL? = null
  return { offset, length ->
    val fromStorage = storageUrl?.let { storage ->
      try {
        open(storage).apply {
          configureDownloadRequest(offset, length)
          instanceFollowRedirects = false
        }.readRange(offset, length)
      } catch (_: IOException) {
        // The link can expire, so ask the provider for a new one.
        null
      }
    }
    fromStorage ?: openFromProvider(offset, length).let { connection ->
      storageUrl = connection.url?.takeIf { it.host != url.host }
      connection.readRange(offset, length)
    }
  }
}

private fun HttpURLConnection.readRange(offset: Long, length: Int): ByteArray = try {
  val status = responseCode
  // A server that ignores the range answers 200 with the start of the file.
  if (status != HttpURLConnection.HTTP_PARTIAL && !(status == HttpURLConnection.HTTP_OK && offset == 0L)) {
    throw IOException("Range request returned HTTP $status")
  }
  val buffer = ByteArray(length)
  var count = 0
  inputStream.use { input ->
    while (count < length) {
      val read = input.read(buffer, count, length - count)
      if (read < 0) break
      count += read
    }
  }
  buffer.copyOf(count)
} finally {
  disconnect()
}
