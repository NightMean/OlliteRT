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
package com.ollitert.llm.server.ui.modelmanager

import com.ollitert.llm.server.common.hasMediaTekNpu
import com.ollitert.llm.server.common.hexagonNpuOf
import java.util.Locale

internal fun isTooLargeForMemory(size: Long?, totalMemory: Long?): Boolean =
  size != null && size > 0 && totalMemory != null && totalMemory > 0 && size > totalMemory / 2

/** Filename and memory clues only; the result does not establish runtime support. */
internal fun mayWorkOnDevice(path: String, size: Long?, totalMemory: Long?, device: String): Boolean {
  if (isTooLargeForMemory(size, totalMemory)) return false
  val tokens = path.substringAfterLast('/').lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+"))
  // An uncompiled NPU file needs a compiler that OlliteRT does not include.
  if ("uncompiled" in tokens) return false
  val deviceTokens = device.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+"))
  tokens.firstNotNullOfOrNull(::hexagonNpuOf)?.let { fileNpu ->
    return deviceTokens.any { hexagonNpuOf(it)?.canRunFilesFor(fileNpu) == true }
  }
  tokens.firstOrNull(::hasMediaTekNpu)?.let { return it in deviceTokens }
  // OlliteRT cannot use the NPU of other chips, so a file named after one does not run even there.
  if (tokens.any { it in OTHER_HARDWARE || OTHER_CHIP.matches(it) }) return false
  if (tokens.none { it in TENSOR_NAMES }) return true
  val fileGeneration = tensorGeneration(tokens)
  return deviceTokens.any { it in TENSOR_NAMES } &&
    (fileGeneration == null || fileGeneration == tensorGeneration(deviceTokens))
}

/**
 * For a file that holds NPU code but does not name its chip. Google's filenames often show a Tensor
 * chip only as "G5", which is too short to be a clue for other files.
 */
internal fun unnamedNpuCodeMayRunOn(path: String, device: String): Boolean {
  if (!mayWorkOnDevice(path, size = null, totalMemory = null, device)) return false
  val deviceTokens = device.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+"))
  val fileGeneration = path.substringAfterLast('/').lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+"))
    .firstOrNull(TENSOR_GENERATION::matches)
  if (fileGeneration != null) return fileGeneration == tensorGeneration(deviceTokens)
  return deviceTokens.any { it in TENSOR_NAMES || hexagonNpuOf(it) != null || hasMediaTekNpu(it) }
}

/** True when the filename says that the file holds compiled NPU code. */
internal fun isNamedForNpu(path: String): Boolean =
  path.substringAfterLast('/').lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+"))
    .any { it == "npu" || it in TENSOR_NAMES || OTHER_CHIP.matches(it) }

private val TENSOR_NAMES = setOf("tensor", "zuma", "gs101", "gs201", "laguna")
private val OTHER_HARDWARE = setOf(
  "apple", "metal", "ios", "coreai", "intel", "amd", "nvidia",
  "snapdragon", "qualcomm", "qcom", "dimensity", "mediatek", "mtk", "exynos", "samsung",
)
private val OTHER_CHIP = Regex("(?:sm|mt|qcs)[0-9]{4,5}")
private val TENSOR_GENERATION = Regex("g[0-9]")

/** Reads "g5" from "Tensor G5" or "Tensor_G5". The first Tensor chip has no number. */
private fun tensorGeneration(tokens: List<String>): String? =
  tokens.zipWithNext().firstOrNull { (first, second) -> first == "tensor" && TENSOR_GENERATION.matches(second) }?.second
