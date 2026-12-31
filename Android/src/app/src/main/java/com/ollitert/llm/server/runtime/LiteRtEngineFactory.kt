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
import android.os.SystemClock
import com.ollitert.llm.server.diagnostics.CREATING_ENGINE
import com.ollitert.llm.server.diagnostics.ENGINE_TAG
import com.ollitert.llm.server.diagnostics.EngineCreationException
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.recordIncident
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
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
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.SAMPLER_SEED_CONFIG_KEY
import com.ollitert.llm.server.data.prefs.configTemperature
import com.ollitert.llm.server.data.prefs.configTopK
import com.ollitert.llm.server.data.prefs.configTopP
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.configSpeculativeDecodingEnabled
import com.ollitert.llm.server.runtime.npu.NpuRuntime
import com.ollitert.llm.server.runtime.npu.usesNpu
import java.io.File
import java.io.IOException
import kotlin.random.Random
import com.ollitert.llm.server.data.prefs.isVerboseDebugEnabled
private const val TAG = ENGINE_TAG

internal fun Map<String, Any>?.samplerSeedOrRandom(): Int =
  (this?.get(SAMPLER_SEED_CONFIG_KEY) as? Number)?.toInt()
    ?: Random.nextInt(1, Int.MAX_VALUE)

internal fun speculativeDecodingConfig(enabled: Boolean): SpeculativeDecodingConfig =
  SpeculativeDecodingConfig(
    mode = if (enabled) SpeculativeDecodingMode.ON else SpeculativeDecodingMode.OFF,
  )

object LiteRtEngineFactory {

  private data class NativeFlagState(
    val conversationConstrainedDecoding: Boolean,
    val neonGreedySamplingForNpu: Boolean?,
    val hwMaskingForNpu: Boolean?,
    val hwCacheUpdateForNpu: Boolean?,
    val hwPleForNpu: Boolean?,
  )

  /**
   * Serializes access to the process-global LiteRT flags the app changes.
   *
   * These flags are JVM-wide statics in the LiteRT SDK, but engine init runs on the
   * model-loader thread while conversation creation runs under the service's
   * inference lock on the executor thread (and a vision/audio reinit can overlap
   * a warmup load). Without this mutex, concurrent conversation creation or
   * benchmarking could read another operation's flag value.
   */
  private val nativeFlagScope = RestoredGlobalStateScope<NativeFlagState>()

  @OptIn(ExperimentalApi::class)
  private fun captureExperimentalFlags() = NativeFlagState(
    conversationConstrainedDecoding = ExperimentalFlags.enableConversationConstrainedDecoding,
    neonGreedySamplingForNpu = ExperimentalFlags.enableNeonForNpuGreedySampling,
    hwMaskingForNpu = ExperimentalFlags.useHwMaskingForNpu,
    hwCacheUpdateForNpu = ExperimentalFlags.useHwCacheUpdateForNpu,
    hwPleForNpu = ExperimentalFlags.useHwPleForNpu,
  )

  @OptIn(ExperimentalApi::class)
  private fun restoreExperimentalFlags(state: NativeFlagState) {
    ExperimentalFlags.enableConversationConstrainedDecoding = state.conversationConstrainedDecoding
    ExperimentalFlags.enableNeonForNpuGreedySampling = state.neonGreedySamplingForNpu
    ExperimentalFlags.useHwMaskingForNpu = state.hwMaskingForNpu
    ExperimentalFlags.useHwCacheUpdateForNpu = state.hwCacheUpdateForNpu
    ExperimentalFlags.useHwPleForNpu = state.hwPleForNpu
  }

  /**
   * Runs native work that reads the process-global flags, such as engine creation or a benchmark,
   * with the flags [backend] needs.
   *
   * LiteRT-LM 0.20 turned the optimized NPU paths off for models whose metadata does not request
   * them. On Tensor G3, decoding then dropped from about 12 to 0.15 tokens per second. The SDK
   * does not report whether a model has that metadata, so all four are turned on, as they were
   * by default before 0.20. This also overrides a model that explicitly turns one off.
   * https://github.com/google-ai-edge/LiteRT-LM/issues/4961
   */
  @OptIn(ExperimentalApi::class)
  internal fun <Value> withNativeFlagScope(backend: Backend?, action: () -> Value): Value =
    nativeFlagScope.run(
      capture = ::captureExperimentalFlags,
      restore = ::restoreExperimentalFlags,
    ) {
      if (backend is Backend.NPU) {
        ExperimentalFlags.enableNeonForNpuGreedySampling = true
        ExperimentalFlags.useHwMaskingForNpu = true
        ExperimentalFlags.useHwCacheUpdateForNpu = true
        ExperimentalFlags.useHwPleForNpu = true
      }
      action()
    }


