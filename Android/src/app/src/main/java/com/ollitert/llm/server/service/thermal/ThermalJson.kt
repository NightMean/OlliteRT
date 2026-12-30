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

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun ThermalSnapshot.toJson() = buildJsonObject {
  put("accepting", pause == null)
  pause?.let { put("reason", it.name.lowercase()) }
  put("battery_limit_c", limitC)
  put("resume_below_c", resumeBelowC)
  batteryTenthsC?.let { put("battery_c", it / 10.0) }
  androidStatus?.let { put("android_status", it) }
}
