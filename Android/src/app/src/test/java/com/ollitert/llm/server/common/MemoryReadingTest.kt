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

import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryReadingTest {
  /** The model list names the size on the box, but Android reports less. */
  @Test
  fun usableRamBelongsToTheSizeOnTheBox() {
    val gb = 1L shl 30
    fun soldGb(usableKb: Long) = soldRamBytes(usableKb * 1024) / gb
    assertEquals(12, soldGb(11_698_824))
    assertEquals(8, soldGb(7_600_000))
    assertEquals(6, soldGb(5_700_000))
    assertEquals(40, soldGb(40L * 1024 * 1024))
  }
}
