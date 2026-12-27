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

import java.io.IOException
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

private const val HTTP_ERROR_PREFIX = "HTTP "

/** Why a model list could not be loaded. The [code] is stored with the source, so it must not change. */
enum class SourceError(val code: String) {
  NO_CONNECTION("no_connection"),
  TIMEOUT("timeout"),
  CONNECTION_FAILED("connection_failed"),
  SECURE_CONNECTION_FAILED("secure_connection_failed"),
  INVALID_URL("invalid_url"),
  REDIRECT_REFUSED("redirect_refused"),
  TOO_LARGE("too_large"),
  INVALID_LIST("invalid_list"),
  PUBLIC_HTTP_REFUSED("public_http_refused"),
  UNKNOWN("unknown");

  companion object {
    fun of(e: IOException): SourceError = when (e) {
      is UnknownHostException -> NO_CONNECTION
      is SocketTimeoutException -> TIMEOUT
      // A connection that is lost during the download is a plain SSLException.
      is SSLHandshakeException, is SSLPeerUnverifiedException -> SECURE_CONNECTION_FAILED
      is MalformedURLException -> INVALID_URL
      else -> CONNECTION_FAILED
    }

    /** Earlier versions stored the text of the exception, which is no code and must not reach the user. */
    fun fromCode(code: String): SourceError = entries.firstOrNull { it.code == code } ?: UNKNOWN
  }
}

/** The value of `Repository.lastError` for this result. Empty for a success. */
fun FetchResult.toLastError(): String = when (this) {
  is FetchResult.Success -> ""
  is FetchResult.HttpError -> "$HTTP_ERROR_PREFIX$code"
  is FetchResult.NetworkError -> error.code
  FetchResult.PublicHttpRefused -> SourceError.PUBLIC_HTTP_REFUSED.code
}

/** The HTTP status in a stored `Repository.lastError`, or null when it holds a [SourceError] code. */
fun httpStatusOfLastError(lastError: String): Int? =
  if (lastError.startsWith(HTTP_ERROR_PREFIX)) lastError.removePrefix(HTTP_ERROR_PREFIX).toIntOrNull() else null
