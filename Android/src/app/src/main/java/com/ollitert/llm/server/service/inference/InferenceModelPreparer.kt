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

package com.ollitert.llm.server.service.inference

import android.content.Context
import com.ollitert.llm.server.diagnostics.Log
import com.google.ai.edge.litertlm.Contents
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.runtime.LiteRtEngineFactory
import com.ollitert.llm.server.runtime.ServerLlmModelHelper

internal data class ConversationPreparation(
  val incrementalUserText: String?,
  val cacheGeneration: Long?,
  val systemInstruction: Contents? = null,
  /** The settings that the cache compares. Null uses the ones of the request or the model. */
  val samplerConfig: Map<String, Any>? = null,
  /** What the client sends for the chat template of the model. */
  val templateValues: Map<String, Any> = emptyMap(),
)

/**
 * Handles model re-initialization and conversation preparation for vision, audio,
 * and multimodal inference requests.
 */
internal object InferenceModelPreparer {
  private const val TAG = "OlliteRT.Inference"

  /**
   * Re-initialize the model if needed (null instance or missing vision support).
   * Must be called inside synchronized(inferenceLock). Returns an error message on failure, or null on success.
   */
  fun reinitIfNeeded(
    context: Context,
    model: Model,
    supportImage: Boolean,
    supportAudio: Boolean,
    buildSystemInstruction: (modelName: String) -> Contents?,
  ): String? {
    val needsReinit = model.instance == null ||
      (supportImage && !model.initializedWithVision)
    if (!needsReinit) return null

    if (model.instance != null) {
      // Checked before the working engine is closed, so that text requests still work afterwards.
      LiteRtEngineFactory.storageErrorForReload(context, model)?.let {
        Log.e(TAG, "'${model.name}' cannot be loaded again: $it")
        return it
      }
      Log.i(TAG, "Re-initializing model for vision/audio support")
      ServerLlmModelHelper.safeCleanup(model)
    }
    var err = ""
    ServerLlmModelHelper.initialize(
      context = context,
      model = model,
      supportImage = supportImage,
      supportAudio = supportAudio,
      onDone = { err = it },
      systemInstruction = buildSystemInstruction(model.prefsKey),
    )
    if (err.isNotEmpty()) {
      model.instance = null
      return err
    }
    // Only a server stop or reload interrupts this thread. Its cleanup can be over already,
    // and then nothing else would close the new engine.
    if (Thread.currentThread().isInterrupted) {
      ServerLlmModelHelper.safeCleanup(model)
      return "server stopped"
    }
    model.initializedWithVision = supportImage
    ServerMetrics.setActiveAccelerator(model.loadedAccelerator)
    return null
  }
}
