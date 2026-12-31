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

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.activeName
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.runtime.GpuAvailability
import java.io.IOException
import java.io.Writer

private const val MAX_LISTED_FILES = 200
internal const val EXPORT_FLUSH_TIMEOUT_MS = 2_000L

/** What a problem report must say about the installation, the phone, and the server, by section. */
internal fun readDiagnosticFacts(context: Context): Map<String, Map<String, String>> = mapOf(
  "system" to facts { systemFacts(context) },
  "server" to facts { serverFacts() },
  "changed_settings" to facts { ServerPrefs.describeSettings(context) },
  "files" to facts { filesInStorage(context) },
)

/** A part that cannot be read must not prevent the export of the rest. */
private fun facts(read: () -> Map<String, String>): Map<String, String> = try {
  read()
} catch (e: Exception) {
  mapOf("error" to describeError(e))
}

private fun systemFacts(context: Context): Map<String, String> {
  val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
  val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
  val activities = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
  return mapOf(
    "litert_lm" to BuildConfig.LITERT_LM_VERSION,
    "installed_by" to installerOf(context).toString(),
    "installed_at" to DiagnosticLog.timestamp(packageInfo.firstInstallTime),
    "updated_at" to DiagnosticLog.timestamp(packageInfo.lastUpdateTime),
    "app_running_seconds" to secondsSince(Process.getStartElapsedRealtime()),
    "android_build" to Build.DISPLAY,
    "android_security_patch" to Build.VERSION.SECURITY_PATCH,
    "abis" to Build.SUPPORTED_ABIS.joinToString(),
    "opencl" to GpuAvailability.isOpenClAccessible.toString(),
    "ignores_battery_optimization" to power?.isIgnoringBatteryOptimizations(context.packageName).toString(),
    "background_restricted" to activities?.isBackgroundRestricted.toString(),
    "power_save_mode" to power?.isPowerSaveMode.toString(),
    "network" to networkTypes(context),
    "state" to describeDeviceState(context),
  )
}

/** Stores and other installers can change how Android treats the app. Null for an install over ADB. */
private fun installerOf(context: Context): String? =
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
    context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
  } else {
    @Suppress("DEPRECATION") context.packageManager.getInstallerPackageName(context.packageName)
  }

private fun networkTypes(context: Context): String {
  val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
  val network = connectivity?.getNetworkCapabilities(connectivity.activeNetwork) ?: return "none"
  return listOf(
    NetworkCapabilities.TRANSPORT_WIFI to "Wi-Fi",
    NetworkCapabilities.TRANSPORT_ETHERNET to "Ethernet",
    NetworkCapabilities.TRANSPORT_CELLULAR to "mobile",
    NetworkCapabilities.TRANSPORT_VPN to "VPN",
  ).filter { (type) -> network.hasTransport(type) }.joinToString { (_, name) -> name }.ifEmpty { "other" }
}

private fun serverFacts(): Map<String, String> = with(ServerMetrics) {
  mapOf(
    "status" to status.value.name,
    "model" to activeModelName.value.toString(),
    "secondary_models" to secondaryModels.value.states.entries.joinToString { (type, state) ->
      "${type.name}: " + if (state is SecondaryModelState.Failed) "${state.modelName} (failed)" else state.activeName
    }.ifEmpty { "none" },
    "backend" to activeAccelerator.value.toString(),
    "running_seconds" to if (startedAtElapsedMs.value > 0) secondsSince(startedAtElapsedMs.value) else "0",
    "model_load_ms" to modelLoadTimeMs.value.toString(),
    "unloaded_while_idle" to isIdleUnloaded.value.toString(),
    "requests" to requestCount.value.toString(),
    "errors" to "${errorCount.value} (model load ${modelLoadErrors.value}, inference ${inferenceErrors.value}, " +
      "network ${networkErrors.value}, system ${systemErrors.value})",
    "last_error" to loggableLastError.toString(),
  )
}

/** The model files with their real sizes, because an incomplete file causes many load failures. */
private fun filesInStorage(context: Context): Map<String, String> {
  val directory = context.getExternalFilesDir(null) ?: return mapOf("error" to "The storage is not available")
  return directory.walkTopDown().filter { it.isFile }.take(MAX_LISTED_FILES)
    .associate { it.relativeTo(directory).path to "${it.length()} bytes, ${DiagnosticLog.timestamp(it.lastModified())}" }
}

private fun secondsSince(elapsedMs: Long) = ((SystemClock.elapsedRealtime() - elapsedMs) / 1000).toString()

/** Everything that helps to find the cause of a problem, in one text. */
internal fun writeDiagnosticReport(context: Context, header: Map<String, String>, out: Writer) {
  out.appendLine("=== OlliteRT debug logs ===")
  out.appendFacts(header)
  readDiagnosticFacts(context).forEach { (section, facts) ->
    out.appendTitle(section)
    out.appendFacts(facts)
  }
  Log.diagnosticLog?.flush(EXPORT_FLUSH_TIMEOUT_MS)
  (Log.diagnosticLog?.files.orEmpty() + incidentFiles?.files.orEmpty()).forEach { file ->
    out.appendTitle(file.name)
    // The log replaces its files when they are full.
    out.appendOrExplain { file.bufferedReader().use { it.copyTo(out) } }
  }
  out.appendTitle("system log")
  out.appendOrExplain { copySystemLog(out) }
}

private fun Writer.appendTitle(title: String) = appendLine("\n=== $title ===")

private fun Writer.appendFacts(facts: Map<String, String>) = facts.forEach { (name, value) -> appendLine("$name: $value") }

private fun Writer.appendOrExplain(copy: () -> Unit) {
  try {
    copy()
  } catch (e: IOException) {
    appendLine("Could not read this part: ${describeError(e)}")
  }
}
