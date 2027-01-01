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

package com.ollitert.llm.server.service

import android.content.Context
import com.ollitert.llm.server.common.estimateModelRam
import com.ollitert.llm.server.common.idleModelNames
import com.ollitert.llm.server.common.readFreeRam
import com.ollitert.llm.server.data.allowlist.ModelFactory
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.storage.ModelDownloadLocks
import com.ollitert.llm.server.runtime.NonChatModelLoader
import com.ollitert.llm.server.runtime.ServerLlmModelHelper
import com.ollitert.llm.server.runtime.npu.NpuRuntime
import com.ollitert.llm.server.runtime.npu.usesNpu
import com.ollitert.llm.server.service.inference.ModelLifecycle
import java.io.File
import java.io.IOException

/** Connects [SecondaryModelSlot] with the model list, the settings, and the LiteRT-LM runtime. */
internal class LiteRtSecondaryModelRuntime(
  private val context: Context,
  private val modelLifecycle: ModelLifecycle,
  private val isLowRamAllowed: (modelName: String) -> Boolean,
) : SecondaryModelRuntime {
  override suspend fun awaitFile(modelName: String) = ModelDownloadLocks.withInstalledModel(modelName) {}

  override suspend fun find(modelName: String, lastUsed: Model?): Model? {
    val listed = modelLifecycle.pickModelByName(modelName)
    if (lastUsed != null) {
      return listed?.takeIf(::hasFile) ?: lastUsed.takeIf(::hasFile)?.also(::refreshSettings)
    }
    // The slot already shows that it uses the model. The lock waits for a removal that started earlier.
    return listed?.takeIf { ModelDownloadLocks.withInstalledModel(it.name) { hasFile(it) } }
  }

  private fun hasFile(model: Model) = File(model.getPath(context)).exists()

  /** The RAM of the loaded models is not free any more. The idle ones need theirs again at their next request. */
  override fun hasEnoughRam(model: Model): Boolean {
    if (isLowRamAllowed(model.name)) return true
    // Without this value, the load itself shows the problem.
    val free = readFreeRam(context) ?: return true
    val idleModels = (idleModelNames() - model.name).mapNotNull(modelLifecycle::pickModelByName)
    return free >= estimateModelRam(model) + idleModels.sumOf(::estimateModelRam)
  }

  override fun load(model: Model, isCancelled: () -> Boolean): String {
    try {
      // The engine also asks for the libraries, but a stop cannot end a download there.
      if (model.usesNpu) NpuRuntime.libraryDir(context, isCancelled = isCancelled)
    } catch (e: IOException) {
      return e.message.orEmpty().ifEmpty { e.javaClass.simpleName }
    }
    if (isCancelled()) return ""
    val error = NonChatModelLoader.load(context, model)
    if (error.isEmpty()) modelLifecycle.retireOlderVersionsAfterLoad(model)
    return error
  }

  override fun refreshSettings(model: Model) = ModelFactory.restoreInferenceConfig(context, model)

  override fun unload(model: Model) = ServerLlmModelHelper.safeCleanup(model)

  override fun keepAliveMinutes(): Int? =
    ServerPrefs.getKeepAliveMinutes(context).takeIf { it > 0 && ServerPrefs.isKeepAliveEnabled(context) }
}
