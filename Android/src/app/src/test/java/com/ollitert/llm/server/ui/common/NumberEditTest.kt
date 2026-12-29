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

package com.ollitert.llm.server.ui.common

import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.NumberSliderConfig
import com.ollitert.llm.server.data.prefs.ValueType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NumberEditTest {
  private val tokens = NumberSliderConfig(ConfigKeys.DECODE_TOKENS, 16f, 1024f, 256f, ValueType.INT)
  private val temperature = NumberSliderConfig(ConfigKeys.TEMPERATURE, 0f, 2f, 1f, ValueType.FLOAT)

  @Test
  fun deletingTheDigitsKeepsTheValueFromBeforeTheEdit() {
    val values = listOf("102", "10", "1", "").map { tokens.editNumber(it, valueBeforeEdit = 1024f).value }

    assertEquals(listOf(102f, 1024f, 1024f, 1024f), values)
  }

  @Test
  fun aNumberOutsideTheRangeIsReportedAndNotKept() {
    for (text in listOf("1", "-20", "99999999", "9".repeat(50))) {
      val edit = tokens.editNumber(text, valueBeforeEdit = 256f)
      assertTrue(text, edit.outOfRange)
      assertEquals(text, 256f, edit.value)
    }
    // As a float, this number would become the largest one that is allowed.
    val importedModel = NumberSliderConfig(ConfigKeys.MAX_TOKENS, 100f, 32000f, 4096f, ValueType.INT, allowAboveMax = true)
    assertTrue(importedModel.editNumber("16777217", valueBeforeEdit = 256f).outOfRange)
  }

  @Test
  fun textWithoutAWholeNumberIsNotAnError() {
    for (text in listOf("", "-", "1.024")) {
      val edit = tokens.editNumber(text, valueBeforeEdit = 256f)
      assertFalse(text, edit.outOfRange)
      assertEquals(text, 256f, edit.value)
    }
  }

  @Test
  fun aCommaIsADecimalSeparator() {
    assertEquals(0.7f, temperature.editNumber("0,7", valueBeforeEdit = 1f).value)
  }
}
