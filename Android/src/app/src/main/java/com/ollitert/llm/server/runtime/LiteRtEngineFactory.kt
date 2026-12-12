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

package com.ollitert.llm.server.runtime

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.ModelType
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.cleanUpLiteRtErrorMessage
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.DEFAULT_MAX_TOKEN
import com.ollitert.llm.server.data.prefs.DEFAULT_TEMPERATURE
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPK
import com.ollitert.llm.server.data.prefs.DEFAULT_TOPP
import com.ollitert.llm.server.data.prefs.DEFAULT_VISION_ACCELERATOR
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_LONG_CHARS
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_SHORT_CHARS
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.prefs.MIN_STORAGE_FOR_MODEL_INIT_BYTES
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.SAMPLER_SEED_CONFIG_KEY
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.bytesToMb
import com.ollitert.llm.server.data.prefs.configSpeculativeDecodingEnabled
import java.io.File
import kotlin.random.Random
import com.ollitert.llm.server.data.prefs.isVerboseDebugEnabled
private const val TAG = "OlliteRT.EngineFactory"

internal fun Map<String, Any>?.samplerSeedOrRandom(): Int =
  (this?.get(SAMPLER_SEED_CONFIG_KEY) as? Number)?.toInt()
    ?: Random.nextInt(1, Int.MAX_VALUE)

object LiteRtEngineFactory {

  private data class ExperimentalFlagState(
    val isSpeculativeDecodingEnabled: Boolean?,
    val isConversationConstrainedDecodingEnabled: Boolean,
    val useHwCacheUpdateForNpu: Boolean?,
    val enableNeonForNpuGreedySampling: Boolean?,
  )

  /**
   * Serializes every mutation of the process-global [ExperimentalFlags] statics.
   *
   * The flags are JVM-wide statics in the LiteRT SDK, but engine init runs on the
   * model-loader thread while conversation creation runs under the service's
   * inference lock on the executor thread (and a vision/audio reinit can overlap
   * a warmup load). Without this mutex, two threads flipping
   * `enableSpeculativeDecoding` / `enableConversationConstrainedDecoding` around
   * concurrent create calls can hand one of them the wrong native configuration.
   */
  private val nativeFlagScope = RestoredGlobalStateScope<ExperimentalFlagState>()

  @OptIn(ExperimentalApi::class)
  private fun captureExperimentalFlags(): ExperimentalFlagState {
    return ExperimentalFlagState(
      isSpeculativeDecodingEnabled = ExperimentalFlags.enableSpeculativeDecoding,
      isConversationConstrainedDecodingEnabled =
        ExperimentalFlags.enableConversationConstrainedDecoding,
      useHwCacheUpdateForNpu = ExperimentalFlags.useHwCacheUpdateForNpu,
      enableNeonForNpuGreedySampling = ExperimentalFlags.enableNeonForNpuGreedySampling,
    )
  }

  @OptIn(ExperimentalApi::class)
  private fun restoreExperimentalFlags(state: ExperimentalFlagState) {
    ExperimentalFlags.enableSpeculativeDecoding = state.isSpeculativeDecodingEnabled
    ExperimentalFlags.enableConversationConstrainedDecoding =
      state.isConversationConstrainedDecodingEnabled
    ExperimentalFlags.useHwCacheUpdateForNpu = state.useHwCacheUpdateForNpu
    ExperimentalFlags.enableNeonForNpuGreedySampling = state.enableNeonForNpuGreedySampling
  }

