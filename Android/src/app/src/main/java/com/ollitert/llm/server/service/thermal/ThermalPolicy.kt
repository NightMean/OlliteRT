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

/** Android's PowerManager thermal status values used by the policy. */
internal const val THERMAL_STATUS_NONE = 0

/** One sample. A null field means the device did not provide that source. */
data class ThermalReading(
  val batteryC: Float?,
  val computeC: Float?,
  val skinC: Float?,
  val status: Int?,
  val headroom: Float?,
)

data class Band(val pauseAt: Float, val resumeBelow: Float)

data class ThermalLimits(
  val battery: Band = Band(40f, 37f),
  val compute: Band = Band(70f, 60f),
  val skin: Band = Band(43f, 40f),
  /** Forecast headroom (1.0 = severe throttling). Only consulted without chip sensors. */
  val headroom: Band = Band(0.85f, 0.75f),
  val limitedMaxRunMs: Long = 30_000,
  val limitedMinRestMs: Long = 10_000,
)

/** FULL: chip, skin and battery temperatures are readable. LIMITED: only the official Android signals. */
enum class SensorMode { FULL, LIMITED, NONE }

data class ThermalVerdict(
  val mode: SensorMode,
  /** True while work must be refused or cancelled because of temperature or missing data. */
  val hot: Boolean,
  val reason: String?,
)

/** Pure decision logic with hysteresis: once hot, every signal must fall below its resume point. */
class ThermalPolicy(private val limits: ThermalLimits = ThermalLimits()) {
  private var cooling = false

  fun evaluate(reading: ThermalReading?): ThermalVerdict {
    val mode = modeOf(reading)
    if (reading == null || mode == SensorMode.NONE) {
      cooling = true
      return ThermalVerdict(SensorMode.NONE, true, "temperature data unavailable")
    }
    val pause = mutableListOf<String>()
    var aboveResume = false
    fun check(name: String, value: Float?, band: Band) {
      if (value == null) return
      if (value >= band.pauseAt) pause += "$name $value >= ${band.pauseAt}"
      if (value >= band.resumeBelow) aboveResume = true
    }
    check("battery", reading.batteryC, limits.battery)
    check("chip", reading.computeC, limits.compute)
    check("skin", reading.skinC, limits.skin)
    val status = reading.status
    if (status != null && status > THERMAL_STATUS_NONE) {
      pause += "android thermal status $status"
      aboveResume = true
    }
    if (mode == SensorMode.LIMITED) check("headroom", reading.headroom, limits.headroom)

    cooling = pause.isNotEmpty() || (cooling && aboveResume)
    val reason = when {
      pause.isNotEmpty() -> pause.joinToString()
      cooling -> "cooling down"
      else -> null
    }
    return ThermalVerdict(mode, cooling, reason)
  }

  private fun modeOf(reading: ThermalReading?): SensorMode = when {
    reading?.batteryC == null -> SensorMode.NONE
    reading.computeC != null && reading.skinC != null -> SensorMode.FULL
    reading.status != null -> SensorMode.LIMITED
    else -> SensorMode.NONE
  }
}
