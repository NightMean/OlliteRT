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

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalApi::class)
class NativeFlagScopeTest {
  private fun npuFlags() = listOf(
    ExperimentalFlags.enableNeonForNpuGreedySampling,
    ExperimentalFlags.useHwMaskingForNpu,
    ExperimentalFlags.useHwCacheUpdateForNpu,
    ExperimentalFlags.useHwPleForNpu,
  )

  private fun setNpuFlags(flags: List<Boolean?>) {
    ExperimentalFlags.enableNeonForNpuGreedySampling = flags[0]
    ExperimentalFlags.useHwMaskingForNpu = flags[1]
    ExperimentalFlags.useHwCacheUpdateForNpu = flags[2]
    ExperimentalFlags.useHwPleForNpu = flags[3]
  }

  @Test
  fun npuFastPathsApplyOnlyWhileNpuWorkRuns() {
    val original = npuFlags()
    try {
      // Move one distinct value through each position so that swapped fields cannot go unnoticed.
      for (position in 0..3) {
        val before = List(4) { if (it == position) false else null }
        setNpuFlags(before)

        val duringNpu = LiteRtEngineFactory.withNativeFlagScope(Backend.NPU()) { npuFlags() }
        assertEquals(List(4) { true }, duringNpu)
        assertEquals(before, npuFlags())

        val duringGpu = LiteRtEngineFactory.withNativeFlagScope(Backend.GPU()) { npuFlags() }
        assertEquals(before, duringGpu)
      }
    } finally {
      setNpuFlags(original)
    }
  }
}
