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
import com.ollitert.llm.server.data.prefs.HTTP_CONNECT_TIMEOUT_MS
import com.ollitert.llm.server.data.prefs.HTTP_READ_TIMEOUT_MS

import com.ollitert.llm.server.diagnostics.Log
import java.io.IOException
import java.io.Reader
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

private const val TAG = "OlliteRT.HttpFetcher"
private const val HTTP_ERROR_PREFIX_CHARS = 4096

/** Error bodies are optional hints. A read failure must preserve the HTTP status. */
internal fun HttpURLConnection.readErrorPrefix(): String? = try {
  errorStream?.bufferedReader()?.use { it.readBoundedText(HTTP_ERROR_PREFIX_CHARS, allowTruncation = true) }
} catch (_: IOException) {
  null
}

/** Returns null when the response exceeds the limit, unless the caller only needs a prefix. */
internal fun Reader.readBoundedText(maxChars: Int, allowTruncation: Boolean = false): String? {
  require(maxChars >= 0)
  val text = StringBuilder()
  val buffer = CharArray(minOf(DEFAULT_BUFFER_SIZE, maxChars))
  while (text.length < maxChars) {
    val count = read(buffer, 0, minOf(buffer.size, maxChars - text.length))
    if (count < 0) return text.toString()
    text.append(buffer, 0, count)
  }
  return if (allowTruncation || read() < 0) text.toString() else null
}

sealed class FetchResult {
  data class Success(val body: String) : FetchResult()
  data class HttpError(val code: Int) : FetchResult()
  data class NetworkError(val error: SourceError) : FetchResult()
  /** An http:// address outside the user's own network. */
  data object PublicHttpRefused : FetchResult()
}

/** Users attach the log to public issues, and each other part of a link can hold an access token. */
private fun loggableUrl(url: String): String =
  try { URL(url).run { "$protocol://$host" + if (port >= 0) ":$port" else "" } } catch (_: MalformedURLException) { "invalid URL" }

fun fetchBounded(
  url: String,
  userAgent: String,
  redirectCount: Int = 0,
  openConnection: (String) -> HttpURLConnection = ::defaultOpenConnection,
): String? = when (val result = fetchBoundedResult(url, userAgent, redirectCount, openConnection)) {
  is FetchResult.Success -> result.body
  else -> null
}

fun fetchBoundedResult(
  url: String,
  userAgent: String,
  redirectCount: Int = 0,
  openConnection: (String) -> HttpURLConnection = ::defaultOpenConnection,
): FetchResult {
  if (redirectCount > MAX_REDIRECTS) {
    Log.w(TAG, "Too many redirects for ${loggableUrl(url)}")
    return FetchResult.NetworkError(SourceError.REDIRECT_REFUSED)
  }
  val connection = try {
    requireOwnNetworkForHttp(URL(url))
    openConnection(url)
  } catch (_: PublicHttpException) {
    Log.w(TAG, "Rejecting http outside the own network for ${loggableUrl(url)}")
    return FetchResult.PublicHttpRefused
  } catch (e: UnknownHostException) {
    Log.w(TAG, "Unknown host for ${loggableUrl(url)}")
    return FetchResult.NetworkError(SourceError.of(e))
  } catch (e: Exception) {
    Log.w(TAG, "Invalid URL (${e.javaClass.simpleName})")
    return FetchResult.NetworkError(SourceError.INVALID_URL)
  }
  try {
    connection.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
    connection.readTimeout = HTTP_READ_TIMEOUT_MS
    connection.setRequestProperty("User-Agent", userAgent)
    connection.instanceFollowRedirects = false
    val code = connection.responseCode
    if (code == 301 || code == 302 || code == 307 || code == 308) {
      val location = connection.getHeaderField("Location")
      if (location == null) {
        Log.w(TAG, "Redirect with no Location header")
        return FetchResult.NetworkError(SourceError.REDIRECT_REFUSED)
      }
      // The target can be relative. Hugging Face answers so for small files, such as a model list.
      val current = URL(url)
      val target = try { URL(current, location) } catch (_: MalformedURLException) { null }
      if (current.protocol == "https" && target?.protocol == "http") {
        Log.w(TAG, "Rejecting HTTPS→HTTP redirect downgrade from ${loggableUrl(url)}")
        return FetchResult.NetworkError(SourceError.REDIRECT_REFUSED)
      }
      if (target?.protocol == "https" || target?.protocol == "http") {
        connection.disconnect()
        return fetchBoundedResult(target.toString(), userAgent, redirectCount + 1, openConnection)
      }
      Log.w(TAG, "Rejecting redirect to unsupported protocol from ${loggableUrl(url)}")
      return FetchResult.NetworkError(SourceError.REDIRECT_REFUSED)
    }
    if (code !in 200..299) {
      Log.w(TAG, "Fetch failed: HTTP $code for ${loggableUrl(url)}")
      return FetchResult.HttpError(code)
    }
    val contentLength = connection.getHeaderField("Content-Length")?.toLongOrNull()
    if (contentLength != null && contentLength > MAX_ALLOWLIST_RESPONSE_BYTES) {
      Log.w(TAG, "Response with $contentLength bytes is too large for ${loggableUrl(url)}")
      return FetchResult.NetworkError(SourceError.TOO_LARGE)
    }
    val body = connection.inputStream.bufferedReader().use { it.readBoundedText(MAX_ALLOWLIST_RESPONSE_BYTES.toInt()) }
    if (body == null) {
      Log.w(TAG, "Response is too large for ${loggableUrl(url)}")
      return FetchResult.NetworkError(SourceError.TOO_LARGE)
    }
    return FetchResult.Success(body)
  } catch (e: IOException) {
    // Other exceptions, such as the one for an invalid host, can hold the complete URL with a token.
    val detail = if (e is SocketException || e is SocketTimeoutException || e is SSLException) ": ${e.message}" else ""
    Log.w(TAG, "Network error fetching ${loggableUrl(url)} (${e.javaClass.simpleName}$detail)")
    return FetchResult.NetworkError(SourceError.of(e))
  } finally {
    connection.disconnect()
  }
}

