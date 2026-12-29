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

import android.os.SystemClock
import com.ollitert.llm.server.common.createDirectories
import com.ollitert.llm.server.data.model.ErrorKind
import com.ollitert.llm.server.service.inference.InferenceMetricsCollector
import com.ollitert.llm.server.service.inference.MODEL_INIT_FAILED
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

private const val TAG = "OlliteRT.Incidents"
private const val MAX_FILES_PER_KIND = 3
private const val MAX_INCIDENT_LOG_LINES = 2_000

/** A client can repeat a failing request each second, and one report of the same time is enough. */
private const val MIN_INTERVAL_MS = 10 * 60_000L

@Volatile internal var incidentFiles: IncidentFiles? = null

/**
 * Keeps the system log of a failure. The model runtime writes the exact cause only there, and the
 * error that the app gets is often general.
 */
internal fun recordIncident(kind: String, message: String, error: Throwable) =
  writeInBackground(kind) { "${removeSecrets(message)}\n${describeError(error)}\n${stackTraceOf(error)}" }

/**
 * Leaves out what a client causes (a cancelled request, a prompt that is too long) and a model that
 * did not load, which has its own report. They would block the report of a real failure for a while.
 */
internal fun recordInferenceFailure(kind: String, message: String, error: Throwable) {
  if (error is CancellationException || error.message.orEmpty().startsWith(MODEL_INIT_FAILED)) return
  if (InferenceMetricsCollector.classifyLlmError(error.message.orEmpty()) == ErrorKind.CONTEXT_OVERFLOW) return
  recordIncident(kind, message, error)
}

/** Keeps where the threads of the app are, for a native call that does not return. */
internal fun recordHang(kind: String, message: String) = writeInBackground(kind) {
  val threads = Thread.getAllStackTraces().filterValues { frames -> frames.any { it.className.startsWith("com.ollitert.") } }
  threads.entries.joinToString("\n\n", prefix = "${removeSecrets(message)}\n\n") { (thread, frames) ->
    frames.joinToString("\n", prefix = "thread '${thread.name}' ${thread.state}\n") { "  at $it" }
  }
}

private fun writeInBackground(kind: String, details: () -> String) {
  val files = incidentFiles ?: return
  // Before the thread starts, because a slow report would make the threads of the next failures wait.
  if (!files.isDue(kind)) return
  try {
    thread(isDaemon = true, name = "OlliteRT-Incident") {
      try {
        files.write(kind, details())
      } catch (e: Throwable) {
        Log.w(TAG, "Could not write an incident report", e)
      }
    }
  } catch (e: Throwable) {
    // No memory for a thread. The caller still has to clean up after its own failure.
    Log.w(TAG, "Could not start an incident report", e)
  }
}

/**
 * Reports about single problems. Each holds the system log of that moment, which also has the
 * messages of the model runtime. Android soon replaces them with those of other apps.
 */
internal class IncidentFiles(private val directory: File) {
  val files: List<File>
    get() = directory.listFiles { file -> file.extension == "txt" }.orEmpty().sortedBy { it.lastModified() }

  private val lastReports = ConcurrentHashMap<String, Long>()

  /** True for the first problem of this [kind] in [MIN_INTERVAL_MS]. */
  fun isDue(kind: String): Boolean {
    val now = SystemClock.elapsedRealtime()
    var isDue = false
    lastReports.compute(kind) { _, last ->
      isDue = last == null || now - last >= MIN_INTERVAL_MS
      if (isDue) now else last
    }
    return isDue
  }

  private fun filesOf(kind: String) = files.filter { it.name.startsWith("$kind-") }

  /** The caller removes private data from [details]. */
  @Synchronized
  fun write(kind: String, details: String) {
    val file = File(directory, "$kind-${DiagnosticLog.timestamp(System.currentTimeMillis()).filter(Char::isDigit)}.txt")
    try {
      createDirectories(directory)
      file.bufferedWriter().use { out ->
        out.append(details).append("\n\n--- System log ---\n")
        copySystemLog(out, MAX_INCIDENT_LOG_LINES)
      }
    } catch (e: IOException) {
      Log.w(TAG, "Could not write an incident report", e)
    } finally {
      // Without the new file, because a changed clock can make it look like the oldest.
      (filesOf(kind) - file).dropLast(MAX_FILES_PER_KIND - 1).forEach { it.delete() }
    }
  }
}