  /**
   * Turns on the handwritten NPU decode fast path that LiteRT-LM 0.20.x stopped
   * defaulting to.
   *
   * On 0.20.x, NPU decode on Tensor G3 power-cycles the EdgeTPU around every
   * decode step (~0.15 tok/s vs ~11 tok/s on 0.19.1). The 0.19.1 CLI forced the
   * handwritten KV-cache-update and NEON greedy-sampling paths on by default,
   * keeping the Tachyon session warm across a generation. Both knobs are new in
   * 0.20+ and default to null (= defer to the model's NPU executor metadata,
   * which AOT Tensor G3 bundles lack, landing on the slow path). Setting them
   * true restores 0.19.1-speed decode. Validated by @john-rocky on Pixel 8a
   * (0.15 -> 5.4+ tok/s, matching 0.19.1): google-ai-edge/LiteRT-LM#4961.
   *
   * `useHwMaskingForNpu` / `useHwPleForNpu` are deliberately left null: they
   * measured to change nothing on Tensor G3 (LiteRT-LM#4961), so they keep
   * deferring to the model's NPU executor metadata.
   *
   * Must be called inside [nativeFlagScope] and BEFORE the Engine is created —
   * the flags are read only at engine-construction / benchmark time.
   */
  @OptIn(ExperimentalApi::class)
  private fun applyNpuFastPathFlags() {
    ExperimentalFlags.useHwCacheUpdateForNpu = true
    ExperimentalFlags.enableNeonForNpuGreedySampling = true
  }

  /** Runs one native benchmark under the same flag ownership as engine construction. */
  @OptIn(ExperimentalApi::class)
  internal fun <Value> withSpeculativeDecodingFlag(
    isEnabled: Boolean,
    applyNpuFastPath: Boolean = false,
    action: () -> Value,
  ): Value = nativeFlagScope.run(
    capture = ::captureExperimentalFlags,
    restore = ::restoreExperimentalFlags,
  ) {
    ExperimentalFlags.enableSpeculativeDecoding = isEnabled
    if (applyNpuFastPath) {
      applyNpuFastPathFlags()
    }
    action()
  }


  /** Validates model file integrity and preflight storage before native engine instantiation. */
  fun validateModelFileAndStorage(context: Context, model: Model): String? {
    val modelPath = model.getPath(context = context)
    val modelFile = File(modelPath)
    if (!modelFile.exists()) {
      return context.getString(R.string.error_model_file_not_found, modelFile.name)
    }
    if (modelFile.length() < 1024) {
      return context.getString(R.string.error_model_file_corrupted, modelFile.length(), modelFile.name)
    }
    // The catalog's size belongs to its latest revision, not older installed revisions.
    val latest = model.latestModelFile
    val isLatest = latest == null || (model.version == latest.commitHash && model.downloadFileName == latest.fileName)
    if (isLatest && !model.isZip && model.sizeInBytes > 0 && modelFile.length() != model.sizeInBytes) {
      Log.e(TAG, "Model file size mismatch: on-disk=${modelFile.length()}, expected=${model.sizeInBytes}")
      return context.getString(
        R.string.error_model_file_size_mismatch,
        modelFile.length().bytesToMb().toString() + "MB",
        model.sizeInBytes.bytesToMb().toString() + "MB",
      )
    }

    try {
      val stat = StatFs(Environment.getDataDirectory().path)
      val availableBytes = stat.availableBlocksLong * stat.blockSizeLong
      if (availableBytes < MIN_STORAGE_FOR_MODEL_INIT_BYTES) {
        val availableMb = availableBytes.bytesToMb()
        val requiredMb = MIN_STORAGE_FOR_MODEL_INIT_BYTES.bytesToMb()
        return context.getString(R.string.error_storage_insufficient, availableMb.toString(), requiredMb.toString())
      }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to check storage before engine creation: ${e.message}")
    }
    return null
  }

  data class BackendResolution(
    val preferredBackend: Backend,
    val visionBackend: Backend,
    val effectiveAccelerator: String,
    val canFallbackToCpu: Boolean,
  )

