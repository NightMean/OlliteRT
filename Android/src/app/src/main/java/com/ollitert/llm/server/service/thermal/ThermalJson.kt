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

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The `thermal` object reported by /health and /v1/server/thermal. Absent sources are omitted. */
internal fun ThermalSnapshot.toJson(): JsonObject = JsonObject(
  buildMap<String, JsonElement> {
    put("sensor_mode", JsonPrimitive(mode.name.lowercase()))
    put("accepting", JsonPrimitive(refusal == null))
    refusal?.let { put("reason", JsonPrimitive(it)) }
    put("limited_sensors_allowed", JsonPrimitive(limitedAllowed))
    reading?.batteryC?.let { put("battery_c", JsonPrimitive(it)) }
    reading?.computeC?.let { put("chip_c", JsonPrimitive(it)) }
    reading?.skinC?.let { put("skin_c", JsonPrimitive(it)) }
    reading?.status?.let { put("android_status", JsonPrimitive(it)) }
    reading?.headroom?.let { put("headroom", JsonPrimitive(it)) }
  },
)
