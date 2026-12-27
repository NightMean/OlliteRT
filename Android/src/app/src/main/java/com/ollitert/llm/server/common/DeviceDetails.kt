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
package com.ollitert.llm.server.common

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.util.Locale

/** Facts about this device that help to find the cause of a problem, for log exports and bug reports. */
internal data class DeviceDetails(
  val device: String,
  val android: String,
  val chip: String,
  val npu: String,
  val memory: String,
) {
  companion object {
    fun read(context: Context): DeviceDetails {
      val memory = ActivityManager.MemoryInfo()
      (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memory)
      return DeviceDetails(
        device = "${Build.MANUFACTURER} ${Build.MODEL}",
        android = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        chip = chipDetails(),
        npu = npuDetails(),
        memory = "%.1f GB".format(Locale.US, memory.totalRamBytes.toDouble() / (1L shl 30)),
      )
    }
  }
}

/** The part number is always included, because model files and Qualcomm's libraries use it. */
private fun chipDetails(): String {
  // Android 11 and older do not report the chip, so give the names that can identify it.
  if (SOC == Build.UNKNOWN) return "unknown (board ${Build.BOARD}, hardware ${Build.HARDWARE})"
  val partNumber = SOC.uppercase(Locale.ROOT)
  return chipProductNameOf(SOC)?.let { "$partNumber ($it)" } ?: partNumber
}

private fun npuDetails(): String = when {
  hexagonNpuOf(SOC) != null -> "Hexagon V${hexagonNpuOf(SOC)?.version}"
  SOC.startsWith("tensor") -> "Google TPU"
  hasMediaTekNpu(SOC) -> "MediaTek NPU"
  else -> "none that OlliteRT supports"
}
