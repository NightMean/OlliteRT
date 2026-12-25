/*
 * Copyright 2025 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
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

package com.ollitert.llm.server.data.model

enum class Accelerator(val label: String) {
  CPU(label = "CPU"),
  GPU(label = "GPU"),
  NPU(label = "NPU"),
  TPU(label = "TPU"),
}

/** Pixel phones name the NPU TPU. */
internal val Accelerator.isNpu: Boolean
  get() = this == Accelerator.NPU || this == Accelerator.TPU

internal val List<Accelerator>.isNpuOnly: Boolean
  get() = singleOrNull()?.isNpu == true

/** A variant of a model that needs another [chip], given as an SoC ID such as "tensor g6". */
data class UnsupportedModelVariant(val chip: String, val sizeInBytes: Long)
