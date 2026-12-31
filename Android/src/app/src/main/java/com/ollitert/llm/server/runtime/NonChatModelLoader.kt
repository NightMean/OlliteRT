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
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.cleanUpLiteRtErrorMessage
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.data.prefs.LOG_ERROR_PREVIEW_LONG_CHARS
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.EngineCreationException
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.recordIncident
import com.ollitert.llm.server.runtime.speech.SpeechEngineFactory
import java.util.Locale

/**
 * Loads embedding and speech models. A chat model has [LiteRtEngineFactory].
 *
 * The log tags are not the tag of the chat engine: the filter of the system log uses that one to know
 * when the runtime has no prompt, and these engines can load while a chat model answers.
 */
internal object NonChatModelLoader {
  /**
   * Sets [Model.instance]. Returns the error text for the user, or an empty text.
   * Takes seconds, so not for the main thread.
   */
  fun load(context: Context, model: Model, onCpuFallback: () -> Unit = {}): String = when (model.type) {
    ModelType.EMBEDDING -> EmbeddingEngineFactory.load(context, model, onCpuFallback)
    ModelType.SPEECH_TO_TEXT -> SpeechEngineFactory.loadSpeechToText(context, model, onCpuFallback)
    ModelType.TEXT_TO_SPEECH -> SpeechEngineFactory.loadTextToSpeech(context, model, onCpuFallback)
    ModelType.CHAT -> error("A chat model needs a conversation")
  }

  fun refuse(tag: String, model: Model, error: String): String {
    Log.e(tag, "'${model.name}' cannot be loaded: $error")
    return error
  }

  /**
   * Calls [start] with the accelerator of the settings. If the GPU fails, calls it again with the CPU.
   *
   * @param name the engine in the log, such as "Embedding engine"
   * @param start returns an error text if the load is not possible, or null after a successful load
   */
  fun loadWithCpuFallback(
    context: Context,
    model: Model,
    tag: String,
    name: String,
    onCpuFallback: () -> Unit,
    start: (accelerator: String) -> String?,
  ): String {
    fun startAndLog(accelerator: String): String {
      start(accelerator)?.let { return it }
      model.loadedAccelerator = accelerator
      addEvent(model, "$name initialized on $accelerator", LogLevel.INFO)
      return ""
    }

    val accelerator = LiteRtEngineFactory.resolveAccelerator(context, model)
    val error = try {
      return startAndLog(accelerator)
    } catch (e: EngineCreationException) {
      Log.e(tag, "$name failed for '${model.name}' on $accelerator", e)
      e.message ?: context.getString(R.string.error_unknown)
    }
    if (accelerator == Accelerator.GPU.label && Accelerator.CPU in model.accelerators) {
      addEvent(model, "GPU init failed, retrying with CPU", LogLevel.WARNING, error)
      onCpuFallback()
      try {
        return startAndLog(Accelerator.CPU.label)
      } catch (e: EngineCreationException) {
        Log.e(tag, "CPU fallback also failed for '${model.name}'", e)
        addEvent(model, "CPU fallback failed", LogLevel.ERROR, e.message)
      }
    } else {
      addEvent(model, "$accelerator init failed", LogLevel.ERROR, error)
    }
    return cleanUpLiteRtErrorMessage(error)
  }

  /**
   * Opens an engine and tests it. Some GPUs load a model but fail at its first use, and nobody would
   * see that later.
   *
   * @param setup the file and the options in the diagnostic log
   * @param test throws if the engine does not work, and returns a detail for the log
   */
  fun <T : AutoCloseable> createEngine(
    tag: String,
    name: String,
    accelerator: String,
    setup: String,
    open: () -> T,
    test: (T) -> String,
  ): T = synchronized(LiteRtEngineFactory.engineLoadLock) {
    // Before the native calls, because they can end the app without an error.
    Log.noteWithState(tag, "Creating the $name: $setup")
    val startMs = SystemClock.elapsedRealtime()
    var engine: T? = null
    try {
      engine = open()
      val detail = test(engine)
      Log.noteWithState(tag, "The $name is ready after ${SystemClock.elapsedRealtime() - startMs} ms, $detail")
      engine
    } catch (failure: Throwable) {
      try {
        engine?.close()
      } catch (e: Exception) {
        Log.w(tag, "Could not close the $name after the failure", e)
      }
      System.gc()
      val error = if (failure is Exception) EngineCreationException(failure) else failure
      recordIncident(
        "load-${name.replace(' ', '-').lowercase(Locale.ROOT)}-$accelerator", "Could not create the $name: $setup", error,
      )
      throw error
    }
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