  fun resolveBackends(
    context: Context,
    model: Model,
    configOverrides: Map<String, Any>?,
  ): BackendResolution {
    val accelerator = configOverrides?.let {
      (it[ConfigKeys.ACCELERATOR.id] as? String) ?: Accelerator.GPU.label
    } ?: model.getStringConfigValue(key = ConfigKeys.ACCELERATOR, defaultValue = Accelerator.GPU.label)

    val visionAccelerator = configOverrides?.let {
      (it[ConfigKeys.VISION_ACCELERATOR.id] as? String) ?: DEFAULT_VISION_ACCELERATOR.label
    } ?: model.getStringConfigValue(
      key = ConfigKeys.VISION_ACCELERATOR,
      defaultValue = DEFAULT_VISION_ACCELERATOR.label,
    )

    val gpuAccessible = GpuAvailability.isOpenClAccessible
    val canFallbackToCpu = model.accelerators.contains(Accelerator.CPU)

    Log.i(TAG, "Backend selection: requested=$accelerator, openCL=$gpuAccessible, " +
      "cpuFallbackAvailable=$canFallbackToCpu, accelerators=${model.accelerators}")
    if (ServerPrefs.isVerboseDebugEnabled(context)) {
      RequestLogStore.addEvent(
        "Backend: requested=$accelerator, OpenCL=${if (gpuAccessible) "OK" else "unavailable"}, " +
          "accelerators=${model.accelerators.map { it.label }}",
        level = LogLevel.DEBUG,
        modelName = model.name,
        category = EventCategory.MODEL,
      )
    }

    val effectiveAccelerator = if (accelerator == Accelerator.GPU.label && !gpuAccessible && canFallbackToCpu) {
      Log.w(TAG, "GPU requested but OpenCL not accessible — falling back to CPU")
      RequestLogStore.addEvent(
        "GPU unavailable (OpenCL not accessible), using CPU",
        level = LogLevel.WARNING,
        modelName = model.name,
        category = EventCategory.MODEL,
      )
      Accelerator.CPU.label
    } else {
      accelerator
    }

    val effectiveVisionAccelerator = if (visionAccelerator == Accelerator.GPU.label && !gpuAccessible) {
      Accelerator.CPU.label
    } else {
      visionAccelerator
    }

    val visionBackend = when (effectiveVisionAccelerator) {
      Accelerator.CPU.label -> Backend.CPU()
      Accelerator.GPU.label -> Backend.GPU()
      Accelerator.NPU.label,
      Accelerator.TPU.label -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
      else -> Backend.GPU()
    }

    val preferredBackend = when (effectiveAccelerator) {
      Accelerator.CPU.label -> Backend.CPU()
      Accelerator.GPU.label -> Backend.GPU()
      Accelerator.NPU.label,
      Accelerator.TPU.label -> Backend.NPU(nativeLibraryDir = context.applicationInfo.nativeLibraryDir)
      else -> Backend.CPU()
    }

    return BackendResolution(
      preferredBackend = preferredBackend,
      visionBackend = visionBackend,
      effectiveAccelerator = effectiveAccelerator,
      canFallbackToCpu = canFallbackToCpu,
    )
  }

