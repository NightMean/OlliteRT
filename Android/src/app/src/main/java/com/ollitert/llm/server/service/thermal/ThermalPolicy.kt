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

import android.os.PowerManager
import com.ollitert.llm.server.data.prefs.THERMAL_RESUME_MARGIN_C
import java.util.concurrent.TimeUnit

internal enum class ThermalPause { BATTERY, ANDROID, UNAVAILABLE }

private val expectedBatteryRange = -500..1000 // tenths of a degree Celsius

internal class BatteryHistory {
  var value: Int? = null
    private set
  private var lastChangeMs = 0L
  var unchanged = false
    private set

  fun record(reading: Int?, nowMs: Long) {
    if (value != reading) lastChangeMs = nowMs
    // Only repeated reports count. Silence is normal for change callbacks.
    unchanged = reading != null && nowMs - lastChangeMs >= TimeUnit.MINUTES.toMillis(30)
    value = reading
  }
}

internal data class ThermalReadings(
  val reportedTenthsC: Int? = null,
  private val reportedStatus: Int? = null,
  val unchanged: Boolean = false,
) {
  // Android can return zero on read failure. Keep the report for the UI, but never
  // use it or an implausibly low value to clear a heat pause. High values still trip it.
  val unusual get() = reportedTenthsC != null && reportedTenthsC !in expectedBatteryRange
  val batteryTenthsC = reportedTenthsC?.takeIf { it != 0 && it >= expectedBatteryRange.first }
  val androidStatus = reportedStatus?.takeIf {
    it in PowerManager.THERMAL_STATUS_NONE..PowerManager.THERMAL_STATUS_SHUTDOWN
  }
  val available get() = batteryTenthsC != null || androidStatus != null
}

internal data class ThermalSnapshot(
  val limitC: Int,
  val batteryTenthsC: Int?,
  val androidStatus: Int?,
  val batteryHot: Boolean,
) {
  val resumeBelowC get() = limitC - THERMAL_RESUME_MARGIN_C
  val waitingForReading get() = when (pause) {
    ThermalPause.UNAVAILABLE -> true
    ThermalPause.BATTERY -> batteryTenthsC == null
    ThermalPause.ANDROID, null -> false
  }
  val pause: ThermalPause? get() = when {
    androidStatus != null && androidStatus >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalPause.ANDROID
    batteryHot -> ThermalPause.BATTERY
    androidStatus == null && batteryTenthsC == null -> ThermalPause.UNAVAILABLE
    else -> null
  }
}

/** API text uses the same decimal point as the health response, regardless of phone locale. */
internal fun ThermalSnapshot.refusalMessage(): String {
  val reason = checkNotNull(pause)
  return buildString {
    append("Thermal protection paused inference. ")
    if (reason == ThermalPause.UNAVAILABLE) {
      append("No readings available. Retry when Android reports battery temperature or thermal status.")
      return@buildString
    }
    if (batteryHot) {
      if (batteryTenthsC == null) append("Battery temperature unavailable. ")
      else append("Battery at ${batteryTenthsC / 10.0} °C (limit $limitC °C). ")
    }
    if (reason == ThermalPause.ANDROID) append("Android reports severe heat. ")
    append("Retry when ")
    if (reason == ThermalPause.ANDROID) {
      append("the warning clears")
      if (batteryHot) append(" and ")
    }
    if (batteryHot) append("the battery is below $resumeBelowC °C")
    append('.')
  }
}

// Track battery hysteresis independently. Android can lift throttling before the battery cools.
internal fun evaluateThermalState(
  previous: ThermalSnapshot?,
  limitC: Int,
  readings: ThermalReadings,
): ThermalSnapshot {
  val wasHot = previous?.batteryHot == true
  val threshold = if (wasHot) limitC - THERMAL_RESUME_MARGIN_C else limitC
  val hot = readings.batteryTenthsC?.let { it >= threshold * 10 } ?: wasHot
  return ThermalSnapshot(limitC, readings.batteryTenthsC, readings.androidStatus, hot)
}
