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

package com.ollitert.llm.server.data.allowlist

import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.common.SOC
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.UnsupportedModelVariant
import com.ollitert.llm.server.data.model.modelStorageDirectoryName

/** True for a model that only runs on the NPU of the chips listed in its [AllowedModel.socToModelFiles]. */
internal val AllowedModel.isNpuOnly: Boolean
  get() = defaultConfig.accelerators?.let(::parseAccelerators) == listOf(Accelerator.NPU)

/** False for an NPU model without a file for this phone's chip. */
internal fun AllowedModel.isSupportedOnDevice(soc: String = SOC): Boolean =
  !isNpuOnly || socToModelFiles?.containsKey(soc) == true

/**
 * Returns this entry when the device has at least one usable accelerator for it, or null otherwise.
 * [AllowedModel.toModel] throws if the accelerator list is empty.
 */
internal fun AllowedModel.withUsableAccelerator(): AllowedModel? {
  val usable = acceleratorsOnDevice().isNotEmpty()
  if (!usable) Log.w("OlliteRT.Allowlist", "Skipping '$name': no usable accelerator in '${defaultConfig.accelerators}'")
  return if (usable) this else null
}

/**
 * Leaves out entries without a usable accelerator. [AllowedModel.toModel] fails for them, and one
 * such entry in a third-party list would otherwise hide the models of all sources.
 */
internal fun List<AllowedModel>.withUsableAccelerator(): List<AllowedModel> =
  mapNotNull { it.withUsableAccelerator() }

/**
 * Merges the model lists of several sources. The first source that lists a [AllowedModel.modelId] wins.
 *
 * A variant usually shares the `modelId` of its parent, so it is kept only next to a parent from the
 * same source. A variant without its parent is treated as a model of its own.
 */
internal class ModelListMerger {
  private val seenModelIds = mutableSetOf<String>()
  private val seenFolders = mutableSetOf<String>()

  /** Returns the models to keep from the next source. Variants directly follow their parent. */
  fun accept(models: List<AllowedModel>): List<AllowedModel> {
    val earlierModelIds = seenModelIds.toSet()
    val parentNames = models.filter { it.parentModelName.isNullOrEmpty() }.mapTo(mutableSetOf()) { it.name }
    val (variants, primaries) = models.partition { it.parentModelName in parentNames }
    val variantsByParent = variants.groupBy { it.parentModelName }
    // Model names identify API models and download folders, so a variant must not reuse one, also
    // not from an earlier source. Other models with equal names stay, labeled with their source.
    fun folder(model: AllowedModel) = modelStorageDirectoryName(model.name).lowercase()
    val folders = primaries.mapTo(seenFolders.toMutableSet(), ::folder)
    return primaries.filter { seenModelIds.add(it.modelId) }.flatMap { primary ->
      listOf(primary) + variantsByParent[primary.name].orEmpty().filter {
        it.modelId !in earlierModelIds && folders.add(folder(it))
      }
    }.also { accepted ->
      accepted.mapTo(seenModelIds) { it.modelId }
      accepted.mapTo(seenFolders, ::folder)
    }
  }
}

// Lists can come from third-party sources, so their size is not trusted.
private const val MAX_UNSUPPORTED_VARIANTS = 50

/** Lists the NPU files of [parent]'s variants that were compiled for other chips than this phone's. */
internal fun unsupportedVariantsOf(
  parent: AllowedModel,
  models: List<AllowedModel>,
  // Injectable for JVM tests, where Build.SOC_MODEL is unavailable.
  soc: String? = null,
): List<UnsupportedModelVariant> =
  models.asSequence().filter { it.parentModelName == parent.name && it.isNpuOnly }.flatMap { variant ->
    variant.socToModelFiles.orEmpty().asSequence().filter { it.key != (soc ?: SOC) }
      .map { (chip, file) -> UnsupportedModelVariant(chip, file.sizeInBytes ?: variant.sizeInBytes) }
  }.take(MAX_UNSUPPORTED_VARIANTS).toList()
