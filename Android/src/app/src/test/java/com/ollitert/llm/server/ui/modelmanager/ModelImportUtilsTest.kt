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

import com.ollitert.llm.server.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelImportUtilsTest {
  @Test
  fun modelNameNeedsMoreThanPeriods() {
    for (name in listOf(".", "..", "...")) {
      assertEquals(name, R.string.error_model_name_only_periods, modelNameError(name))
    }
    assertEquals(R.string.error_model_name_empty, modelNameError(" "))
    for (name in listOf("model", "gemma-3.1", ".model", "a..b")) assertNull(name, modelNameError(name))
  }
}
