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

package com.ollitert.llm.server.ui.modelrepos

import android.content.Context
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.allowlist.SourceError
import com.ollitert.llm.server.data.allowlist.httpStatusOfLastError

/** The text that the user sees for a stored `Repository.lastError`. */
internal fun Context.sourceErrorText(lastError: String): String =
  when (val status = httpStatusOfLastError(lastError)) {
    null -> getString(SourceError.fromCode(lastError).textRes)
    401, 403 -> getString(R.string.repo_error_access_denied)
    404 -> getString(R.string.repo_error_not_found)
    else -> getString(R.string.repo_error_http, status)
  }

private val SourceError.textRes: Int
  get() = when (this) {
    SourceError.NO_CONNECTION -> R.string.repo_error_no_connection
    SourceError.TIMEOUT -> R.string.repo_error_timeout
    SourceError.CONNECTION_FAILED -> R.string.repo_error_connection_failed
    SourceError.SECURE_CONNECTION_FAILED -> R.string.repo_error_secure_connection_failed
    SourceError.INVALID_URL -> R.string.repo_error_invalid_url
    SourceError.REDIRECT_REFUSED -> R.string.repo_error_redirect_refused
    SourceError.TOO_LARGE -> R.string.repo_error_too_large
    SourceError.INVALID_LIST -> R.string.repo_error_invalid_model_list
    SourceError.PUBLIC_HTTP_REFUSED -> R.string.http_only_in_own_network
    SourceError.UNKNOWN -> R.string.repo_error_unknown
  }