  @OptIn(ExperimentalApi::class)
  fun createAndInitEngine(
    context: Context,
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    configOverrides: Map<String, Any>? = null,
    systemInstruction: Contents? = null,
    tools: List<ToolProvider> = listOf(),
    initialMessages: List<Message> = listOf(),
    enableConversationConstrainedDecoding: Boolean = false,
    onDone: (String) -> Unit,
    instanceCount: Int = 1,
  ) {
    val validationError = validateModelFileAndStorage(context, model)
    if (validationError != null) {
      onDone(validationError)
      return
    }

    val maxTokens = configOverrides?.let {
      (it[ConfigKeys.MAX_TOKENS.id] as? Number)?.toInt() ?: DEFAULT_MAX_TOKEN
    } ?: model.getIntConfigValue(key = ConfigKeys.MAX_TOKENS, defaultValue = DEFAULT_MAX_TOKEN)
    val topK = configOverrides?.let {
      (it[ConfigKeys.TOPK.id] as? Number)?.toInt() ?: DEFAULT_TOPK
    } ?: model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
    val topP = configOverrides?.let {
      (it[ConfigKeys.TOPP.id] as? Number)?.toFloat() ?: DEFAULT_TOPP
    } ?: model.getFloatConfigValue(key = ConfigKeys.TOPP, defaultValue = DEFAULT_TOPP)
    val temperature = configOverrides?.let {
      (it[ConfigKeys.TEMPERATURE.id] as? Number)?.toFloat() ?: DEFAULT_TEMPERATURE
    } ?: model.getFloatConfigValue(key = ConfigKeys.TEMPERATURE, defaultValue = DEFAULT_TEMPERATURE)
    val seed = configOverrides.samplerSeedOrRandom()

    val backendResolution = resolveBackends(context, model, configOverrides)
    val preferredBackend = backendResolution.preferredBackend
    val visionBackend = backendResolution.visionBackend
    val canFallbackToCpu = backendResolution.canFallbackToCpu
    val modelPath = model.getPath(context = context)

    fun engineConfigFor(backend: Backend, vision: Backend) = EngineConfig(
      modelPath = modelPath,
      backend = backend,
      visionBackend = if (supportImage) vision else null,
      // GPU audio acceleration is opt-in (Settings → Model Behaviour): the
      // executor may be unsupported on some devices, so CPU stays the default.
      audioBackend = when {
        !supportAudio -> null
        ServerPrefs.isAudioGpuAccelerationEnabled(context) -> Backend.GPU()
        else -> Backend.CPU()
      },
      maxNumTokens = maxTokens,
      cacheDir =
        if (modelPath.startsWith("/data/local/tmp"))
          context.getExternalFilesDir(null)?.absolutePath
        else null,
    )

    val modelInfo: ModelInfo? = try {
      ModelInfo.from(modelPath)
    } catch (e: Exception) {
      Log.w(TAG, "ModelInfo probe failed for '${model.name}': ${e.message}")
      null
    }

    val isEmbeddingModel = modelInfo?.modelType == ModelType.EMBEDDING
    var supportsSpeculativeDecoding = false
    modelInfo?.let { info ->
      try {
        supportsSpeculativeDecoding = (info as? ModelInfo.Llm)?.hasSpeculativeDecodingSupport() ?: false
      } catch (e: Exception) {
        Log.w(TAG, "Spec-decode capability probe failed for '${model.name}': ${e.message}")
      } finally {
        try { info.close() } catch (_: Exception) { }
      }
    }

    if (isEmbeddingModel) {
      initEmbeddingEngine(
        context = context,
        model = model,
        modelPath = modelPath,
        preferredBackend = preferredBackend,
        visionBackend = visionBackend,
        supportImage = supportImage,
        supportAudio = supportAudio,
        canFallbackToCpu = canFallbackToCpu,
        instanceCount = instanceCount,
        onDone = onDone,
      )
      return
    }

    val specDecUserEnabled = configOverrides?.configSpeculativeDecodingEnabled()
      ?: model.configValues.configSpeculativeDecodingEnabled()
      ?: false
    val enableSpeculativeDecoding = supportsSpeculativeDecoding &&
      ModelCapability.SPECULATIVE_DECODING in model.capabilities &&
      specDecUserEnabled

    // Creates [count] independent engine+conversation instances of the same model
    // (multi-instance pool: concurrent requests run in parallel across instances).
    // Rolls every created instance back if any of them fails.
    fun createInstances(count: Int, backend: Backend, vision: Backend, specDecoding: Boolean): List<LlmModelInstance> {
      val created = ArrayList<LlmModelInstance>(count)
      try {
        repeat(count) { _ ->
          created.add(
            initEngineWithConversation(
              engineConfig = engineConfigFor(backend, vision),
              enableSpeculativeDecoding = specDecoding,
              enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
              topK = topK,
              topP = topP,
              temperature = temperature,
              seed = seed,
              systemInstruction = systemInstruction,
              tools = tools,
              initialMessages = initialMessages,
            ),
          )
        }
      } catch (t: Throwable) {
        for (inst in created) {
          try { inst.conversation.close() } catch (_: Exception) { }
          try { inst.engine.close() } catch (_: Exception) { }
        }
        System.gc()
        throw t
      }
      return created
    }

    val wantedInstances = instanceCount.coerceAtLeast(1)

    try {
      val instances = createInstances(wantedInstances, preferredBackend, visionBackend, enableSpeculativeDecoding)
      model.instance = instances.first()
      ModelInstancePool.set(model.name, instances)
      Log.i(TAG, "Engine initialized successfully on ${preferredBackend::class.simpleName} for '${model.name}'" +
        " (speculative_decoding=$enableSpeculativeDecoding, instances=${instances.size})")
      RequestLogStore.addEvent(
        "Engine initialized on ${preferredBackend::class.simpleName}" +
          if (enableSpeculativeDecoding) " (MTP enabled)" else "" +
          if (instances.size > 1) " (${instances.size} instances)" else "",
        level = LogLevel.INFO,
        modelName = model.name,
        category = EventCategory.MODEL,
      )
    } catch (e: Exception) {
      ModelInstancePool.clear(model.name)
      Log.e(TAG, "Engine init failed for '${model.name}' with ${preferredBackend::class.simpleName}: " +
        "[${e::class.simpleName}] ${e.message}", e)
      // Safety-net: retry with CPU fallback if GPU init failed
      if (preferredBackend is Backend.GPU && canFallbackToCpu) {
        Log.w(TAG, "GPU initialization failed, retrying with CPU backend")
        ServerMetrics.onCpuFallbackStarted()
        RequestLogStore.addEvent(
          "GPU init failed, retrying with CPU: ${e.message?.take(LOG_ERROR_PREVIEW_SHORT_CHARS)}",
          level = LogLevel.WARNING,
          modelName = model.name,
          category = EventCategory.MODEL,
        )
        try {
          val instances = createInstances(wantedInstances, Backend.CPU(), Backend.CPU(), false)
          model.instance = instances.first()
          ModelInstancePool.set(model.name, instances)
          // CPU fallback also forces the vision backend to CPU — a GPU that just failed
          // for the main backend is unlikely to succeed for vision either.
          Log.i(TAG, "CPU fallback successful for '${model.name}' (${instances.size} instances)")
          RequestLogStore.addEvent(
            "Model loaded on CPU (GPU unavailable on this device)",
            level = LogLevel.INFO,
            modelName = model.name,
            category = EventCategory.MODEL,
          )
          onDone("")
          return
        } catch (fallbackEx: Exception) {
          Log.e(TAG, "CPU fallback also failed for '${model.name}': " +
            "[${fallbackEx::class.simpleName}] ${fallbackEx.message}", fallbackEx)
          RequestLogStore.addEvent(
            "CPU fallback failed: [${fallbackEx::class.simpleName}] ${fallbackEx.message?.take(LOG_ERROR_PREVIEW_LONG_CHARS)}",
            level = LogLevel.ERROR,
            modelName = model.name,
            category = EventCategory.MODEL,
          )
        }
      } else {
        RequestLogStore.addEvent(
          "${preferredBackend::class.simpleName} init failed: [${e::class.simpleName}] ${e.message?.take(LOG_ERROR_PREVIEW_LONG_CHARS)}",
          level = LogLevel.ERROR,
          modelName = model.name,
          category = EventCategory.MODEL,
        )
      }

      onDone(cleanUpLiteRtErrorMessage(e.message ?: context.getString(R.string.error_unknown)))
      return
    }
    onDone("")
  }

