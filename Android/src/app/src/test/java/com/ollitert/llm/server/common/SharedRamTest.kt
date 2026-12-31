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

import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.prefs.ConfigKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedRamTest {
  @Test
  fun totalsIncludeTheModelThatRunsAlready() {
    val ram = check(free = 400, appUses = 3_000, kept = 2_500, added = 700)
    assertEquals(SharedRam(available = 3_400, needed = 3_700), ram)
    assertFalse(ram.isEnough)
    assertTrue(check(free = 700, appUses = 3_000, kept = 2_500, added = 700).isEnough)
  }

  @Test
  fun aModelInGpuMemoryCountsAlthoughTheAppLooksSmall() {
    assertEquals(SharedRam(available = 2_900, needed = 3_200), check(free = 400, appUses = 300, kept = 2_500, added = 700))
  }

  @Test
  fun theReplacedModelMakesRoom() {
    assertTrue(check(free = 100, appUses = 3_000, kept = 2_000, freed = 700, added = 800).isEnough)
    assertFalse(check(free = 50, appUses = 3_000, kept = 2_000, freed = 700, added = 800).isEnough)
  }

  @Test
  fun anUnloadedModelNeedsItsRamAgain() {
    assertFalse(check(free = 3_000, appUses = 200, kept = 2_500, keptLoaded = 0, added = 800).isEnough)
    assertTrue(check(free = 3_300, appUses = 200, kept = 2_500, keptLoaded = 0, added = 800).isEnough)
    // The large measured use of the loaded model must not hide the model that is not loaded.
    assertFalse(check(free = 1_200, appUses = 6_500, kept = 6_500, keptLoaded = 5_000, added = 1_000).isEnough)
  }

  /** The same limits as the list of recommended phones: a 2.4 GB chat model needs an 8 GB phone. */
  @Test
  fun phoneMustHaveRoomForBothModels() {
    val gb = 1L shl 30
    fun isEnough(phoneGb: Int, chatBytes: Long, accelerator: Accelerator = Accelerator.CPU) =
      sharedRamOfPhone(phoneGb * gb, listOf(model(chatBytes), model(gb / 2, accelerator))).isEnough
    assertFalse(isEnough(6, gb * 12 / 5))
    assertTrue(isEnough(8, gb * 12 / 5))
    assertFalse("On the GPU, an embedding model needs much more than its file", isEnough(8, gb * 12 / 5, Accelerator.GPU))
    assertFalse(isEnough(8, gb * 9 / 2))
    assertTrue(isEnough(12, gb * 9 / 2))
  }

  /** One long text can take several GB, and then Android closes the server. */
  @Test
  fun longTextsNeedAPhoneWithMoreRam() {
    val gb = 1L shl 30
    fun recommendedGb(maxTokens: Int, accelerator: Accelerator) = model(gb / 2, accelerator, maxTokens).recommendedPhoneRamGb
    assertEquals(6, recommendedGb(1024, Accelerator.CPU))
    assertEquals(6, recommendedGb(2048, Accelerator.GPU))
    assertEquals(16, recommendedGb(8192, Accelerator.CPU))
    assertEquals(16, recommendedGb(8192, Accelerator.GPU))
    assertEquals("A chat model keeps the value of its list", 6, model(5 * gb).recommendedPhoneRamGb)
  }

  private fun model(fileBytes: Long, embeddingAccelerator: Accelerator? = null, maxTokens: Int = 1024) = Model(
    name = "model",
    minDeviceMemoryInGb = 6,
    capabilities = if (embeddingAccelerator == null) emptySet() else setOf(ModelCapability.EMBEDDING),
  ).also {
    it.totalBytes = fileBytes
    if (embeddingAccelerator != null) it.configValues = mapOf(ConfigKeys.ACCELERATOR.id to embeddingAccelerator.label, ConfigKeys.MAX_TOKENS.id to maxTokens)
  }

  private fun check(free: Long, appUses: Long, kept: Long, added: Long, freed: Long = 0, keptLoaded: Long = kept) =
    sharedRam(free = free, appUses = appUses, kept = kept, keptLoaded = keptLoaded, freed = freed, added = added)
}
