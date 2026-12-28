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

import org.junit.Assert.assertEquals
import org.junit.Test

class DescribeSettingsTest {
  /** People attach this text to public issues. */
  @Test
  fun showsOnlyTextsThatAreKnownToBeSafe() {
    val described = describeSettings(
      mapOf(
        KEY_BEARER_TOKEN to "secret",
        KEY_CUSTOM_BIND_ADDRESS to "192.0.2.1",
        "a_new_text_setting" to "secret",
        "system_prompt_Model" to "",
        "inference_config_Model" to """{"accelerator":"GPU","topk":40,"a_new_text":"secret"}""",
        "default_model_name" to "Model",
        "port" to 8001,
      ),
    )
    assertEquals(
      mapOf(
        KEY_BEARER_TOKEN to "set (6 characters)",
        KEY_CUSTOM_BIND_ADDRESS to "set (9 characters)",
        "a_new_text_setting" to "set (6 characters)",
        "system_prompt_Model" to "not set",
        "inference_config_Model" to "accelerator=GPU, topk=40, a_new_text=set (6 characters)",
        "default_model_name" to "Model",
        "port" to "8001",
      ),
      described,
    )
  }
}
