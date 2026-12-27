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
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelGroupsTest {
  private val parent = Model(name = "Gemma", sourceRepositoryId = "official")
  private val npu = Model(name = "Gemma-NPU", parentModelName = "Gemma", sourceRepositoryId = "official")

  private fun names(groups: List<ModelGroup>) = groups.map { group -> group.variants.map { it.name } }

  @Test
  fun variantsJoinOnlyAParentFromTheirOwnSource() {
    val otherSource = npu.copy(name = "Other-NPU", sourceRepositoryId = "community")
    // A downloaded variant can outlive its parent, for example when its source is disabled.
    val orphan = npu.copy(name = "Orphan-NPU", parentModelName = "Gone")
    assertEquals(
      listOf(listOf("Gemma", "Gemma-NPU"), listOf("Other-NPU"), listOf("Orphan-NPU")),
      names(groupModelVariants(listOf(npu, parent, otherSource, orphan))),
    )
  }

  @Test
  fun searchFindsTheCardByTheNameOfAVariant() {
    val groups = groupModelVariants(listOf(parent, npu, Model(name = "Qwen")))
    val found = filterAndSortModels(
      models = groups,
      searchQuery = "gemma-npu",
      sectionName = { "" },
      matchesFilter = { true },
      activeCapabilities = emptySet(),
      activeSort = ModelSort.DEFAULT,
      sortAscending = true,
    )
    assertEquals(listOf(listOf("Gemma", "Gemma-NPU")), names(found))
  }

  @Test
  fun downloadedRefusedModelStaysGroupedWhileUndownloadedRefusedStaysSeparate() {
    val downloadedParent = parent.copy(downloadRefused = true)
    val downloadedVariant = npu.copy(downloadRefused = true)
    val undownloadedRefusedVariant = npu.copy(name = "Gemma-Refused", downloadRefused = true)

    val groups = groupModelVariants(
      models = listOf(downloadedParent, downloadedVariant, undownloadedRefusedVariant),
      isDownloaded = { it.name != "Gemma-Refused" },
    )

    assertEquals(
      listOf(listOf("Gemma", "Gemma-NPU"), listOf("Gemma-Refused")),
      names(groups),
    )
  }
}
