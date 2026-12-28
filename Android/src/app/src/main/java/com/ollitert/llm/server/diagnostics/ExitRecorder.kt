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

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.google.protobuf.InvalidProtocolBufferException
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.createDirectories
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.repository.RequestLogStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TAG = "OlliteRT.ExitRecorder"
private const val EXIT_RECORD_ATTEMPTS = 3
private const val EXIT_RECORD_RETRY_MS = 2_000L
private const val MAX_LAST_MESSAGES = 30
private const val MAX_LAST_MESSAGES_CHARS = 12_000
private const val MAX_READ_LOG_BYTES = 128 * 1024
private const val MAX_REPORTS = 3
private const val REPORT_AGE_MS = 7 * 24 * 3_600_000L
private const val FLUSH_TIMEOUT_MS = 2_000L
private const val MAX_ANR_REPORT_CHARS = 200_000

/** What a process did, stored on disk because a process that Android ends cannot report it. */
@Serializable
internal data class ProcessState(val pid: Int, val status: ServerStatus, val modelName: String?, val since: Long) {
  val isServerActive: Boolean get() = status == ServerStatus.LOADING || status == ServerStatus.RUNNING

  fun describe(): String = when (status) {
    ServerStatus.LOADING -> "while the model '$modelName' was loading"
    ServerStatus.RUNNING -> "while the server was running with '$modelName'"
    ServerStatus.ERROR -> "after a server error"
    ServerStatus.STOPPED -> "while the server was stopped"
  }
}

/** The event about an exit. The Logs tab forgets its entries when the app ends, so this is on disk. */
@Serializable
internal data class ExitReport(val timestamp: Long, val message: String, val level: LogLevel, val modelName: String?, val body: String) {
  /** The same at each start, so that the entry is there only once when the user stores the logs. */
  fun toEntry() = RequestLogEntry(
    id = "exit-$timestamp",
    timestamp = timestamp,
    method = "EVENT",
    path = message,
    modelName = modelName,
    level = level,
    eventCategory = EventCategory.SERVER,
    requestBody = body,
  )
}

private fun reportsFile(context: Context) = File(diagnosticsDirectory(context), "exits.json")

/** After the user clears the Logs tab, its events about earlier exits must not come back at the next start. */
internal fun forgetEarlierExits(context: Context) {
  reportsFile(context).delete()
}

