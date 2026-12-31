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

package com.ollitert.llm.server.common

import android.app.ActivityManager
import android.content.Context
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.DEFAULT_EMBEDDING_MAX_TOKENS
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.maxTokensInt

/** Android and other apps use the rest of the RAM. */
private const val MODELS_PERCENT_OF_PHONE_RAM = 55

/**
 * This part of the free RAM stays free. When a model takes the last of it and the swap is full,
 * Android also closes the server, although it runs in the foreground.
 */
private const val RESERVED_PERCENT_OF_PHONE_RAM = 10

/** An embedding model takes this from the GPU. It hardly depends on the size of the file. */
private const val EMBEDDING_GPU_BYTES = 3L shl 29

/** An embedding model compares each token of a text with each other token. The RAM for that stays in use. */
private const val EMBEDDING_BYTES_PER_TOKEN_PAIR = 128L

private const val BYTES_PER_GB = 1L shl 30

/** A lower Max Tokens value helps here, and a smaller model does not. */
internal val Model.needsRamForLongTexts: Boolean
  get() = isEmbedding && (recommendedPhoneRamGb ?: 0) > (minDeviceMemoryInGb ?: 0)

/** RAM for two models that run together, in bytes. [needed] is an estimate. */
data class SharedRam(val available: Long, val needed: Long) {
  val isEnough: Boolean get() = available >= needed
}

/** One of the two models is new. The other one stays, and [freed] is the model that the new one replaces. */
data class SharedRamRequest(val added: Model, val kept: Model, val freed: Model? = null)

/** An estimate from the file and the selected accelerator. */
internal fun estimateModelRam(model: Model): Long {
  val file = model.totalBytes
  val withBuffers = file + file / 4
  if (!model.isEmbedding) return withBuffers
  val maxTokens = (model.configValues.maxTokensInt()?.takeIf { it > 0 } ?: DEFAULT_EMBEDDING_MAX_TOKENS).toLong()
  val longestText = maxTokens * maxTokens * EMBEDDING_BYTES_PER_TOKEN_PAIR
  return when (model.getStringConfigValue(ConfigKeys.ACCELERATOR)) {
    Accelerator.CPU.label -> file + longestText
    Accelerator.GPU.label -> withBuffers + maxOf(EMBEDDING_GPU_BYTES, longestText)
    else -> withBuffers
  }
}

/** How much RAM a phone should have for this model alone. The model list does not know the settings of an embedding model. */
internal val Model.recommendedPhoneRamGb: Int?
  get() {
    if (!isEmbedding) return minDeviceMemoryInGb
    val phoneBytes = estimateModelRam(this) / MODELS_PERCENT_OF_PHONE_RAM * 100
    return maxOf(minDeviceMemoryInGb ?: 0, ((phoneBytes + BYTES_PER_GB - 1) / BYTES_PER_GB).toInt())
  }

/**
 * Both sums include the RAM that the app uses now, so the user can compare them with the size of
 * both models. They differ by the free RAM and the RAM of the added model.
 *
 * @param appUses The measured use. It can miss a model that is in the memory of the GPU, so the
 *   estimate of the loaded models is its minimum.
 * @param kept The estimate of the model that stays. If it is not loaded now, it will need its RAM
 *   later, so this RAM is not free.
 */
internal fun sharedRam(free: Long, appUses: Long, kept: Long, isKeptLoaded: Boolean, freed: Long, added: Long): SharedRam {
  val used = maxOf(appUses, freed + if (isKeptLoaded) kept else 0)
  return SharedRam(available = free + used, needed = maxOf(used - freed, kept) + added)
}

/** For two models that do not run now, so the free RAM of this moment does not help. */
internal fun sharedRamOfPhone(phoneRam: Long, first: Model, second: Model) = SharedRam(
  available = phoneRam / 100 * MODELS_PERCENT_OF_PHONE_RAM,
  needed = estimateModelRam(first) + estimateModelRam(second),
)

/** Null if Android does not tell it. Reads files in /proc, so do not call it on the main thread. */
internal fun readSharedRam(context: Context, request: SharedRamRequest): SharedRam? {
  val free = readFreeRam(context) ?: return null
  // Keep Alive unloads a model until the next request.
  val isMainMissing = ServerMetrics.isIdleUnloaded.value || ServerMetrics.status.value == ServerStatus.LOADING
  val missingMain = ServerMetrics.activeModelName.value.takeIf { isMainMissing }
  val idleSecond = (ServerMetrics.secondaryModel.value as? SecondaryModelState.Running)?.takeIf { it.isIdleUnloaded }?.modelName
  fun isLoaded(model: Model) = !model.name.equals(missingMain, ignoreCase = true) && model.name != idleSecond
  return sharedRam(
    free = free,
    appUses = MemoryReading.read(context).appTotalPssBytes,
    kept = estimateModelRam(request.kept),
    isKeptLoaded = isLoaded(request.kept),
    freed = request.freed?.takeIf(::isLoaded)?.let(::estimateModelRam) ?: 0,
    added = estimateModelRam(request.added),
  )
}

/** The RAM that models can use before Android closes apps, or null if Android does not tell it. */
internal fun readFreeRam(context: Context): Long? =
  readDeviceMemory(context)?.let { (it.availMem - it.threshold - it.totalMem / 100 * RESERVED_PERCENT_OF_PHONE_RAM).coerceAtLeast(0) }

internal fun readPhoneRam(context: Context): Long? = readDeviceMemory(context)?.totalRamBytes

private fun readDeviceMemory(context: Context): ActivityManager.MemoryInfo? {
  val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
  return ActivityManager.MemoryInfo().also(manager::getMemoryInfo).takeIf { it.totalMem > 0 }
}
