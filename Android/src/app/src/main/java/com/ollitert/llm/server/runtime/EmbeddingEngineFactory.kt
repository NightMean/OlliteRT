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

package com.ollitert.llm.server.runtime

import android.content.Context
import android.os.SystemClock
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.AppStateException
import com.ollitert.llm.server.common.cleanUpLiteRtErrorMessage
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.embeddingSettings
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_LONG_CHARS
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.storage.runtimeCachePrefix
import com.ollitert.llm.server.diagnostics.EngineCreationException
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.recordIncident
import com.ollitert.llm.server.runtime.npu.NpuRuntime
import com.ollitert.llm.server.runtime.npu.usesNpu
import java.io.File
import java.io.IOException

/** Loads embedding models. A chat model has [LiteRtEngineFactory]. */
internal object EmbeddingEngineFactory {
  // Not the tag of the chat engine: the filter of the system log uses that one to know when the
  // runtime has no prompt, and this engine can load while a chat model answers.
  private const val TAG = "OlliteRT.EmbeddingEngine"
  private const val TEST_TEXT = "test"

  /** Tells the runtime not to write a cache. */
  private const val NO_CACHE = ":nocache"

  /**
   * Sets [Model.instance]. Returns the error text for the user, or an empty text.
   * Takes seconds, so not for the main thread.
   */
  fun load(context: Context, model: Model, onCpuFallback: () -> Unit = {}): String {
    fun refuse(error: String): String {
      Log.e(TAG, "'${model.name}' cannot be loaded: $error")
      return error
    }
    LiteRtEngineFactory.validateModelFile(context, model)?.let { return refuse(it) }
    val npuLibraryDir = if (!model.usesNpu) "" else try {
      NpuRuntime.libraryDir(context)
    } catch (e: IOException) {
      Log.e(TAG, "'${model.name}' cannot be loaded without the NPU libraries", e)
      return e.message.orEmpty()
    }

    val modelFile = File(model.getPath(context = context))
    val maxTokens = model.embeddingSettings?.maxTokens
    val cacheDir = prepareCacheDir(modelFile, LiteRtEngineFactory.cacheDirFor(context, modelFile.path), maxTokens)
    fun start(accelerator: String): String? {
      val backend = LiteRtEngineFactory.backendFor(accelerator, npuLibraryDir)
      CpuWeightCache.storageError(context, backend, modelFile, cacheDir, hasMediaParts = false)?.let { return refuse(it) }
      // Without the backends for images and audio, the runtime does not load these parts.
      val config = EmbeddingEngineConfig(
        modelPath = modelFile.path,
        backend = backend,
        cacheDir = cacheDir?.path ?: NO_CACHE,
        maxInputLength = maxTokens,
      )
      model.instance = createInstance(config, modelFile)
      model.loadedContextTokens = maxTokens
      model.loadedAccelerator = accelerator
      addEvent(model, "Embedding engine initialized on $accelerator", LogLevel.INFO)
      return null
    }

    val accelerator = LiteRtEngineFactory.resolveAccelerator(context, model)
    val error = try {
      return start(accelerator).orEmpty()
    } catch (e: EngineCreationException) {
      Log.e(TAG, "Embedding engine failed for '${model.name}' on $accelerator", e)
      e.message ?: context.getString(R.string.error_unknown)
    }
    if (accelerator == Accelerator.GPU.label && Accelerator.CPU in model.accelerators) {
      addEvent(model, "GPU init failed, retrying with CPU", LogLevel.WARNING, error)
      onCpuFallback()
      try {
        return start(Accelerator.CPU.label).orEmpty()
      } catch (e: EngineCreationException) {
        Log.e(TAG, "CPU fallback also failed for '${model.name}'", e)
        addEvent(model, "CPU fallback failed", LogLevel.ERROR, e.message)
      }
    } else {
      addEvent(model, "$accelerator init failed", LogLevel.ERROR, error)
    }
    return cleanUpLiteRtErrorMessage(error)
  }

  private fun createInstance(config: EmbeddingEngineConfig, modelFile: File): EmbeddingModelInstance =
    synchronized(LiteRtEngineFactory.engineLoadLock) {
      val backendName = config.backend?.let { it::class.simpleName }
      val setup = "${modelFile.name} (${modelFile.length()} bytes), backend=$backendName, maxTokens=${config.maxInputLength}"
      // Before the native calls, because they can end the app without an error.
      Log.noteWithState(TAG, "Creating the embedding engine: $setup")
      val startMs = SystemClock.elapsedRealtime()
      val embedder = LiteRtTextEmbedder(EmbeddingEngine(config))
      try {
        embedder.initialize()
        // Some GPUs load the model but fail at the first text or return only zeros. Nobody would
        // see that later, because a wrong vector looks like a correct one.
        val vector = embedder.embed(TEST_TEXT, vectorSize = null)
        if (!isUsable(vector)) throw AppStateException("The test text gives no usable vector on $backendName")
        Log.noteWithState(TAG, "Embedding engine ready after ${SystemClock.elapsedRealtime() - startMs} ms, vector size ${vector.size}")
        EmbeddingModelInstance(embedder, vector.size)
      } catch (failure: Throwable) {
        try {
          embedder.close()
        } catch (e: Exception) {
          Log.w(TAG, "Could not close the embedding engine after the failure", e)
        }
        System.gc()
        val error = if (failure is Exception) EngineCreationException(failure) else failure
        recordIncident("load-embedding-$backendName", "Could not create the embedding engine: $setup", error)
        throw error
      }
    }

  internal fun isUsable(vector: FloatArray): Boolean = vector.any { it != 0f } && vector.all { it.isFinite() }

  /**
   * The runtime does not write the input size into the names of its caches. A cache of another size
   * would look valid, so each size has its own directory. Only the last one stays, because a cache
   * can be as large as the model.
   */
  internal fun prepareCacheDir(modelFile: File, otherDir: File?, maxTokens: Int?): File? {
    val parent = otherDir ?: modelFile.parentFile ?: return null
    val prefix = "${runtimeCachePrefix(modelFile)}.embedding_"
    val directory = File(parent, prefix + (maxTokens ?: "default"))
    parent.listFiles { file -> file.name.startsWith(prefix) && file.name != directory.name }?.forEach {
      if (!it.deleteRecursively()) Log.w(TAG, "Could not delete the cache of another input size")
    }
    if (directory.isDirectory || directory.mkdirs()) return directory
    Log.w(TAG, "Could not create the cache directory. The model loads without a cache")
    return null
  }

  private fun addEvent(model: Model, message: String, level: LogLevel, error: String? = null) =
    RequestLogStore.addEvent(
      message,
      unsafeDetails = error?.take(LOG_ERROR_PREVIEW_LONG_CHARS),
      level = level,
      modelName = model.name,
      category = EventCategory.MODEL,
    )
}