/** Finds out at each start why the previous process of the app ended. */
internal class ExitRecorder(
  private val context: Context,
  private val log: DiagnosticLog,
  private val incidents: IncidentFiles,
) {
  private val stateFile = File(diagnosticsDirectory(context), "process_state.json")
  private val reportsFile = reportsFile(context)

  /** Call it before [storeServerState], which replaces this value. */
  fun readPreviousState(): ProcessState? = read(stateFile)

  /**
   * Android starts the app in the background after a crash, often long before the user opens it.
   * So the Logs tab gets the reports of the last days at each start.
   */
  fun showEarlierExits() = RequestLogStore.loadEntries(readReports().map { it.toEntry() })

  private fun readReports(): List<ExitReport> =
    read<List<ExitReport>>(reportsFile).orEmpty().filter { System.currentTimeMillis() - it.timestamp < REPORT_AGE_MS }

  private inline fun <reified Value> read(file: File): Value? = try {
    file.takeIf { it.exists() }?.let { Json.decodeFromString<Value>(it.readText()) }
  } catch (e: IOException) {
    Log.w(TAG, "Could not read ${file.name}", e)
    null
  } catch (e: SerializationException) {
    Log.w(TAG, "Could not read ${file.name}", e)
    null
  }

  private fun store(file: File, json: String) {
    try {
      createDirectories(diagnosticsDirectory(context))
      val next = File(file.path + ".tmp")
      next.writeText(json)
      if (!next.renameTo(file)) throw IOException("Could not replace ${file.name}")
    } catch (e: IOException) {
      Log.w(TAG, "Could not store ${file.name}", e)
    }
  }

  suspend fun storeServerState() {
    combine(ServerMetrics.status, ServerMetrics.activeModelName) { status, modelName -> status to modelName }
      .distinctUntilChanged()
      .collect { (status, modelName) ->
        store(stateFile, Json.encodeToString(ProcessState(Process.myPid(), status, modelName, System.currentTimeMillis())))
      }
  }

  suspend fun recordPreviousExit(previous: ProcessState) {
    log.flush(FLUSH_TIMEOUT_MS)
    val earlierMessages = log.readEnd(MAX_READ_LOG_BYTES)
      .let { messages -> messages.take(messages.indexOfLast { APP_START_MARK in it }.coerceAtLeast(0)) }
    val lastMessages = earlierMessages.takeLast(MAX_LAST_MESSAGES)
      .joinToString("\n")
      .takeLast(MAX_LAST_MESSAGES_CHARS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      try {
        findExit(previous)?.let { return record(previous, it, lastMessages) }
      } catch (e: RuntimeException) {
        // The system service can fail, for example when the phone has just started.
        Log.w(TAG, "Could not ask Android for the last exit", e)
      }
    }
    val bootTime = System.currentTimeMillis() - SystemClock.elapsedRealtime()
    val wasRestarted = previous.since < bootTime
    // Android 10 does not know the reason, but the app has recorded its own crash. An older crash does not count.
    val hasCrashed = earlierMessages.takeLastWhile { APP_START_MARK !in it }.any { "/$CRASH_TAG: " in it }
    val cause = when {
      hasCrashed -> "crash"
      wasRestarted -> "the phone was restarted"
      else -> "Android gives no reason"
    }
    val level = if (hasCrashed || (!wasRestarted && previous.isServerActive)) LogLevel.ERROR else null
    report(previous, System.currentTimeMillis(), cause, level, "", null, lastMessages)
  }

  /** Android can add the exit, and later its crash report, after the app has started again. */
  @RequiresApi(Build.VERSION_CODES.R)
  private suspend fun findExit(previous: ProcessState): ApplicationExitInfo? {
    val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
    var exit: ApplicationExitInfo? = null
    repeat(EXIT_RECORD_ATTEMPTS) { attempt ->
      if (attempt > 0) delay(EXIT_RECORD_RETRY_MS)
      exit = manager.getHistoricalProcessExitReasons(context.packageName, previous.pid, 1).firstOrNull()
        // Android uses process numbers again after a restart of the phone.
        ?.takeIf { it.timestamp >= previous.since }
      val isReportMissing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        exit?.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && !hasReport(exit)
      if (exit != null && !isReportMissing) return exit
    }
    return exit
  }

  @RequiresApi(Build.VERSION_CODES.R)
  private fun hasReport(exit: ApplicationExitInfo): Boolean = try {
    exit.traceInputStream?.use { true } == true
  } catch (_: IOException) {
    false
  }

  @RequiresApi(Build.VERSION_CODES.R)
  private fun record(previous: ProcessState, exit: ApplicationExitInfo, lastMessages: String) {
    var fullReport: String? = null
    val report = try {
      when (exit.reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> exit.traceInputStream?.use(::describeNativeCrash)
        ApplicationExitInfo.REASON_ANR -> {
          fullReport = exit.traceInputStream?.bufferedReader()?.use { reader ->
            CharArray(MAX_ANR_REPORT_CHARS).let { removeSecrets(String(it, 0, reader.readFully(it))) }
          }
          fullReport?.let(::mainThreadOf)
        }
        else -> null
      }
    } catch (e: InvalidProtocolBufferException) {
      // On Android 11 the report is not available, and a device can have its own format.
      "crash report not readable: ${e.message}"
    } catch (e: IOException) {
      "crash report not readable: ${e.message}"
    }
    val details = listOfNotNull(
      "time: ${DiagnosticLog.timestamp(exit.timestamp)}",
      "reason: ${exit.reason}, status ${exit.status}, importance ${exit.importance}",
      exit.description?.let { "description: ${removeSecrets(it)}" },
      // Zero when the process ended before Android measured it.
      exit.rss.takeIf { it > 0 }?.let { "memory: ${it / 1024} MB in RAM" },
      report,
    ).joinToString("\n")
    val level = exitLevel(exit.reason, previous.isServerActive)
    report(previous, exit.timestamp, exitCause(exit.reason, exit.status), level, details, fullReport, lastMessages)
  }

  private fun report(
    previous: ProcessState,
    time: Long,
    cause: String,
    level: LogLevel?,
    details: String,
    fullReport: String?,
    lastMessages: String,
  ) {
    val message = "App stopped ${previous.describe()}: $cause"
    Log.note(TAG, "$message\n$details".trimEnd())
    if (level == null) return
    val body = listOf(details, "Last messages:\n$lastMessages").filter { it.isNotEmpty() }.joinToString("\n\n")
    val report = ExitReport(time, message, level, previous.modelName, body)
    store(reportsFile, Json.encodeToString((readReports().filter { it.timestamp != time } + report).takeLast(MAX_REPORTS)))
    RequestLogStore.add(report.toEntry())
    if (level == LogLevel.ERROR) incidents.write("exit", listOfNotNull(message, body, fullReport).joinToString("\n\n"))
  }
}

