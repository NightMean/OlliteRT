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

import com.ollitert.llm.server.common.createDirectories
import java.io.File
import java.io.IOException

private const val TAG = "OlliteRT.Incidents"
private const val MAX_FILES_PER_KIND = 3
private const val MAX_INCIDENT_LOG_LINES = 2_000

/**
 * Reports about single problems. Each holds the system log of that moment, which also has the
 * messages of the model runtime. Android soon replaces them with those of other apps.
 */
internal class IncidentFiles(private val directory: File) {
  val files: List<File>
    get() = directory.listFiles { file -> file.extension == "txt" }.orEmpty().sortedBy { it.lastModified() }

  @Synchronized
  fun write(kind: String, details: String) {
    try {
      createDirectories(directory)
      val file = File(directory, "$kind-${DiagnosticLog.timestamp(System.currentTimeMillis()).filter(Char::isDigit)}.txt")
      file.bufferedWriter().use { out ->
        out.append(removeSecrets(details)).append("\n\n--- System log ---\n")
        copySystemLog(out, MAX_INCIDENT_LOG_LINES)
      }
    } catch (e: IOException) {
      Log.w(TAG, "Could not write an incident report", e)
    } finally {
      files.filter { it.name.startsWith("$kind-") }.dropLast(MAX_FILES_PER_KIND).forEach { it.delete() }
    }
  }
}
