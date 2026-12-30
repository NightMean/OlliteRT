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

import com.ollitert.llm.server.data.model.EmbeddingSizes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EmbeddingFormTest {
  private val onlyFullVector = EmbeddingSizes(maxTokens = listOf(256, 512), vectorSizes = listOf(2048))

  @Test
  fun addedVectorSizesMustBeUsable() {
    for ((text, expected) in listOf(
      "" to listOf(2048),
      "1024, 256,,512 256" to listOf(256, 512, 1024, 2048),
      // Not a list of 1 and 24.
      "1,024" to null,
      "4096" to null,
      "abc" to null,
      "99999999999" to null,
    )) {
      assertEquals(text, expected, EmbeddingForm(moreVectorSizes = text).sizes(onlyFullVector)?.vectorSizes)
    }
    assertNull(EmbeddingForm(moreVectorSizes = "abc").toConfig(onlyFullVector, listOf("CPU")))
  }

  @Test
  fun savedDefaultsOpenAgainWithTheAddedSizes() {
    val form = EmbeddingForm(maxTokens = 256, vectorSize = 512, moreVectorSizes = "512, 1024")
    val config = form.toConfig(onlyFullVector, listOf("CPU"))!!

    assertEquals(form, EmbeddingForm.of(config, onlyFullVector))
    // The selected size is gone after the user removes it from the list.
    assertEquals(2048, form.copy(moreVectorSizes = "1024").toConfig(onlyFullVector, listOf("CPU"))!!.defaultVectorSize)
  }
}
