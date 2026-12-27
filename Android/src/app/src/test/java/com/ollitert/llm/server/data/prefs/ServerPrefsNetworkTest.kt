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

package com.ollitert.llm.server.data.prefs

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

class ServerPrefsNetworkTest {

  private fun saveAndCapturePort(port: Int): Int {
    val prefs: SharedPreferences = mockk(relaxed = true)
    val editor: SharedPreferences.Editor = mockk(relaxed = true)
    val savedSlot = slot<Int>()
    every { prefs.edit() } returns editor
    every { editor.putInt(KEY_PORT, capture(savedSlot)) } returns editor

    ServerPrefsNetwork.savePort(prefs, port)

    verify(exactly = 1) { editor.putInt(KEY_PORT, any()) }
    verify(exactly = 1) { editor.apply() }
    return savedSlot.captured
  }

  @Test
  fun savePortClampsPrivilegedPortsToMinValidPort() {
    assertEquals(MIN_VALID_PORT, saveAndCapturePort(0))
    assertEquals(MIN_VALID_PORT, saveAndCapturePort(80))
    assertEquals(MIN_VALID_PORT, saveAndCapturePort(MIN_VALID_PORT - 1))
  }

  @Test
  fun savePortClampsAboveMaxValidPort() {
    assertEquals(MAX_VALID_PORT, saveAndCapturePort(MAX_VALID_PORT + 1))
    assertEquals(MAX_VALID_PORT, saveAndCapturePort(100_000))
  }

  @Test
  fun savePortPreservesValidPorts() {
    assertEquals(MIN_VALID_PORT, saveAndCapturePort(MIN_VALID_PORT))
    assertEquals(8080, saveAndCapturePort(8080))
    assertEquals(MAX_VALID_PORT, saveAndCapturePort(MAX_VALID_PORT))
  }
}
