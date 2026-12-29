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

package com.ollitert.llm.server.ui.common

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.net.toUri
import com.ollitert.llm.server.R

/** Opens [url] in the browser, or tells the user when this phone has no app for it and returns false. */
internal fun Context.openLink(url: String): Boolean =
  openOrExplain(R.string.error_no_app_for_link) { startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }

/**
 * Runs [open], which starts another app or a system screen.
 *
 * Android throws when the phone does not have it, or does not let this app open it. An uncaught
 * exception would close the app, so this shows [messageResId] and returns false.
 */
internal inline fun Context.openOrExplain(
  @StringRes messageResId: Int = R.string.error_screen_not_available,
  open: () -> Unit,
): Boolean {
  try {
    open()
    return true
  } catch (_: ActivityNotFoundException) {
  } catch (_: SecurityException) {
  }
  Toast.makeText(this, messageResId, Toast.LENGTH_LONG).show()
  return false
}