  /**
   * Creates and initializes [instanceCount] independent [EmbeddingEngine]s for an
   * embedding model (detected via [ModelInfo]), storing the first in [Model.instance]
   * and the whole set in [EmbeddingInstancePool]. Mirrors the chat path's
   * multi-instance pool, GPU→CPU fallback, and logging, minus
   * conversations/samplers (not applicable to embeddings). The first engine
   * decides the backend (preferred, CPU fallback if that fails); the rest use
   * the same backend. Rolls every created engine back if any of them fails.
   */
  @OptIn(ExperimentalApi::class)
  private fun initEmbeddingEngine(
    context: Context,
    model: Model,
    modelPath: String,
    preferredBackend: Backend,
    visionBackend: Backend,
    supportImage: Boolean,
    supportAudio: Boolean,
    canFallbackToCpu: Boolean,
    instanceCount: Int = 1,
    onDone: (String) -> Unit,
  ) {
    fun embeddingConfigFor(backend: Backend, vision: Backend) = EmbeddingEngineConfig(
      modelPath = modelPath,
      backend = backend,
      visionBackend = if (supportImage) vision else null,
      audioBackend = if (supportAudio) Backend.CPU() else null,
      cacheDir =
        if (modelPath.startsWith("/data/local/tmp"))
          context.getExternalFilesDir(null)?.absolutePath
        else null,
    )

    fun attempt(backend: Backend, vision: Backend): EmbeddingEngine? = try {
      val engine = EmbeddingEngine(embeddingConfigFor(backend, vision))
      engine.initialize()
      engine
    } catch (e: Exception) {
      Log.e(TAG, "Embedding engine init failed for '${model.name}' with ${backend::class.simpleName}: " +
        "[${e::class.simpleName}] ${e.message}", e)
      null
    }

    val wanted = instanceCount.coerceAtLeast(1)
    val engines = ArrayList<EmbeddingEngine>(wanted)
    var backend = preferredBackend
    var vision = visionBackend
    try {
      repeat(wanted) { i ->
        val engine = if (i == 0) {
          attempt(backend, vision)
            ?: if (backend is Backend.GPU && canFallbackToCpu) {
              Log.w(TAG, "GPU embedding init failed, retrying with CPU backend for '${model.name}'")
              ServerMetrics.onCpuFallbackStarted()
              backend = Backend.CPU()
              vision = Backend.CPU()
              attempt(backend, vision)
            } else null
        } else {
          attempt(backend, vision)
        }
        if (engine == null) {
          throw Exception(
            "Embedding engine init failed for '${model.name}' on ${backend::class.simpleName} " +
              "(instance ${i + 1} of $wanted)"
          )
        }
        engines.add(engine)
      }
    } catch (e: Exception) {
      for (eng in engines) {
        try { eng.close() } catch (_: Exception) { }
      }
      System.gc()
      Log.e(TAG, "Embedding engine init failed for '${model.name}' ($wanted instances): " +
        "[${e::class.simpleName}] ${e.message}", e)
      RequestLogStore.addEvent(
        "Embedding engine init failed: ${e.message?.take(LOG_ERROR_PREVIEW_SHORT_CHARS)}",
        level = LogLevel.ERROR,
        modelName = model.name,
        category = EventCategory.MODEL,
      )
      onDone(context.getString(R.string.error_unknown))
      return
    }

    model.instance = engines.first()
    EmbeddingInstancePool.set(model.name, engines)
    Log.i(TAG, "Embedding engine initialized on ${backend::class.simpleName} for '${model.name}'" +
      " (${engines.size} instances)")
    RequestLogStore.addEvent(
      "Embedding engine initialized" +
        if (engines.size > 1) " (${engines.size} instances)" else "",
      level = LogLevel.INFO,
      modelName = model.name,
      category = EventCategory.MODEL,
    )
    onDone("")
  }

