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

package com.ollitert.llm.server.ui.modelmanager

import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.ModelDownloadStatus
import com.ollitert.llm.server.data.model.ModelDownloadStatusType
import com.ollitert.llm.server.data.model.llmSupportsNpu

/** One card on the Models screen: a model and its variants. [variants] starts with [primary]. */
internal data class ModelGroup(val variants: List<Model>) {
  val primary: Model get() = variants.first()

  /** The capabilities of [primary], and NPU when one of the variants can use it on this phone. */
  val capabilities: Set<ModelCapability>
    get() = if (variants.any { it.llmSupportsNpu }) primary.capabilities + ModelCapability.NPU else primary.capabilities

  /** A variant can have its own star from a time when it was listed without its parent. */
  fun isFavorite(favorites: Set<String>): Boolean = variants.any { it.name in favorites }
}

/**
 * Puts each variant in the group of its parent from the same source. Other models stay on their own,
 * also those that cannot be used, because only their own card can show the reason.
 */
internal fun groupModelVariants(
  models: List<Model>,
  isDownloaded: (Model) -> Boolean = { false },
): List<ModelGroup> {
  fun key(model: Model, name: String) = model.sourceRepositoryId to name
  // An already-downloaded model remains usable even if its remote download link is now refused.
  fun canBeUsed(model: Model) =
    model.incompatibilityReason == null && (!model.downloadRefused || isDownloaded(model))
  val parents = models.filter { it.parentModelName.isEmpty() && canBeUsed(it) }
    .mapTo(mutableSetOf()) { key(it, it.name) }
  val (variants, primaries) = models.partition {
    canBeUsed(it) && it.parentModelName.isNotEmpty() && key(it, it.parentModelName) in parents
  }
  val variantsByParent = variants.groupBy { key(it, it.parentModelName) }
  return primaries.map { ModelGroup(listOf(it) + variantsByParent[key(it, it.name)].orEmpty()) }
}

/** The download picker offers a variant until its download starts. From then on it has its own row. */
internal fun isOfferedForDownload(status: ModelDownloadStatus?): Boolean =
  status == null || status.status == ModelDownloadStatusType.NOT_DOWNLOADED
