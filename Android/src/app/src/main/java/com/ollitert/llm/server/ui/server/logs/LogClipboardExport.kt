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

package com.ollitert.llm.server.ui.server.logs

import android.content.ClipData
import android.content.Context
import android.content.Intent
import com.ollitert.llm.server.diagnostics.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.ollitert.llm.server.BuildConfig
import com.ollitert.llm.server.common.BuildInfo
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.DeviceDetails
import com.ollitert.llm.server.common.copyToClipboard
import com.ollitert.llm.server.common.createDirectories
import com.ollitert.llm.server.common.isCausedByFullStorage
import com.ollitert.llm.server.data.model.RequestLogEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Convert a single log entry to a JsonElement for structured export. */
internal fun entryToJson(entry: RequestLogEntry): JsonElement = buildJsonObject {
  put("id", entry.id)
  put("timestamp", formatTimestamp(entry.timestamp))
  put("timestamp_ms", entry.timestamp)
  put("type", if (entry.method == "EVENT") "event" else "request")

  if (entry.method == "EVENT") {
    put("message", entry.path)
    put("category", entry.eventCategory.name.lowercase())
    put("level", entry.level.name.lowercase())
    if (!entry.requestBody.isNullOrBlank()) {
      put("data", tryParseJson(entry.requestBody))
    }
  } else {
    put("method", entry.method)
    put("path", entry.path)
    put("status_code", entry.statusCode)
    put("latency_ms", entry.latencyMs)
    put("tokens", entry.tokens)
    put("streaming", entry.isStreaming)
    if (entry.isThinking) put("thinking", true)
    if (entry.isCompacted) {
      put("compacted", true)
      if (!entry.compactionDetails.isNullOrBlank()) put("compaction_details", entry.compactionDetails)
    }
    if (entry.isCancelled) {
      put("cancelled", true)
      if (entry.cancelledByUser) put("cancelled_by_user", true)
    }
    if (entry.inputTokenEstimate > 0) {
      put("input_token_estimate", entry.inputTokenEstimate)
      put("is_exact_token_count", entry.isExactTokenCount)
    }
    if (entry.maxContextTokens > 0) put("max_context_tokens", entry.maxContextTokens)
    if (entry.ignoredClientParams != null) put("ignored_client_params", entry.ignoredClientParams)
    if (entry.ttfbMs > 0) put("ttfb_ms", entry.ttfbMs)
    if (entry.decodeSpeed > 0) put("decode_speed_tps", entry.decodeSpeed)
    if (entry.prefillSpeed > 0) put("prefill_speed_tps", entry.prefillSpeed)
    if (entry.itlMs > 0) put("itl_ms", entry.itlMs)
    if (entry.clientIp != null) put("client_ip", entry.clientIp)

    if (!entry.requestBody.isNullOrBlank()) {
      put("request_body", tryParseJson(entry.requestBody))
    }
    if (!entry.compactedPrompt.isNullOrBlank()) {
      put("compacted_prompt", entry.compactedPrompt)
    }
    if (!entry.responseBody.isNullOrBlank()) {
      put("response_body", tryParseJson(entry.responseBody))
    }
  }

  if (entry.modelName != null) put("model", entry.modelName)
}

private val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }

/**
 * Write the full JSON export as formatted text. Entries are converted one at a time, because
 * the bodies of all entries together can be larger than the memory that a loaded model leaves.
 */
internal fun writeLogsJson(entries: List<RequestLogEntry>, device: DeviceDetails, out: Appendable) {
  val header = buildJsonObject {
    put("exported_at", formatTimestamp(System.currentTimeMillis()))
    put("app", "OlliteRT")
    put("app_version", BuildConfig.VERSION_NAME)
    put("app_version_code", BuildConfig.VERSION_CODE)
    put("app_flavor", BuildConfig.FLAVOR)
    put("app_build_type", BuildConfig.BUILD_TYPE)
    put("app_git_hash", BuildInfo.gitHash)
    put("device", device.device)
    put("android", device.android)
    put("chip", device.chip)
    put("npu", device.npu)
    put("memory", device.memory)
    put("entry_count", entries.size)
  }
  out.append(prettyJson.encodeToString(JsonElement.serializer(), header).removeSuffix("\n}"))
  out.append(",\n  \"entries\": [")
  entries.forEachIndexed { index, entry ->
    out.append(if (index == 0) "\n" else ",\n")
    out.append(prettyJson.encodeToString(JsonElement.serializer(), entryToJson(entry)).prependIndent("    "))
  }
  out.append(if (entries.isEmpty()) "]\n}" else "\n  ]\n}")
}

/** Build JSON on a background thread to avoid UI jank with large log sets (2500+ entries). */
internal suspend fun copyAllLogsToClipboard(context: Context, entries: List<RequestLogEntry>) {
  try {
    val json = withContext(Dispatchers.Default) { buildString { writeLogsJson(entries, DeviceDetails.read(context), this) } }
    copyToClipboard(
      context, "OlliteRT Logs", json,
      toastOverride = context.getString(R.string.toast_copied_entries_json, entries.size)
    )
  } catch (e: CancellationException) {
    throw e
  } catch (_: RuntimeException) {
    // TransactionTooLargeException (Binder ~1MB limit) or other clipboard failures.
    showClipboardTooLarge(context, entries.size)
  } catch (_: OutOfMemoryError) {
    showClipboardTooLarge(context, entries.size)
  }
}

private fun showClipboardTooLarge(context: Context, entryCount: Int) {
  Toast.makeText(context, context.getString(R.string.toast_clipboard_too_large, entryCount), Toast.LENGTH_LONG).show()
}

