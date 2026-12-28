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
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.PowerManager
import com.ollitert.llm.server.common.totalRamBytes
import java.io.File
import java.io.IOException
import java.util.Locale

private const val BYTES_PER_GB = 1L shl 30

/** The resources that decide whether a model can run: memory, storage, heat, and power. */
internal fun describeDeviceState(context: Context): String {
  val memory = ActivityManager.MemoryInfo()
  (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memory)
  val process = try {
    File("/proc/self/status").readText()
  } catch (_: IOException) {
    ""
  }
  val runtime = Runtime.getRuntime()
  // A sticky broadcast, so this only reads the last value.
  val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
  val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
  return listOf(
    "RAM ${gb(memory.availMem)} of ${gb(memory.totalRamBytes)} free${if (memory.lowMemory) " (low)" else ""}",
    "app ${gb(processBytes(process, "VmRSS"))} in RAM and ${gb(processBytes(process, "VmSwap"))} in swap",
    "native heap ${gb(Debug.getNativeHeapAllocatedSize())}",
    "Java heap ${mb(runtime.totalMemory() - runtime.freeMemory())} of ${mb(runtime.maxMemory())}",
    "storage ${gb(context.getExternalFilesDir(null)?.usableSpace ?: 0)} free",
    "battery ${battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)}%" +
      if ((battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0) " (plugged in)" else "",
    "thermal status ${power?.currentThermalStatus}",
  ).joinToString()
}

/** Reads one value of /proc/self/status, for example "VmRSS:	  123456 kB". */
internal fun processBytes(status: String, name: String): Long =
  status.lineSequence().firstOrNull { it.startsWith("$name:") }
    ?.filter(Char::isDigit)?.toLongOrNull()?.times(1024) ?: 0

private fun gb(bytes: Long) = "%.2f GB".format(Locale.US, bytes.toDouble() / BYTES_PER_GB)

private fun mb(bytes: Long) = "${bytes shr 20} MB"