// ── Model URL probing ────────────────────────────────────────────────────

sealed class ModelUrlResult {
  data class Success(val code: Int, val gatedRepository: Boolean = false) : ModelUrlResult()
  data class Error(val message: String) : ModelUrlResult()
  data object UnexpectedResponse : ModelUrlResult()
}

internal fun probeModelUrl(
  modelUrl: String,
  accessToken: String?,
  openConnection: (String) -> HttpURLConnection = { URL(it).openConnection() as HttpURLConnection },
): ModelUrlResult {
  try {
    val original = URL(modelUrl)
    var current = original
    var trustedHubOrigin = isHuggingFaceUrl(modelUrl)
    var redirects = 0
    while (true) {
      requireOwnNetworkForHttp(current)
      val connection = openConnection(current.toString())
      try {
        connection.requestMethod = "HEAD"
        connection.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
        connection.readTimeout = HTTP_READ_TIMEOUT_MS
        connection.instanceFollowRedirects = false
        if (trustedHubOrigin && accessToken != null) {
          connection.setRequestProperty("Authorization", "Bearer $accessToken")
        }

        val code = connection.responseCode
        if (code in 300..399) {
          if (++redirects > MAX_REDIRECTS) return ModelUrlResult.UnexpectedResponse
          val location = connection.getHeaderField("Location") ?: return ModelUrlResult.UnexpectedResponse
          val next = URL(current, location)
          if (next.userInfo != null || next.protocol !in listOf("http", "https") ||
            (current.protocol == "https" && next.protocol != "https")
          ) return ModelUrlResult.UnexpectedResponse
          // Once a link goes to storage, a subsequent redirect cannot regain provider credentials.
          trustedHubOrigin = trustedHubOrigin && next.hasSameOriginAs(original)
          current = next
          continue
        }

        if (redirects > 0 && !trustedHubOrigin &&
          (code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN)
        ) return ModelUrlResult.UnexpectedResponse
        if (redirects > 0 && code in 200..299 && connection.contentType.orEmpty().contains("text/html", ignoreCase = true)) {
          return ModelUrlResult.UnexpectedResponse
        }

        val gatedRepository = trustedHubOrigin && code == HttpURLConnection.HTTP_FORBIDDEN &&
          connection.getHeaderField("X-Error-Code") == "GatedRepo"
        return ModelUrlResult.Success(code, gatedRepository)
      } finally {
        connection.disconnect()
      }
    }
  } catch (e: Exception) {
    // Callers log this result. Exception messages can include signed URLs.
    return ModelUrlResult.Error(e.javaClass.simpleName)
  }
}

internal fun URL.hasSameOriginAs(other: URL): Boolean =
  protocol == other.protocol && host.equals(other.host, ignoreCase = true) && effectivePort() == other.effectivePort()

private fun URL.effectivePort(): Int = if (port == -1) defaultPort else port

// ── Token helpers ────────────────────────────────────────────────────────

/** Normalizes the single configured Hugging Face token used by downloads and resumed work. */
internal fun configuredHfTokenOrNull(rawToken: String): String? =
  rawToken.trim().takeIf { it.isNotEmpty() }

/**
 * True when it is safe to attach the user's Hugging Face bearer token to requests
 * for [url]. Allowlist entries and user-added repos can declare arbitrary download
 * URLs — a hostile repo operator must never receive the credential, so the token
 * is scoped to HTTPS on huggingface.co and its subdomains.
 */
internal fun isHuggingFaceUrl(url: String): Boolean {
  val endpoint = try {
    URL(url)
  } catch (_: java.net.MalformedURLException) {
    return false
  }
  val host = endpoint.host.lowercase()
  return endpoint.protocol == "https" && endpoint.userInfo == null &&
    (host == "huggingface.co" || host.endsWith(".huggingface.co"))
}

private fun defaultOpenConnection(url: String): HttpURLConnection =
  URL(url).openConnection() as HttpURLConnection

