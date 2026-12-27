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

import java.util.Locale

/**
 * NPU of a Qualcomm chip. Compiled model files and Qualcomm's libraries are made for one Hexagon
 * [version]. [memoryMb] is the fast memory of the NPU. A compiled file can need all of it, so it
 * may not run on an NPU of the same version that has less.
 */
internal data class HexagonNpu(val version: Int, val memoryMb: Int) {
  fun canRunFilesFor(other: HexagonNpu): Boolean = version == other.version && memoryMb >= other.memoryMb
}

/**
 * Chips with a Hexagon version that LiteRT-LM supports. The values come from `qc_schema.py` in
 * ExecuTorch. QCS8275 is not listed there: Google's model card names V75, and a file for it was
 * tested on SM8650.
 */
private val HEXAGON_NPUS: Map<String, HexagonNpu> = listOf(
  HexagonNpu(version = 73, memoryMb = 4) to listOf("sm7675", "sm8635"),
  HexagonNpu(version = 73, memoryMb = 8) to listOf("sm8550", "qcs9100"),
  HexagonNpu(version = 75, memoryMb = 8) to listOf("sm8650", "qcs8275"),
  HexagonNpu(version = 79, memoryMb = 8) to listOf("sm8750"),
  HexagonNpu(version = 81, memoryMb = 8) to listOf("sm8845", "sm8850"),
).flatMap { (npu, chips) -> chips.map { it to npu } }.toMap()

/** Names from product pages and phone settings. Few people know the part number of their chip. */
private val SNAPDRAGON_NAMES = mapOf(
  "sm7675" to "Snapdragon 7+ Gen 3",
  "sm8550" to "Snapdragon 8 Gen 2",
  "sm8635" to "Snapdragon 8s Gen 3",
  "sm8650" to "Snapdragon 8 Gen 3",
  "sm8750" to "Snapdragon 8 Elite",
  "sm8845" to "Snapdragon 8 Gen 5",
  "sm8850" to "Snapdragon 8 Elite Gen 5",
)

/** Returns a name such as "Snapdragon 8 Gen 3" for "SM8650", or null when the chip is not known. */
internal fun snapdragonNameOf(chip: String): String? = SNAPDRAGON_NAMES[chip.lowercase(Locale.ROOT)]

/** Returns the NPU of a chip such as "SM8650", or null when it is not a supported Qualcomm chip. */
internal fun hexagonNpuOf(chip: String): HexagonNpu? = HEXAGON_NPUS[chip.lowercase(Locale.ROOT)]