  /**
   * Builds an [Engine] from [engineConfig], initializes it, and creates the initial
   * [Conversation]. Shared by the preferred-backend path and the CPU fallback path in
   * [createAndInitEngine]; callers only decide which backend config to pass and how to
   * log/report outcomes.
   *
   * Owns resource safety for the half-constructed pair: if engine creation, initialization,
   * or conversation creation throws, the engine is closed and GC is hinted before rethrowing.
   */
  @OptIn(ExperimentalApi::class)
  private fun initEngineWithConversation(
    engineConfig: EngineConfig,
    enableSpeculativeDecoding: Boolean,
    enableConversationConstrainedDecoding: Boolean,
    topK: Int,
    topP: Float,
    temperature: Float,
    seed: Int,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    initialMessages: List<Message>,
  ): LlmModelInstance = nativeFlagScope.run(
    capture = ::captureExperimentalFlags,
    restore = ::restoreExperimentalFlags,
  ) {
    ExperimentalFlags.enableSpeculativeDecoding = enableSpeculativeDecoding
    if (engineConfig.backend is Backend.NPU) {
      // LiteRT-LM 0.20.x regression: without the handwritten NPU decode paths the
      // EdgeTPU power-cycles around every decode step on Tensor G3 (~0.15 tok/s).
      // The flags are read at Engine construction, so set them before creating it.
      // See google-ai-edge/LiteRT-LM#4961.
      applyNpuFastPathFlags()
    }
    var engine: Engine? = null
    try {
      val initializedEngine = Engine(engineConfig)
      engine = initializedEngine
      initializedEngine.initialize()
      ExperimentalFlags.enableSpeculativeDecoding = false

      ExperimentalFlags.enableConversationConstrainedDecoding =
        enableConversationConstrainedDecoding
      // NPU backends reject custom sampler configs, so only non-NPU gets one.
      val useSampler = engineConfig.backend !is Backend.NPU
      val conversation = initializedEngine.createConversation(
        ConversationConfig(
          // Flag only gates whether per-message ResponseFormat is permitted —
          // it has no effect unless a request actually passes one. Always-on
          // so json_schema requests can use native constrained decoding.
          enableResponseFormat = true,
          samplerConfig =
            if (useSampler) {
              SamplerConfig(
                topK = topK,
                topP = topP.toDouble(),
                temperature = temperature.toDouble(),
                seed = seed,
              )
            } else {
              null
            },
          systemInstruction = systemInstruction,
          tools = tools,
          initialMessages = initialMessages,
          automaticToolCalling = false,
        ),
      )
      LlmModelInstance(engine = initializedEngine, conversation = conversation)
    } catch (failure: Throwable) {
      try { engine?.close() } catch (closeEx: Exception) {
        Log.w(TAG, "Engine.close() failed during init cleanup", closeEx)
      }
      System.gc()
      throw failure
    }
  }

