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
import com.ollitert.llm.server.common.SecondModelState
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.data.repository.RequestLogStore
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class SecondModelSlotTest {
  private val context = mockk<Context> {
    every { getString(any()) } returns "text"
    every { getString(any(), any()) } returns "text"
  }

  @After
  fun tearDown() {
    ServerMetrics.resetForTesting()
    RequestLogStore.resetForTesting()
  }

  /** With too little RAM, Android can close the app, and then the server stays off after an auto start. */
  @Test
  fun onlyAnAutoStartSkipsTheModelWhenRamIsLow() {
    assertEquals(true, isSkipped(isAutoStart = true, hasEnoughRam = false))
    assertEquals(false, isSkipped(isAutoStart = true, hasEnoughRam = true))
    // The user has already answered the question on the screen.
    assertEquals(false, isSkipped(isAutoStart = false, hasEnoughRam = false))
  }

  private fun isSkipped(isAutoStart: Boolean, hasEnoughRam: Boolean): Boolean {
    val slot = SecondModelSlot(context) { hasEnoughRam }
    slot.loadAfterMainModel("embedding", isAutoStart)
    slot.loadWaitingModel()
    return (ServerMetrics.secondModel.value as SecondModelState.Failed).isLowRam
  }
}