private fun showExportFailed(context: Context, error: Exception) {
  Log.e(TAG, "Log export failed", error)
  val message = when {
    error.isCausedByFullStorage() -> R.string.toast_export_no_storage
    error.cause is OutOfMemoryError -> R.string.toast_export_no_memory
    else -> R.string.toast_export_failed
  }
  Toast.makeText(context, context.getString(message), Toast.LENGTH_LONG).show()
}

private const val TAG = "OlliteRT.LogExport"
private const val MAX_KEPT_EXPORTS = 3

/** New file in the shared export folder. Keeps only the newest older exports with the same prefix. */
private fun newExportFile(context: Context, prefix: String, extension: String): File {
  val exportDir = File(context.cacheDir, "log_exports")
  createDirectories(exportDir)
  exportDir.listFiles { f -> f.name.startsWith(prefix) }
    ?.sortedByDescending { it.lastModified() }
    ?.drop(MAX_KEPT_EXPORTS)
    ?.forEach { it.delete() }
  val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
  return File(exportDir, "$prefix$timestamp.$extension")
}

/** Build JSON and write file on a background thread to avoid UI jank with large log sets. */
internal suspend fun exportLogsAsJson(context: Context, entries: List<RequestLogEntry>) {
  try {
    val file = withContext(Dispatchers.IO) {
      val f = newExportFile(context, "ollitert_logs_", "json")
      try {
        f.bufferedWriter().use { writeLogsJson(entries, DeviceDetails.read(context), it) }
      } catch (e: OutOfMemoryError) {
        f.delete()
        // One very large entry can still be too much. The server must keep running.
        throw IOException("Not enough memory", e)
      } catch (e: Exception) {
        f.delete()
        throw e
      }
      f
    }

    val uri = FileProvider.getUriForFile(
      context,
      "${context.packageName}.provider",
      file,
    )
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
      type = "application/json"
      putExtra(Intent.EXTRA_STREAM, uri)
      // Some receivers derive the saved filename from the SEND body when no
      // hint is set, which produces garbage like `{-  -id-- -log-...-,.txt`
      // for our pretty-printed JSON. Populate every Android-documented filename
      // hint (ClipData.description.label, EXTRA_TITLE, EXTRA_SUBJECT) so any
      // receiver that honors any of them lands on the real filename. Receivers
      // that ignore all three (text-only consumers of the clipboard share
      // popup, for example) fall back to body sniffing regardless.
      putExtra(Intent.EXTRA_SUBJECT, file.name)
      putExtra(Intent.EXTRA_TITLE, file.name)
      clipData = ClipData.newRawUri(file.name, uri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(shareIntent, context.getString(R.string.logs_export_chooser_title)))
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    showExportFailed(context, e)
  }
}

internal fun copyEntryToClipboard(context: Context, entry: RequestLogEntry, label: String = "OlliteRT Log Entry") {
  try {
    val json = prettyJson.encodeToString(JsonElement.serializer(), entryToJson(entry))
    copyToClipboard(context, label, json, formatSuffix = "JSON")
  } catch (_: RuntimeException) {
    // One entry with a long prompt can also exceed the Binder limit.
    showClipboardTooLarge(context, 1)
  } catch (_: OutOfMemoryError) {
    showClipboardTooLarge(context, 1)
  }
}

/** Dump the app's logcat buffer to a file and open the system share sheet. */
internal suspend fun exportLogcat(context: Context) {
  try {
    val file = withContext(Dispatchers.IO) {
      val f = newExportFile(context, "ollitert_logcat_", "txt")
      try {
        // Redirect stderr to stdout so the process can't deadlock on a full stderr buffer
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime")
          .redirectErrorStream(true)
          .start()
        // Stream directly from process to file to avoid holding the entire buffer in memory.
        // Prepend a version header so bug reports always carry build and device details even when
        // the dump is pasted in fragments.
        f.outputStream().use { output ->
          val device = DeviceDetails.read(context)
          val header = buildString {
            appendLine("=== OlliteRT logcat export ===")
            appendLine("exported_at: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("app_version: ${BuildConfig.VERSION_NAME}")
            appendLine("app_version_code: ${BuildConfig.VERSION_CODE}")
            appendLine("app_flavor: ${BuildConfig.FLAVOR}")
            appendLine("app_build_type: ${BuildConfig.BUILD_TYPE}")
            appendLine("app_git_hash: ${BuildInfo.gitHash}")
            appendLine("device: ${device.device}")
            appendLine("android: ${device.android}")
            appendLine("chip: ${device.chip}")
            appendLine("npu: ${device.npu}")
            appendLine("memory: ${device.memory}")
            appendLine("==============================")
          }
          output.write(header.toByteArray(Charsets.UTF_8))
          process.inputStream.use { input -> input.copyTo(output) }
        }
        if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
          process.destroyForcibly()
        }
      } catch (e: Exception) {
        f.delete()
        throw e
      }
      f
    }

    val uri = FileProvider.getUriForFile(
      context,
      "${context.packageName}.provider",
      file,
    )
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
      type = "text/plain"
      putExtra(Intent.EXTRA_STREAM, uri)
      putExtra(Intent.EXTRA_SUBJECT, file.name)
      putExtra(Intent.EXTRA_TITLE, file.name)
      clipData = ClipData.newRawUri(file.name, uri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(shareIntent, context.getString(R.string.logcat_export_chooser_title)))
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    showExportFailed(context, e)
  }
}
