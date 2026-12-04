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

import android.util.Log
import com.google.ai.edge.litertlm.ModelInfo
import com.ollitert.llm.server.data.model.AudioIngest
import com.ollitert.llm.server.data.model.AudioTask
import com.ollitert.llm.server.data.model.Model
import java.io.File

private const val TAG = "DynamicAudioSpecs"

/** Default input sample rate when the ingest config does not specify one. */
const val DEFAULT_ASR_SAMPLE_RATE_HZ = 16_000

/**
 * Builds [AudioModelSpec]s for IMPORTED audio models from their persisted per-model
 * [AudioIngest] config — the dynamic counterpart of the built-in [AudioModelSpecs]
 * filename allowlist. Static registry entries (matched by file name) keep priority;
 * these specs cover renamed files and models that were never in the allowlist.
 */
object DynamicAudioSpecs {

  /**
   * Builds a spec for [model] from its [Model.audioIngest] config, or null when the
   * model is not an audio model. A missing config falls back to safe defaults
   * (engine=auto probe, 16 kHz, no text prompt) so legacy imports without a stored
   * config still load; the built-in filename registry keeps priority for known
   * bundles. The engine string is carried through as-is; "auto"/"" resolution
   * happens at load time via [resolveEngineType] (needs the file, which the caller
   * has).
   */
  fun fromModel(model: Model): AudioModelSpec? {
    val task = model.audioTask ?: return null
    val ingest = model.audioIngest ?: AudioIngest()
    val kind = if (task == AudioTask.ASR) AudioModelKind.ASR else AudioModelKind.TTS
    val engineType = when (ingest.engine.trim().lowercase()) {
      "litertlm" -> AsrEngineType.LITERTLM
      "mediapipe" -> AsrEngineType.MEDIAPIPE
      // "" / "auto" / anything unrecognized → probe the bundle at load time.
      else -> AsrEngineType.AUTO
    }
    return AudioModelSpec(
      // Logical model name is the stable engine id for the API `model` field.
      modelId = model.name,
      kind = kind,
      displayName = model.displayName,
      expectedFileName = File(model.downloadFileName).name,
      // Unknown bundle → conservative defaults: CPU, no warm-up synthesis, no
      // language/voice hints. The user can tune ingest in Edit Model Defaults.
      supportsGpu = false,
      warmUpText = "",
      engineType = engineType,
      sampleRateHz = if (ingest.sampleRateHz > 0) ingest.sampleRateHz else DEFAULT_ASR_SAMPLE_RATE_HZ,
      promptTemplate = ingest.promptTemplate,
      applyPromptTemplate = ingest.applyPromptTemplate,
    )
  }

  /**
   * Resolves [AsrEngineType.AUTO] by probing the bundle's flatbuffer header with the
   * LiteRT-LM runtime: a parseable header that DECLARES an audio input modality means
   * the Conversation API can read it → [AsrEngineType.LITERTLM]; a failed parse, OR a
   * parse that declares no audio input (e.g. the Parakeet TDT Omni bundle, which parses
   * as type=LLM/audio=false but on which Engine.initialize fails with "LlmMetadata not
   * found") → assume a MediaPipe Omni bundle.
   *
   * The probe result is logged so device runs can confirm the heuristic against real
   * MediaPipe vs LiteRT-LM bundles. An explicit engine in the ingest config
   * ("litertlm"/"mediapipe") bypasses this probe entirely.
   */
  fun resolveEngineType(file: File): AsrEngineType {
    val info = try {
      ModelInfo.from(file.absolutePath)
    } catch (e: Exception) {
      Log.i(
        TAG,
        "Auto engine probe: ${file.name} did not parse as LiteRT-LM " +
          "(${e.message?.take(120)}) → assuming MEDIAPIPE",
      )
      return AsrEngineType.MEDIAPIPE
    }
    return try {
      val modalities = info.inputModalities()
      if (modalities.audio) {
        Log.i(
            TAG,
            "Auto engine probe: ${file.name} parsed as LiteRT-LM " +
                "(type=${info.modelType}, audio=true) → LITERTLM",
        )
        AsrEngineType.LITERTLM
      } else {
        // Parses as a LiteRT-LM flatbuffer but declares NO audio input modality —
        // e.g. the Parakeet TDT Omni bundle (type=LLM, audio=false). The Conversation
        // API cannot create an engine from it ("LlmMetadata not found"); it is a
        // MediaPipe AudioTranscriber Omni bundle instead.
        Log.i(
            TAG,
            "Auto engine probe: ${file.name} parsed as LiteRT-LM " +
                "(type=${info.modelType}, audio=false) — no audio input modality, " +
                "Conversation API cannot read it → assuming MEDIAPIPE",
        )
        AsrEngineType.MEDIAPIPE
      }
    } finally {
      runCatching { info.close() }
    }
  }

  /**
   * Returns [spec] with [AsrEngineType.AUTO] resolved against [file], or the spec
   * unchanged when its engine is already explicit.
   */
  fun resolveSpecEngine(spec: AudioModelSpec, file: File): AudioModelSpec {
    if (spec.engineType != AsrEngineType.AUTO) return spec
    return spec.copy(engineType = resolveEngineType(file))
  }
}