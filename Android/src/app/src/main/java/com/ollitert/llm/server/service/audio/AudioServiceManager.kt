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

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "AudioServiceManager"

/**
 * Owns the loaded batch-ASR and batch-TTS engines for the app, keeping at most one instance per
 * kind alive at a time (native weights take ~600 MB and 100+ MB respectively).
 *
 * The returned engines are the callers' to close (or to drop); the manager releases them only on
 * explicit unload/release.
 */
class AudioServiceManager(private val context: Context) {

  private val mutex = Mutex()

  @Volatile
  private var asrEngine: AsrEngine? = null

  @Volatile
  private var asrModelId: String? = null

  @Volatile
  private var asrFilePath: String? = null

  /** Effective [AudioAccelerator] of the resident ASR engine (null when nothing is loaded). */
  @Volatile
  private var asrAccelerator: AudioAccelerator? = null

  @Volatile
  private var ttsEngine: MediaPipeTtsEngine? = null

  @Volatile
  private var ttsModelId: String? = null

  @Volatile
  private var ttsFilePath: String? = null

  @Volatile
  private var ttsSpeakingRate: Float = 1.0f

  /** Effective [AudioAccelerator] of the resident TTS engine (null when nothing is loaded) — reuse/reload key. */
  @Volatile
  private var ttsEffectiveAccelerator: AudioAccelerator? = null

  /** Which ASR engines may be created/loaded (mirrors the allowlist). */
  val availableAsrModels: List<AudioModelSpec> = AudioModelSpecs.ALL.filter { it.kind == AudioModelKind.ASR }

  val availableTtsModels: List<AudioModelSpec> = AudioModelSpecs.ALL.filter { it.kind == AudioModelKind.TTS }

  /**
   * Resolves specs for models OUTSIDE the built-in [AudioModelSpecs] registry — imported
   * ASR/TTS models carry a persisted per-model ingest config (engine/sample rate/prompt
   * template). Set by the service layer (ModelLifecycle) so the API request path can
   * address dynamic models by their logical name. Null when nothing matches.
   */
  var dynamicSpecProvider: ((String) -> AudioModelSpec?)? = null

  /** Resolves an ASR spec by engine id: built-in registry first, then the dynamic provider. */
  fun resolveAsrSpec(modelId: String): AudioModelSpec? =
    AudioModelSpecs.byId(modelId)?.takeIf { it.kind == AudioModelKind.ASR }
      ?: dynamicSpecProvider?.invoke(modelId)?.takeIf { it.kind == AudioModelKind.ASR }

  /** Resolves a TTS spec by engine id: built-in registry first, then the dynamic provider. */
  fun resolveTtsSpec(modelId: String): AudioModelSpec? =
    AudioModelSpecs.byId(modelId)?.takeIf { it.kind == AudioModelKind.TTS }
      ?: dynamicSpecProvider?.invoke(modelId)?.takeIf { it.kind == AudioModelKind.TTS }

  fun currentAsrModelId(): String? = asrModelId

  fun currentTtsModelId(): String? = ttsModelId

  /**
   * True when a usable ASR model file is present on disk for [modelId] (defaults to the Parakeet
   * TDT bundle). A cheap file-existence probe that does NOT load the engine — used to decide
   * whether the standard /v1/audio/transcriptions endpoint should prefer the dedicated MediaPipe
   * ASR engine over the chat-model transcription path.
   */
  fun asrModelAvailable(modelId: String? = null): Boolean {
    val id = modelId ?: AudioModelSpecs.PARAKEET_TDT_06B_V3_ID
    val file = AudioModelSpecs.resolveFile(context, id) ?: return false
    return file.exists()
  }

  suspend fun loadAsr(modelId: String, modelFile: File? = null): AsrEngine = mutex.withLock {
    val spec = resolveAsrSpec(modelId)
      ?: throw ModelNotFoundException("Unknown ASR model id: $modelId")
    loadAsrLocked(spec, modelFile)
  }