  @OptIn(ExperimentalApi::class)
  fun createConversation(
    engine: Engine,
    model: Model,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    initialMessages: List<Message>,
    enableConversationConstrainedDecoding: Boolean,
  ): Conversation {
    val topK = model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
    val topP = model.getFloatConfigValue(key = ConfigKeys.TOPP, defaultValue = DEFAULT_TOPP)
    val temperature =
      model.getFloatConfigValue(key = ConfigKeys.TEMPERATURE, defaultValue = DEFAULT_TEMPERATURE)
    val seed = model.configValues.samplerSeedOrRandom()

    val accelerator =
      model.getStringConfigValue(
        key = ConfigKeys.ACCELERATOR,
        defaultValue = Accelerator.GPU.label,
      )
    return nativeFlagScope.run(
      capture = ::captureExperimentalFlags,
      restore = ::restoreExperimentalFlags,
    ) {
      ExperimentalFlags.enableConversationConstrainedDecoding =
        enableConversationConstrainedDecoding
      val isNpuBackend = accelerator == Accelerator.NPU.label || accelerator == Accelerator.TPU.label
      engine.createConversation(
        ConversationConfig(
          // Flag only gates whether per-message ResponseFormat is permitted —
          // it has no effect unless a request actually passes one. Always-on
          // so json_schema requests can use native constrained decoding.
          enableResponseFormat = true,
          samplerConfig =
            if (!isNpuBackend) {
              SamplerConfig(
                topK = topK,
                topP = topP.toDouble(),
                temperature = temperature.toDouble(),
                seed = seed,
              )
            } else {
              null
            },
          systemInstruction = systemInstruction,
          tools = tools,
          initialMessages = initialMessages,
          automaticToolCalling = false,
        )
      )
    }
  }
}
