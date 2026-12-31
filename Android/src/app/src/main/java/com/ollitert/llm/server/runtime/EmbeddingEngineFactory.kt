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
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.ollitert.llm.server.common.AppStateException
import com.ollitert.llm.server.common.EmbeddingSettings
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.nonChatSettings
import com.ollitert.llm.server.data.storage.runtimeCachePrefix
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.runtime.npu.NpuRuntime
import com.ollitert.llm.server.runtime.npu.usesNpu
import java.io.File
import java.io.IOException

/** Loads embedding models. */
internal object EmbeddingEngineFactory {
  private const val TAG = "OlliteRT.EmbeddingEngine"
  private const val TEST_TEXT = "test"

  /** Tells the runtime not to write a cache. */
  private const val NO_CACHE = ":nocache"

  /** See [NonChatModelLoader.load]. */
  fun load(context: Context, model: Model, onCpuFallback: () -> Unit): String {
    LiteRtEngineFactory.validateModelFile(context, model)?.let { return NonChatModelLoader.refuse(TAG, model, it) }
    val npuLibraryDir = if (!model.usesNpu) "" else try {
      NpuRuntime.libraryDir(context)
    } catch (e: IOException) {
      Log.e(TAG, "'${model.name}' cannot be loaded without the NPU libraries", e)
      return e.message.orEmpty()
    }

    val modelFile = File(model.getPath(context = context))
    val maxTokens = (model.nonChatSettings as? EmbeddingSettings)?.maxTokens
    val cacheDir = prepareCacheDir(modelFile, LiteRtEngineFactory.cacheDirFor(context, modelFile.path), maxTokens)
    return NonChatModelLoader.loadWithCpuFallback(context, model, TAG, "Embedding engine", onCpuFallback) { accelerator ->
      val backend = LiteRtEngineFactory.backendFor(accelerator, npuLibraryDir)
      CpuWeightCache.storageError(context, backend, modelFile, cacheDir, hasMediaParts = false)
        ?.let { return@loadWithCpuFallback NonChatModelLoader.refuse(TAG, model, it) }
      // Without the backends for images and audio, the runtime does not load these parts.
      val config = EmbeddingEngineConfig(
        modelPath = modelFile.path,
        backend = backend,
        cacheDir = cacheDir?.path ?: NO_CACHE,
        maxInputLength = maxTokens,
      )
      model.instance = createInstance(config, modelFile, accelerator)
      model.loadedContextTokens = maxTokens
      null
    }
  }

  private fun createInstance(config: EmbeddingEngineConfig, modelFile: File, accelerator: String): EmbeddingModelInstance {
    var vectorSize = 0
    val embedder = NonChatModelLoader.createEngine(
      TAG, "embedding engine", accelerator,
      setup = "${modelFile.name} (${modelFile.length()} bytes), accelerator=$accelerator, maxTokens=${config.maxInputLength}",
      open = { LiteRtTextEmbedder(EmbeddingEngine(config)) },
      test = { embedder ->
        embedder.initialize()
        // A wrong vector looks like a correct one, but some GPUs return only zeros.
        val vector = embedder.embed(TEST_TEXT, vectorSize = null)
        if (!isUsable(vector)) throw AppStateException("The test text gives no usable vector on $accelerator")
        vectorSize = vector.size
        "vector size $vectorSize"
      },
    )
    return EmbeddingModelInstance(embedder, vectorSize)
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
}