  /**
   * Loads the ASR engine for an explicit [spec] (dynamic/imported models).
   *
   * [accelerator] optionally overrides the spec's tuned backend for this load (the per-request
   * knob behind `"accelerator": "cpu"|"gpu"|"npu"` on `/v1/server/audio/load`). Null keeps the
   * spec's own default ([AudioAccelerator.fromSpec]). A load whose accelerator differs from the
   * resident engine's forces a reload; a load without one reuses whatever is resident. GPU/NPU
   * engines fall back to CPU automatically when their backend fails to initialize.
   */
  suspend fun loadAsr(spec: AudioModelSpec, modelFile: File? = null, accelerator: AudioAccelerator? = null): AsrEngine =
    mutex.withLock {
      loadAsrLocked(spec, modelFile, accelerator)
    }

  /** Effective [AudioAccelerator] of the resident ASR engine (null when nothing is loaded). */
  fun currentAsrAccelerator(): AudioAccelerator? = asrAccelerator

  /** Backend the resident ASR engine actually initialized on ("gpu"/"cpu"/"npu"), else null. */
  fun currentAsrBackendLabel(): String? = when (val e = asrEngine) {
    is LiteRtLmAsrEngine -> e.activeBackendLabel
    is MediaPipeAsrEngine -> e.activeDelegateLabel
    else -> null
  }

  /** Effective [AudioAccelerator] of the resident TTS engine (null when nothing is loaded). */
  fun currentTtsAccelerator(): AudioAccelerator? = ttsEffectiveAccelerator

  /** Backend the resident TTS engine actually initialized on ("gpu"/"cpu"/"npu"), else null. */
  fun currentTtsBackendLabel(): String? = ttsEngine?.activeDelegateLabel

  private suspend fun loadAsrLocked(
    spec: AudioModelSpec,
    modelFile: File?,
    accelerator: AudioAccelerator? = null,
  ): AsrEngine {
    val file = modelFile ?: AudioModelSpecs.findModelFile(context, spec)
      ?: throw ModelNotFoundException(
        "ASR model file not found. Sideload ${spec.expectedFileName} into the app's external files directory."
      )
    if (!file.exists()) throw ModelNotFoundException("ASR model file missing: ${file.absolutePath}")

    // Reuse the resident engine when it is the same model+file AND the request does not
    // ask for a different backend. accelerator == null (transcribe path, UI load button)
    // always reuses; an explicit mismatch forces the reload below.
    if (asrEngine != null && asrModelId == spec.modelId && asrFilePath == file.absolutePath &&
      (accelerator == null || asrAccelerator == accelerator)
    ) {
      return asrEngine!!
    }
    unloadAsrLocked()
    // Dynamic specs may carry AsrEngineType.AUTO — probe the bundle's flatbuffer header
    // to pick LiteRT-LM vs MediaPipe before constructing the engine.
    val resolvedSpec = DynamicAudioSpecs.resolveSpecEngine(spec, file)
    // Single resolution point: explicit request wins, else the spec's tuned default. The
    // engines always receive a concrete accelerator (never null) from this path.
    val effective = accelerator ?: AudioAccelerator.fromSpec(resolvedSpec)
    val engine = if (resolvedSpec.engineType == AsrEngineType.LITERTLM) {
      LiteRtLmAsrEngine(context, file, resolvedSpec, accelerator = effective)
    } else {
      MediaPipeAsrEngine(context, file, resolvedSpec, accelerator = effective)
    }
    engine.prepare()
    asrEngine = engine
    asrModelId = spec.modelId
    asrFilePath = file.absolutePath
    asrAccelerator = effective
    return engine
  }

  suspend fun loadTts(modelId: String, modelFile: File? = null, speakingRate: Float = 1.0f): MediaPipeTtsEngine = mutex.withLock {
    val spec = resolveTtsSpec(modelId)
      ?: throw ModelNotFoundException("Unknown TTS model id: $modelId")
    loadTtsLocked(spec, modelFile, speakingRate)
  }

  /**
   * Loads the TTS engine for an explicit [spec] (dynamic/imported models).
   *
   * [accelerator] optionally forces the MediaPipe delegate for this load (the per-request knob
   * behind `"accelerator": "cpu"|"gpu"|"npu"` on `/v1/server/audio/load`): null keeps the spec's
   * tuned default ([AudioAccelerator.fromSpec]). A load whose accelerator differs from the
   * resident engine's forces a reload; a load without one reuses whatever is resident. GPU/NPU
   * engines fall back to CPU automatically when their backend fails to initialize.
   */
  suspend fun loadTts(spec: AudioModelSpec, modelFile: File? = null, speakingRate: Float = 1.0f, accelerator: AudioAccelerator? = null): MediaPipeTtsEngine = mutex.withLock {
    loadTtsLocked(spec, modelFile, speakingRate, accelerator)
  }