private fun java.io.Reader.readFully(buffer: CharArray): Int {
  var count = 0
  while (count < buffer.size) {
    val read = read(buffer, count, buffer.size - count)
    if (read < 0) break
    count += read
  }
  return count
}

@SuppressLint("InlinedApi") // Plain numbers. Older versions of Android do not send the newer ones.
internal fun exitCause(reason: Int, status: Int): String = when (reason) {
  ApplicationExitInfo.REASON_LOW_MEMORY -> "Android needed the memory"
  ApplicationExitInfo.REASON_CRASH -> "crash"
  ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash in native code, for example in the model runtime or a GPU driver"
  ApplicationExitInfo.REASON_ANR -> "the app did not respond"
  ApplicationExitInfo.REASON_SIGNALED ->
    // Devices without support for the low memory reason report this instead.
    if (status == 9) "killed with signal 9, often because of low memory" else "killed with signal $status"
  ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android stopped it because of high resource use"
  ApplicationExitInfo.REASON_USER_REQUESTED -> "stopped by the user, by an update, or by a battery manager"
  ApplicationExitInfo.REASON_USER_STOPPED -> "the Android user was stopped"
  ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "the app could not start"
  ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "a permission was changed"
  ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "a system service that it used was stopped"
  ApplicationExitInfo.REASON_EXIT_SELF -> "it ended itself with status $status"
  ApplicationExitInfo.REASON_FREEZER -> "Android could not pause it"
  ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "the app was disabled or changed"
  ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "the app was updated"
  else -> "stopped by Android (reason $reason)"
}

/** Null when the exit is normal, such as the end of an app that was in the background. */
@SuppressLint("InlinedApi")
internal fun exitLevel(reason: Int, isServerActive: Boolean): LogLevel? = when (reason) {
  ApplicationExitInfo.REASON_CRASH,
  ApplicationExitInfo.REASON_CRASH_NATIVE,
  ApplicationExitInfo.REASON_ANR,
  ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> LogLevel.ERROR
  // Android documents "other" as not caused by the app, for example an update of the system.
  ApplicationExitInfo.REASON_OTHER,
  ApplicationExitInfo.REASON_USER_REQUESTED,
  ApplicationExitInfo.REASON_USER_STOPPED,
  ApplicationExitInfo.REASON_PERMISSION_CHANGE,
  ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
  ApplicationExitInfo.REASON_PACKAGE_UPDATED -> LogLevel.WARNING.takeIf { isServerActive }
  else -> LogLevel.ERROR.takeIf { isServerActive }
}
