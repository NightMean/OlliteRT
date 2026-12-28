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

package com.ollitert.llm.server.diagnostics

/**
 * Same functions as [android.util.Log], but everything except debug messages also goes to the
 * [DiagnosticLog] on disk. Android's own log has a fixed size that all apps share, so it often
 * holds only the last minutes when a user exports it.
 *
 * Use [android.util.Log] directly for a message that can quote a prompt or an answer.
 */
object Log {
  @Volatile internal var diagnosticLog: DiagnosticLog? = null

  fun d(tag: String, message: String, error: Throwable? = null): Int =
    if (error == null) android.util.Log.d(tag, message) else android.util.Log.d(tag, message, error)

  fun i(tag: String, message: String, error: Throwable? = null): Int {
    diagnosticLog?.write('I', tag, message, error, isImportant = false)
    return if (error == null) android.util.Log.i(tag, message) else android.util.Log.i(tag, message, error)
  }

  /** An information that must stay readable for days, so it is not stored with the many request messages. */
  fun note(tag: String, message: String): Int {
    diagnosticLog?.write('I', tag, message, error = null, isImportant = true)
    return android.util.Log.i(tag, message)
  }

  /** A [note] with the memory, storage, and heat at this moment. */
  fun noteWithState(tag: String, message: String): Int {
    diagnosticLog?.write('I', tag, message, error = null, isImportant = true, hasState = true)
    return android.util.Log.i(tag, message)
  }

  fun w(tag: String, message: String, error: Throwable? = null): Int {
    diagnosticLog?.write('W', tag, message, error, isImportant = true)
    return if (error == null) android.util.Log.w(tag, message) else android.util.Log.w(tag, message, error)
  }

  fun e(tag: String, message: String, error: Throwable? = null): Int {
    diagnosticLog?.write('E', tag, message, error, isImportant = true)
    return if (error == null) android.util.Log.e(tag, message) else android.util.Log.e(tag, message, error)
  }
}
