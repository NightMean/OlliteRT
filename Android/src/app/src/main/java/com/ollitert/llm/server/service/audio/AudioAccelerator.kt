/*
 * Copyright 2026 @NightMean (https://github.com/NightMean)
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

package com.ollitert.llm.server.service.audio

/**
 * Backend selector for the audio (ASR/TTS) engines — unifies the per-load `gpu` knob with the
 * chat/embedding [com.ollitert.llm.server.data.model.Accelerator] concept so every model type
 * speaks the same CPU/GPU/NPU language. Limited to what the audio tasks can actually execute;
 * "tpu" is accepted as an alias for [NPU], mirroring the chat engine's Accelerator.TPU mapping.
 *
 * Precedence when loading an audio model:
 *  1. the per-request `accelerator` field on `/v1/server/audio/load` (the legacy `gpu` boolean
 *     maps true→GPU / false→CPU),
 *  2. the model's per-model `accelerator` config value (its Accelerator setting),
 *  3. the spec's tuned default — [AudioModelSpec.supportsGpu] → GPU, else CPU.
 *
 * An explicit request always wins over the spec default, and every engine falls back to CPU
 * automatically when its preferred backend fails to initialize.
 */
enum class AudioAccelerator(val label: String) {
  CPU("cpu"),
  GPU("gpu"),
  NPU("npu");

  companion object {
    /** Case-insensitive parse of user input (API field, per-model config). "tpu" → [NPU]. */
    fun parse(value: String?): AudioAccelerator? = when (value?.trim()?.lowercase()) {
      "cpu" -> CPU
      "gpu" -> GPU
      "npu", "tpu" -> NPU
      else -> null
    }

    /** The spec's tuned default backend when no explicit accelerator was requested. */
    fun fromSpec(spec: AudioModelSpec): AudioAccelerator = if (spec.supportsGpu) GPU else CPU
  }
}