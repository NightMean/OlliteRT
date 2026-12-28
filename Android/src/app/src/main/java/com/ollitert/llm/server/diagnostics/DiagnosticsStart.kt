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

import android.content.Context
import android.os.Build
import android.os.Process
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.common.BuildInfo
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Every start of the app begins with this text in the log. */
internal const val APP_START_MARK = "=== App start"

internal const val CRASH_TAG = "OlliteRT.Crash"
private const val STATE_INTERVAL_MS = 30 * 60_000L
private const val CRASH_FLUSH_TIMEOUT_MS = 500L

internal fun diagnosticsDirectory(context: Context) = File(context.noBackupFilesDir, "diagnostics")

/** Starts the log on disk and records crashes in it. Call it before everything else at app start. */
internal fun startDiagnosticLog(context: Context): DiagnosticLog {
  val log = DiagnosticLog(diagnosticsDirectory(context), describeState = { describeDeviceState(context) })
  Log.diagnosticLog = log
  incidentFiles = IncidentFiles(diagnosticsDirectory(context))
  recordCrashes(log)
  return log
}

/** The first line of each app start. */
internal fun noteAppStart() = Log.note(
  "OlliteRT.App",
  "$APP_START_MARK: process ${Process.myPid()}, ${BuildConfig.VERSION_NAME} (${BuildInfo.gitHash}, ${BuildConfig.BUILD_TYPE}), " +
    "${Build.MANUFACTURER} ${Build.MODEL}, API ${Build.VERSION.SDK_INT} ===",
)

/** Shows over days whether the memory fills up or the phone gets hot. */
internal fun CoroutineScope.recordStateRegularly() = launch {
  while (true) {
    // Does not wake the phone, so the time between two notes can be longer.
    delay(STATE_INTERVAL_MS)
    if (ServerMetrics.status.value == ServerStatus.RUNNING) {
      Log.noteWithState("OlliteRT.App", "Server is running, ${ServerMetrics.requestCount.value} requests, ${ServerMetrics.errorCount.value} errors")
    }
  }
}

/** Reports why the previous process ended, and stores what this one does for the next report. */
internal fun CoroutineScope.recordExits(context: Context, log: DiagnosticLog) = launch {
  val recorder = ExitRecorder(context, log, IncidentFiles(diagnosticsDirectory(context)))
  val previous = recorder.readPreviousState()
  // Not a child of this job, so that a failed report does not end it.
  this@recordExits.launch { recorder.storeServerState() }
  recorder.showEarlierExits()
  previous?.let { recorder.recordPreviousExit(it) }
}

private fun recordCrashes(log: DiagnosticLog) {
  val next = Thread.getDefaultUncaughtExceptionHandler()
  Thread.setDefaultUncaughtExceptionHandler { thread, error ->
    try {
      log.writeNow('E', CRASH_TAG, "The app crashed in thread '${thread.name}'", error)
      log.flush(CRASH_FLUSH_TIMEOUT_MS)
    } catch (_: Throwable) {
      // For example no memory is left. The crash itself must still reach Android.
    }
    next?.uncaughtException(thread, error)
  }
}