  /** Two models must not load at the same time, because this can use all the memory of the phone. */
  internal val engineLoadLock = Any()

  /** Validates model file integrity before native engine instantiation. */
  internal fun validateModelFile(context: Context, model: Model): String? {
    val modelPath = model.getPath(context = context)
    val modelFile = File(modelPath)
    if (!modelFile.exists()) {
      return context.getString(R.string.error_model_file_not_found, modelFile.name)
    }
    val actualBytes = modelFile.length()
    if (actualBytes < 1024) {
      return context.getString(R.string.error_model_file_corrupted, actualBytes, modelFile.name)
    }
    // The catalog's size belongs to its latest revision, not older installed revisions.
    val latest = model.latestModelFile
    val isLatest = latest == null || (model.version == latest.commitHash && model.downloadFileName == latest.fileName)
    if (isLatest && !model.isZip && model.sizeInBytes > 0 && actualBytes != model.sizeInBytes) {
      return context.getString(R.string.error_model_file_size_mismatch, actualBytes, model.sizeInBytes)
    }
    return null
  }

  /** Returns an error text when the storage is too small to load the running [model] again with its media parts. */
  fun storageErrorForReload(context: Context, model: Model): String? {
    val modelFile = File(model.getPath(context = context))
    val backend = if (model.loadedAccelerator == Accelerator.CPU.label) Backend.CPU() else Backend.GPU()
    return CpuWeightCache.storageError(context, backend, modelFile, cacheDirFor(context, modelFile.path), hasMediaParts = true)
  }

  /** The runtime stores its caches next to the model by default. */
  internal fun cacheDirFor(context: Context, modelPath: String): File? =
    if (modelPath.startsWith("/data/local/tmp")) context.getExternalFilesDir(null) else null

  data class BackendResolution(
    val preferredBackend: Backend,
    val visionBackend: Backend,
    val isAudioCompiledForNpu: Boolean,
    val effectiveAccelerator: String,
    val canFallbackToCpu: Boolean,
  )