  private suspend fun loadTtsLocked(spec: AudioModelSpec, modelFile: File?, speakingRate: Float, accelerator: AudioAccelerator? = null): MediaPipeTtsEngine {
    val file = modelFile ?: AudioModelSpecs.findModelFile(context, spec)
      ?: throw ModelNotFoundException(
        "TTS model file not found. Sideload ${spec.expectedFileName} into the app's external files directory."
      )
    if (!file.exists()) throw ModelNotFoundException("TTS model file missing: ${file.absolutePath}")

    // Effective accelerator: an explicit per-load request wins, else the spec default. Tracked so
    // a load that flips the backend forces a reload (mirrors the ASR path's asrAccelerator key).
    val effective = accelerator ?: AudioAccelerator.fromSpec(spec)
    // Reuse the resident engine when it is the same model+file+rate AND the request does not ask
    // for a different backend. accelerator == null always reuses; an explicit mismatch forces reload.
    if (ttsEngine != null && ttsModelId == spec.modelId && ttsFilePath == file.absolutePath &&
      ttsSpeakingRate == speakingRate && (accelerator == null || ttsEffectiveAccelerator == effective)
    ) {
      return ttsEngine!!
    }
    unloadTtsLocked()
    val engine = MediaPipeTtsEngine(context, file, spec, accelerator = effective, speakingRate = speakingRate)
    engine.prepare()
    ttsEngine = engine
    ttsModelId = spec.modelId
    ttsFilePath = file.absolutePath
    ttsSpeakingRate = speakingRate
    ttsEffectiveAccelerator = effective
    return engine
  }

  /**
   * The loaded TTS engine for [modelId] without triggering a load — null when nothing of that
   * model is resident. Used by the voices endpoint so a GET does not pull ~100 MB of weights.
   */
  fun ttsEngineIfLoaded(modelId: String?): MediaPipeTtsEngine? {
    val id = modelId ?: ttsModelId ?: return null
    return if (ttsModelId == id) ttsEngine else null
  }

  /**
   * Transcribes [wavBytes] (16-bit PCM WAV, mono or stereo, any source rate) with the loaded ASR
   * engine. Each engine owns its own sample rate (MediaPipe = 16 kHz, LiteRT-LM = per-model),
   * so the manager passes the raw bytes through.
   */
  suspend fun transcribe(wavBytes: ByteArray, modelId: String? = null): String {
    val engine = loadAsr(modelId ?: asrModelId ?: AudioModelSpecs.PARAKEET_TDT_06B_V3_ID)
    return engine.transcribe(wavBytes)
  }

  /** Synthesizes [text] and returns mono Float PCM at the model's native rate with the loaded TTS engine. */
  suspend fun synthesize(
    text: String,
    modelId: String? = null,
    voiceId: String? = null,
    locale: String? = null,
    speed: Float = 1.0f,
  ): TtsResult {
    val engine = loadTts(modelId ?: ttsModelId ?: AudioModelSpecs.KOKORO_82M_ID, speakingRate = speed)
    return engine.synthesize(text, voiceId, locale)
  }

  /** Releases the currently-loaded ASR engine. */
  suspend fun unloadAsr() = mutex.withLock { unloadAsrLocked() }

  /** Releases the currently-loaded TTS engine. */
  suspend fun unloadTts() = mutex.withLock { unloadTtsLocked() }

  /** Releases both engines. */
  suspend fun release() = mutex.withLock {
    unloadAsrLocked()
    unloadTtsLocked()
  }

  private suspend fun unloadAsrLocked() {
    val engine = asrEngine ?: return
    asrEngine = null
    asrModelId = null
    asrFilePath = null
    asrAccelerator = null
    runCatching { engine.close() }.onFailure { Log.w(TAG, "ASR engine close failed", it) }
  }

  private suspend fun unloadTtsLocked() {
    val engine = ttsEngine ?: return
    ttsEngine = null
    ttsModelId = null
    ttsFilePath = null
    ttsSpeakingRate = 1.0f
    ttsEffectiveAccelerator = null
    runCatching { engine.close() }.onFailure { Log.w(TAG, "TTS engine close failed", it) }
  }

  class ModelNotFoundException(message: String) : IllegalStateException(message)
}
