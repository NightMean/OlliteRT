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

/** Chips in `supported_soc.csv` of LiteRT's MediaTek library. */
private val MEDIATEK_NPU_CHIPS = setOf("mt6895", "mt6897", "mt6983", "mt6985", "mt6989", "mt6991", "mt6993")

private val MEDIATEK_PART_NUMBER = Regex("^mt[0-9]{4}")

/** True for a chip such as "MT6991" whose NPU LiteRT supports. */
internal fun hasMediaTekNpu(chip: String): Boolean = chip.lowercase(Locale.ROOT) in MEDIATEK_NPU_CHIPS

/** Some phones report the chip with its package, such as "mt6983z/tcza". Model files use only "mt6983". */
internal fun withoutMediaTekPackage(chip: String): String = MEDIATEK_PART_NUMBER.find(chip)?.value ?: chip
