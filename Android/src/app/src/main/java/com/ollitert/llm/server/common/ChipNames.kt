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
 * Names from product pages and phone settings. Few people know the part number of their chip.
 * MediaTek uses one part number for a chip, its "+" version, and sometimes a chip with another name.
 */
private val PRODUCT_NAMES = mapOf(
  "sm7675" to "Snapdragon 7+ Gen 3",
  "sm8550" to "Snapdragon 8 Gen 2",
  "sm8635" to "Snapdragon 8s Gen 3",
  "sm8650" to "Snapdragon 8 Gen 3",
  "sm8750" to "Snapdragon 8 Elite",
  "sm8845" to "Snapdragon 8 Gen 5",
  "sm8850" to "Snapdragon 8 Elite Gen 5",
  "mt6989" to "Dimensity 9300 / 9400e",
  "mt6991" to "Dimensity 9400",
  "mt6993" to "Dimensity 9500",
)

/** Returns a name such as "Snapdragon 8 Gen 3" for "SM8650", or null when the chip is not known. */
internal fun chipProductNameOf(chip: String): String? = PRODUCT_NAMES[chip.lowercase(Locale.ROOT)]
