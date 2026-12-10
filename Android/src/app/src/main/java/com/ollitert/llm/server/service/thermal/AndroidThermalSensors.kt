/*
 * Copyright 2026 OlliteRT contributors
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

package com.ollitert.llm.server.service.thermal

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File

/**
 * Reads temperatures available to an ordinary app, without any permission:
 * battery temperature and PowerManager thermal status/headroom (official APIs), plus kernel thermal zones
 * when the device's security policy lets the app read them.
 */
class AndroidThermalSensors(private val context: Context) {
  private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
  private val zones: List<Pair<String, File>> by lazy { findZones() }
  private var headroom: Float? = null
  private var tick = 0

  fun read(): ThermalReading {
    val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
      ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
      ?.takeIf { it != Int.MIN_VALUE }
      ?.let { it / 10f }
    // The platform returns NaN when asked more than about once per second.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && tick++ % 2 == 0) {
      headroom = power.getThermalHeadroom(HEADROOM_FORECAST_S).takeUnless { it.isNaN() }
    }
    var compute: Float? = null
    var skin: Float? = null
    for ((type, file) in zones) {
      val celsius = readCelsius(file) ?: continue
      if (COMPUTE_PREFIXES.any { type.startsWith(it) }) compute = maxOf(compute ?: celsius, celsius)
      if (type.startsWith(SKIN_PREFIX)) skin = maxOf(skin ?: celsius, celsius)
    }
    return ThermalReading(battery, compute, skin, power.currentThermalStatus, headroom)
  }

  private fun findZones(): List<Pair<String, File>> = try {
    File("/sys/class/thermal").listFiles().orEmpty()
      .filter { it.name.startsWith("thermal_zone") }
      .mapNotNull { zone ->
        val type = try { File(zone, "type").readText().trim() } catch (_: Exception) { return@mapNotNull null }
        val wanted = type.startsWith(SKIN_PREFIX) || COMPUTE_PREFIXES.any { type.startsWith(it) }
        if (wanted) type to File(zone, "temp") else null
      }
  } catch (_: Exception) {
    emptyList()
  }

  private fun readCelsius(file: File): Float? = try {
    file.readText().trim().toInt().takeIf { it in 10_000..120_000 }?.let { it / 1000f }
  } catch (_: Exception) {
    null
  }

  private companion object {
    const val HEADROOM_FORECAST_S = 10
    const val SKIN_PREFIX = "shell_"

    // Qualcomm kernel zone names for CPU, GPU and NPU. Other SoCs fall back to limited-sensor mode.
    val COMPUTE_PREFIXES = listOf("cpu-", "cpuss-", "gpuss-", "nsphmx-", "nsphvx-")
  }
}
