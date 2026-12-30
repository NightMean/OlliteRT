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
package com.ollitert.llm.server.data.prefs

import android.content.Context

internal const val THERMAL_RESUME_MARGIN_C = 3
internal val THERMAL_LIMIT_RANGE = 35..45
internal val THERMAL_ENABLED = BoolPref("thermal_protection_enabled", false)
internal val THERMAL_LIMIT = IntPref("thermal_battery_limit_c", 42)

internal fun ServerPrefs.isThermalProtectionEnabled(context: Context) = get(context, THERMAL_ENABLED)
internal fun ServerPrefs.setThermalProtectionEnabled(context: Context, enabled: Boolean) =
  set(context, THERMAL_ENABLED, enabled)

internal fun ServerPrefs.getThermalLimit(context: Context): Int =
  get(context, THERMAL_LIMIT).takeIf { it in THERMAL_LIMIT_RANGE } ?: THERMAL_LIMIT.default

internal fun ServerPrefs.setThermalLimit(context: Context, limitC: Int) {
  require(limitC in THERMAL_LIMIT_RANGE)
  set(context, THERMAL_LIMIT, limitC)
}