  /** The accelerator for the main part of [model]: its setting, or the CPU if the app cannot use the GPU. */
  internal fun resolveAccelerator(context: Context, model: Model): String {
    val accelerator = model.getStringConfigValue(key = ConfigKeys.ACCELERATOR, defaultValue = Accelerator.GPU.label)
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

    return if (accelerator == Accelerator.GPU.label && !gpuAccessible && canFallbackToCpu) {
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
  }

  internal fun backendFor(accelerator: String, npuLibraryDir: String): Backend = when (accelerator) {
    Accelerator.GPU.label -> Backend.GPU()
    Accelerator.NPU.label,
    Accelerator.TPU.label -> Backend.NPU(nativeLibraryDir = npuLibraryDir)
    else -> Backend.CPU()
  }

  private fun resolveBackends(
    context: Context,
    model: Model,
    npuLibraryDir: String,
  ): BackendResolution {
    val visionAccelerator = model.getStringConfigValue(
      key = ConfigKeys.VISION_ACCELERATOR,
      defaultValue = DEFAULT_VISION_ACCELERATOR.label,
    )

    val effectiveAccelerator = resolveAccelerator(context, model)
    val effectiveVisionAccelerator = if (visionAccelerator == Accelerator.GPU.label && !GpuAvailability.isOpenClAccessible) {
      Accelerator.CPU.label
    } else {
      visionAccelerator
    }

    val preferredBackend = backendFor(effectiveAccelerator, npuLibraryDir)

    val modelFile = File(model.getPath(context = context))
    fun isCompiled(partType: String) =
      preferredBackend is Backend.NPU && ModelFileHeader.isCompiledForNpu(modelFile, partType)

    val visionBackend = if (isCompiled(ModelFileHeader.VISION_PART_TYPE)) preferredBackend else when (effectiveVisionAccelerator) {
      Accelerator.CPU.label -> Backend.CPU()
      Accelerator.GPU.label -> Backend.GPU()
      Accelerator.NPU.label,
      Accelerator.TPU.label -> Backend.NPU(nativeLibraryDir = npuLibraryDir)
      else -> Backend.GPU()
    }

    val isAudioCompiledForNpu = isCompiled(ModelFileHeader.AUDIO_PART_TYPE)
    Log.i(TAG, "Media parts: vision=${visionBackend::class.simpleName}, audioCompiledForNpu=$isAudioCompiledForNpu")

    return BackendResolution(
      preferredBackend = preferredBackend,
      visionBackend = visionBackend,
      isAudioCompiledForNpu = isAudioCompiledForNpu,
      effectiveAccelerator = effectiveAccelerator,
      canFallbackToCpu = model.accelerators.contains(Accelerator.CPU),
    )
  }

  @OptIn(ExperimentalApi::class)
  fun createAndInitEngine(
    context: Context,
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    initialMessages: List<Message>,
    enableConversationConstrainedDecoding: Boolean,
    onDone: (String) -> Unit,
  ) {
    // This app writes these texts, so they can go to the log.
    fun refuse(error: String) {
      Log.e(TAG, "'${model.name}' cannot be loaded: $error")
      onDone(error)
    }
    val validationError = validateModelFile(context, model)
    if (validationError != null) {
      refuse(validationError)
      return
    }

    val maxTokens = model.getIntConfigValue(key = ConfigKeys.MAX_TOKENS, defaultValue = DEFAULT_MAX_TOKEN)
    val topK = model.getIntConfigValue(key = ConfigKeys.TOPK, defaultValue = DEFAULT_TOPK)
    val topP = model.getFloatConfigValue(key = ConfigKeys.TOPP, defaultValue = DEFAULT_TOPP)
    val temperature = model.getFloatConfigValue(key = ConfigKeys.TEMPERATURE, defaultValue = DEFAULT_TEMPERATURE)
    val seed = model.configValues.samplerSeedOrRandom()

    val npuLibraryDir = if (!model.usesNpu) "" else try {
      NpuRuntime.libraryDir(context)
    } catch (e: IOException) {
      Log.e(TAG, "'${model.name}' cannot be loaded without the NPU libraries", e)
      onDone(e.message.orEmpty())
      return
    }
    val backendResolution = resolveBackends(context, model, npuLibraryDir)
    val preferredBackend = backendResolution.preferredBackend
    val visionBackend = backendResolution.visionBackend
    val canFallbackToCpu = backendResolution.canFallbackToCpu
    val modelPath = model.getPath(context = context)
    val cacheDir = cacheDirFor(context, modelPath)

    fun storageErrorFor(backend: Backend) = CpuWeightCache.storageError(
      context, backend, File(modelPath), cacheDir, hasMediaParts = supportImage || supportAudio,
    )
    val storageError = storageErrorFor(preferredBackend)
    if (storageError != null) {
      refuse(storageError)
      return
    }

    // GPU audio acceleration is opt-in (Settings → Model Behaviour): the
    // executor may be unsupported on some devices, so CPU stays the default.
    val audioBackend = when {
      backendResolution.isAudioCompiledForNpu -> preferredBackend
      ServerPrefs.isAudioGpuAccelerationEnabled(context) -> Backend.GPU()
      else -> Backend.CPU()
    }

    fun engineConfigFor(backend: Backend, vision: Backend, audio: Backend, speculativeDecoding: Boolean) = EngineConfig(
      modelPath = modelPath,
      backend = backend,
      visionBackend = if (supportImage) vision else null,
      audioBackend = if (supportAudio) audio else null,
      maxNumTokens = maxTokens,
      speculativeDecodingConfig = speculativeDecodingConfig(speculativeDecoding),
      cacheDir = cacheDir?.absolutePath,
    )

    val supportsSpeculativeDecoding = try {
      ModelInfo.from(modelPath).use { modelInfo ->
        (modelInfo as? ModelInfo.Llm)?.hasSpeculativeDecodingSupport() == true
      }
    } catch (e: Exception) {
      Log.w(TAG, "Capabilities probe failed for '${model.name}'", EngineCreationException(e))
      false
    }

    val specDecUserEnabled = model.configValues.configSpeculativeDecodingEnabled()
      ?: false
    val enableSpeculativeDecoding = supportsSpeculativeDecoding &&
      ModelCapability.SPECULATIVE_DECODING in model.capabilities &&
      specDecUserEnabled

    try {
      model.instance = initEngineWithConversation(
        engineConfig = engineConfigFor(preferredBackend, visionBackend, audioBackend, enableSpeculativeDecoding),
        speculativeDecodingEnabled = enableSpeculativeDecoding,
        enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
        topK = topK,
        topP = topP,
        temperature = temperature,
        seed = seed,
        systemInstruction = systemInstruction,
        tools = tools,
        initialMessages = initialMessages,
      )
      model.loadedContextTokens = maxTokens
      model.loadedAccelerator = backendResolution.effectiveAccelerator
      Log.i(TAG, "Engine initialized successfully on ${preferredBackend::class.simpleName} for '${model.name}'" +
        " (speculative_decoding=$enableSpeculativeDecoding)")
      RequestLogStore.addEvent(
        "Engine initialized on ${preferredBackend::class.simpleName}" +
          if (enableSpeculativeDecoding) " (MTP enabled)" else "",
        level = LogLevel.INFO,
        modelName = model.name,
        category = EventCategory.MODEL,
      )
    } catch (failure: Exception) {
      Log.e(TAG, "Engine init failed for '${model.name}' with ${preferredBackend::class.simpleName}", failure)
      val e = failure.withoutWrapper()
      // Safety-net: retry with CPU fallback if GPU init failed. A model on the CPU can also use the
      // GPU, for its vision or audio part.
      val mediaUsedGpu = (supportImage && visionBackend is Backend.GPU) || (supportAudio && audioBackend is Backend.GPU)
      val usedGpu = preferredBackend is Backend.GPU || (preferredBackend is Backend.CPU && mediaUsedGpu)
      if (usedGpu && canFallbackToCpu) {
        Log.w(TAG, "GPU initialization failed, retrying with CPU backend")
        ServerMetrics.onCpuFallbackStarted()
        RequestLogStore.addEvent(
          "GPU init failed, retrying with CPU",
          unsafeDetails = "${e.message?.take(LOG_ERROR_PREVIEW_SHORT_CHARS)}",
          level = LogLevel.WARNING,
          modelName = model.name,
          category = EventCategory.MODEL,
        )
        val cpuStorageError = storageErrorFor(Backend.CPU())
        if (cpuStorageError != null) {
          refuse(cpuStorageError)
          return
        }
        try {
          val fallbackSpeculativeDecoding = enableSpeculativeDecoding && preferredBackend is Backend.CPU
          model.instance = initEngineWithConversation(
            // CPU fallback also forces the vision and audio backends to CPU — a GPU that
            // just failed for one part is unlikely to succeed for the others.
            engineConfig = engineConfigFor(
              Backend.CPU(), Backend.CPU(), Backend.CPU(),
              speculativeDecoding = fallbackSpeculativeDecoding,
            ),
            speculativeDecodingEnabled = fallbackSpeculativeDecoding,
            enableConversationConstrainedDecoding = enableConversationConstrainedDecoding,
            topK = topK,
            topP = topP,
            temperature = temperature,
            seed = seed,
            systemInstruction = systemInstruction,
            tools = tools,
            initialMessages = initialMessages,
          )
          model.loadedContextTokens = maxTokens
          model.loadedAccelerator = Accelerator.CPU.label
          if (enableSpeculativeDecoding && !fallbackSpeculativeDecoding) {
            // Keep in-memory model config and live metrics consistent when CPU fallback disables MTP.
            model.configValues = model.configValues + (ConfigKeys.ENABLE_SPECULATIVE_DECODING.id to false)
            ServerMetrics.setSpeculativeDecodingEnabled(false)
          }
          Log.i(TAG, "CPU fallback successful for '${model.name}' (speculative_decoding=$fallbackSpeculativeDecoding)")
          RequestLogStore.addEvent(
            "Model loaded on CPU (GPU unavailable on this device)",
            level = LogLevel.INFO,
            modelName = model.name,
            category = EventCategory.MODEL,
          )
          onDone("")
          return
        } catch (fallbackFailure: Exception) {
          Log.e(TAG, "CPU fallback also failed for '${model.name}'", fallbackFailure)
          val fallbackEx = fallbackFailure.withoutWrapper()
          RequestLogStore.addEvent(
            "CPU fallback failed",
            unsafeDetails = "[${fallbackEx::class.simpleName}] ${fallbackEx.message?.take(LOG_ERROR_PREVIEW_LONG_CHARS)}",
            level = LogLevel.ERROR,
            modelName = model.name,
            category = EventCategory.MODEL,
          )
        }
      } else {
        RequestLogStore.addEvent(
          "${preferredBackend::class.simpleName} init failed",
          unsafeDetails = "[${e::class.simpleName}] ${e.message?.take(LOG_ERROR_PREVIEW_LONG_CHARS)}",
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

  /** The user sees the error of the runtime. */
  private fun Exception.withoutWrapper(): Throwable = if (this is EngineCreationException) cause ?: this else this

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
    speculativeDecodingEnabled: Boolean,
    enableConversationConstrainedDecoding: Boolean,
    topK: Int,
    topP: Float,
    temperature: Float,
    seed: Int,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    initialMessages: List<Message>,
  ): LlmModelInstance = synchronized(engineLoadLock) { withNativeFlagScope(engineConfig.backend) {
    var engine: Engine? = null
    // Before the native calls, because they can end the app without an error.
    val setup = "${describe(engineConfig)}, MTP=$speculativeDecodingEnabled"
    val incidentKind = "load-${engineConfig.backend?.let { it::class.simpleName }}"
    // The first text tells the filter of the system log that the runtime has no text of a request.
    Log.noteWithState(TAG, (if (ModelTurns.isAnyOpen) "Creating the engine next to another model: " else CREATING_ENGINE) + setup)
    val startMs = SystemClock.elapsedRealtime()
    try {
      val initializedEngine = try {
        Engine(engineConfig).also {
          engine = it
          it.initialize()
        }
      } catch (e: Exception) {
        throw EngineCreationException(e)
      }
      // From here on, the runtime has the system prompt. The filter of the system log needs this message.
      Log.i(TAG, "Creating the conversation")
      ExperimentalFlags.enableConversationConstrainedDecoding =
        enableConversationConstrainedDecoding
      // NPU backends reject custom sampler configs, so only non-NPU gets one.
      val useSampler = engineConfig.backend !is Backend.NPU
      fun newConversation(chatTemplate: String?) = initializedEngine.createConversation(
        ConversationConfig(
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
          chatTemplate = chatTemplate,
        ),
      )
      val (conversation, chatTemplate) =
        ChatTemplateCompatibility.createConversation(File(engineConfig.modelPath), create = ::newConversation)
      Log.noteWithState(TAG, "Engine ready after ${SystemClock.elapsedRealtime() - startMs} ms")
      LlmModelInstance(initializedEngine, conversation, chatTemplate, speculativeDecodingEnabled)
    } catch (failure: Throwable) {
      // This also ends the time without a prompt when the creation failed. The filter of the system log needs this message.
      Log.i(TAG, "The engine is not ready")
      try { engine?.close() } catch (closeEx: Exception) {
        Log.w(TAG, "Engine.close() failed during init cleanup", closeEx)
      }
      System.gc()
      // By backend, because a phone without a usable GPU fails here before each load on the CPU.
      recordIncident(incidentKind, "Could not create the engine: $setup", failure)
      throw failure
    }
  } }

  private fun describe(config: EngineConfig): String {
    val file = File(config.modelPath)
    return "${file.name} (${file.length()} bytes), backend=${config.backend?.let { it::class.simpleName }}, vision=${config.visionBackend?.let { it::class.simpleName }}, " +
      "audio=${config.audioBackend?.let { it::class.simpleName }}, contextTokens=${config.maxNumTokens}"
  }

  @OptIn(ExperimentalApi::class)
  fun createConversation(
    engine: Engine,
    chatTemplate: String?,
    model: Model,
    requestConfig: Map<String, Any>?,
    systemInstruction: Contents?,
    tools: List<ToolProvider>,
    initialMessages: List<Message>,
    enableConversationConstrainedDecoding: Boolean,
    enableResponseFormat: Boolean,
  ): Conversation {
    val config = requestConfig ?: model.configValues
    val topK = config.configTopK() ?: DEFAULT_TOPK
    val topP = config.configTopP() ?: DEFAULT_TOPP
    val temperature = config.configTemperature() ?: DEFAULT_TEMPERATURE
    val seed = config.samplerSeedOrRandom()

    // The setting can be newer than the loaded engine.
    val accelerator = model.loadedAccelerator
      ?: model.getStringConfigValue(key = ConfigKeys.ACCELERATOR, defaultValue = Accelerator.GPU.label)
    return withConversationConstrainedDecoding(enableConversationConstrainedDecoding) {
      val isNpuBackend = accelerator == Accelerator.NPU.label || accelerator == Accelerator.TPU.label
      engine.createConversation(
        ConversationConfig(
          // Makes the runtime build a grammar engine over the whole vocabulary, which takes about
          // a second for each conversation. Only a request with a JSON schema needs it.
          enableResponseFormat = enableResponseFormat,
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
          chatTemplate = chatTemplate,
        )
      )
    }
  }

  internal fun createIdleConversation(engine: Engine): Conversation =
    withConversationConstrainedDecoding(false) {
      engine.createConversation(ConversationConfig(automaticToolCalling = false))
    }

  @OptIn(ExperimentalApi::class)
  private fun withConversationConstrainedDecoding(
    enabled: Boolean,
    create: () -> Conversation,
  ): Conversation = nativeFlagScope.run(
    capture = ::captureExperimentalFlags,
    restore = ::restoreExperimentalFlags,
  ) {
    ExperimentalFlags.enableConversationConstrainedDecoding = enabled
    create()
  }
}
