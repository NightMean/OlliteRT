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

package com.ollitert.llm.server.service.thermal

import android.content.Context
import androidx.annotation.MainThread
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.getThermalLimit
import com.ollitert.llm.server.data.prefs.isThermalProtectionEnabled
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.Log

private const val TAG = "OlliteRT.Thermal"

internal class ServerThermalProtection(
  private val context: Context,
  private val guard: ThermalGuard,
  private val sensors: AndroidThermalSensors,
) {
  private var unsubscribe: (() -> Unit)? = null
  private var limit = 0

  @MainThread
  fun configure() {
    if (!ServerPrefs.isThermalProtectionEnabled(context)) {
      if (unsubscribe != null) {
        val paused = guard.state.value?.pause != null
        stop()
        if (paused) logChange(false, R.string.thermal_disabled, "disabled")
        Log.note(TAG, "Thermal protection disabled")
      }
      return
    }
    limit = ServerPrefs.getThermalLimit(context)
    Log.note(TAG, "Thermal protection enabled, battery limit $limit C")
    if (unsubscribe == null) unsubscribe = sensors.subscribe(::publish)
    else publish(sensors.current)
  }

  @MainThread
  fun stop() {
    unsubscribe?.invoke()
    unsubscribe = null
    guard.update(null)
  }

  private fun publish(readings: ThermalReadings) {
    val previous = guard.state.value
    val next = evaluateThermalState(previous, limit, readings)
    guard.update(next)
    if (previous?.pause == next.pause) return
    val reason = when (next.pause) {
      ThermalPause.ANDROID -> R.string.thermal_android_paused
      ThermalPause.BATTERY -> R.string.thermal_limit_reached
      ThermalPause.UNAVAILABLE -> R.string.thermal_missing
      null -> R.string.thermal_recovered
    }
    logChange(
      next.pause != null, reason,
      "reason=${next.pause ?: "ready"} battery_c=${next.batteryTenthsC?.div(10.0)} limit_c=${next.limitC} android_status=${next.androidStatus}",
    )
  }

  private fun logChange(paused: Boolean, reason: Int, details: String) {
    RequestLogStore.addEvent(
      if (paused) "Thermal protection paused inference" else "Thermal protection resumed inference",
      level = if (paused) LogLevel.WARNING else LogLevel.INFO,
      category = EventCategory.SERVER,
      body = context.getString(reason),
      safeDetails = details,
    )
  }
}
