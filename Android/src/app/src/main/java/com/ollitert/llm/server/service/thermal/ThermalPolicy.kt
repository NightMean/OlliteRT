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

internal enum class ThermalPause { BATTERY, ANDROID, UNAVAILABLE }

internal data class ThermalSnapshot(
  val limitC: Int,
  val batteryTenthsC: Int?,
  val androidStatus: Int?,
  val batteryHot: Boolean,
) {
  val resumeBelowC get() = limitC - THERMAL_RESUME_MARGIN_C
  val pause: ThermalPause? get() = when {
    androidStatus != null && androidStatus >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalPause.ANDROID
    batteryHot -> ThermalPause.BATTERY
    androidStatus == null && batteryTenthsC == null -> ThermalPause.UNAVAILABLE
    else -> null
  }
}

// Track battery hysteresis independently. Android can lift throttling before the battery cools.
internal fun evaluateThermalState(
  previous: ThermalSnapshot?,
  limitC: Int,
  batteryTenthsC: Int?,
  androidStatus: Int?,
): ThermalSnapshot {
  val wasHot = previous?.batteryHot == true
  val threshold = if (wasHot) limitC - THERMAL_RESUME_MARGIN_C else limitC
  val hot = batteryTenthsC?.let { it >= threshold * 10 } ?: wasHot
  return ThermalSnapshot(limitC, batteryTenthsC, androidStatus, hot)
}
