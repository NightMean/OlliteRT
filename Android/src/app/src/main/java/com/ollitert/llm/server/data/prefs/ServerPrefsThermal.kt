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

internal val THERMAL_PROTECTION = BoolPref("thermal_protection_enabled", false)
internal val THERMAL_ALLOW_LIMITED = BoolPref("thermal_allow_limited_sensors", false)

fun ServerPrefs.isThermalProtectionEnabled(context: Context): Boolean = get(context, THERMAL_PROTECTION)
fun ServerPrefs.setThermalProtectionEnabled(context: Context, enabled: Boolean) = set(context, THERMAL_PROTECTION, enabled)
fun ServerPrefs.isThermalLimitedSensorsAllowed(context: Context): Boolean = get(context, THERMAL_ALLOW_LIMITED)
fun ServerPrefs.setThermalLimitedSensorsAllowed(context: Context, allowed: Boolean) = set(context, THERMAL_ALLOW_LIMITED, allowed)
