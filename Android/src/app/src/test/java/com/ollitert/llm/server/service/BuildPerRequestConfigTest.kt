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

import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.MAX_TEMPERATURE
import com.ollitert.llm.server.data.prefs.MAX_TOPK
import com.ollitert.llm.server.data.prefs.MAX_TOPP
import com.ollitert.llm.server.data.prefs.MIN_TEMPERATURE
import com.ollitert.llm.server.data.prefs.MIN_TOPK
import com.ollitert.llm.server.data.prefs.MIN_TOPP
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.SAMPLER_SEED_CONFIG_KEY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BuildPerRequestConfigTest {

  private fun model(configValues: Map<String, Any> = emptyMap()): Model =
    Model(name = "test").also { it.configValues = configValues }

  // ── Null passthrough ──────────────────────────────────────────────────────

  @Test
  fun returnsNullWhenAllParamsNull() {
    assertNull(buildPerRequestConfig(model()))
  }

  @Test
  fun seedOnlyCreatesConfigSnapshot() {
    val result = buildPerRequestConfig(model(), seed = 1234)!!
    assertEquals(1234, result[SAMPLER_SEED_CONFIG_KEY])
  }

  // ── Temperature clamping ──────────────────────────────────────────────────

  @Test
  fun temperatureInRangePassesThrough() {
    val result = buildPerRequestConfig(model(), temperature = 1.0)!!
    assertEquals(1.0f, result[ConfigKeys.TEMPERATURE.id])
  }

  @Test
  fun temperatureBelowMinClampedToMin() {
    val result = buildPerRequestConfig(model(), temperature = -5.0)!!
    assertEquals(MIN_TEMPERATURE, result[ConfigKeys.TEMPERATURE.id])
  }

  @Test
  fun temperatureAboveMaxClampedToMax() {
    val result = buildPerRequestConfig(model(), temperature = 999.0)!!
    assertEquals(MAX_TEMPERATURE, result[ConfigKeys.TEMPERATURE.id])
  }

  // ── TopP clamping ─────────────────────────────────────────────────────────

  @Test
  fun topPInRangePassesThrough() {
    val result = buildPerRequestConfig(model(), topP = 0.5)!!
    assertEquals(0.5f, result[ConfigKeys.TOPP.id])
  }

  @Test
  fun topPBelowMinClampedToMin() {
    val result = buildPerRequestConfig(model(), topP = -1.0)!!
    assertEquals(MIN_TOPP, result[ConfigKeys.TOPP.id])
  }

  @Test
  fun topPAboveMaxClampedToMax() {
    val result = buildPerRequestConfig(model(), topP = 5.0)!!
    assertEquals(MAX_TOPP, result[ConfigKeys.TOPP.id])
  }

  // ── TopK clamping ─────────────────────────────────────────────────────────

  @Test
  fun topKInRangePassesThrough() {
    val result = buildPerRequestConfig(model(), topK = 40)!!
    assertEquals(40, result[ConfigKeys.TOPK.id])
  }

  @Test
  fun topKBelowMinClampedToMin() {
    val result = buildPerRequestConfig(model(), topK = -1)!!
    assertEquals(MIN_TOPK, result[ConfigKeys.TOPK.id])
  }

  @Test
  fun topKAboveMaxClampedToMax() {
    val result = buildPerRequestConfig(model(), topK = 999999)!!
    assertEquals(MAX_TOPK, result[ConfigKeys.TOPK.id])
  }

  // ── Boundary values ───────────────────────────────────────────────────────

  @Test
  fun temperatureAtExactBoundariesPassesThrough() {
    val resultMin = buildPerRequestConfig(model(), temperature = MIN_TEMPERATURE.toDouble())!!
    assertEquals(MIN_TEMPERATURE, resultMin[ConfigKeys.TEMPERATURE.id])
    val resultMax = buildPerRequestConfig(model(), temperature = MAX_TEMPERATURE.toDouble())!!
    assertEquals(MAX_TEMPERATURE, resultMax[ConfigKeys.TEMPERATURE.id])
  }

  @Test
  fun topKAtExactBoundariesPassesThrough() {
    val resultMin = buildPerRequestConfig(model(), topK = MIN_TOPK)!!
    assertEquals(MIN_TOPK, resultMin[ConfigKeys.TOPK.id])
    val resultMax = buildPerRequestConfig(model(), topK = MAX_TOPK)!!
    assertEquals(MAX_TOPK, resultMax[ConfigKeys.TOPK.id])
  }

  // ── Existing config values preserved ──────────────────────────────────────

  @Test
  fun existingConfigValuesPreservedWhenOverridingOneParam() {
    val existing = mapOf(
      ConfigKeys.TEMPERATURE.id to 0.5f,
      ConfigKeys.TOPK.id to 30,
    )
    val result = buildPerRequestConfig(model(existing), topP = 0.9)!!
    assertEquals(0.5f, result[ConfigKeys.TEMPERATURE.id])
    assertEquals(30, result[ConfigKeys.TOPK.id])
    assertEquals(0.9f, result[ConfigKeys.TOPP.id])
  }

  @Test
  fun seedPreservesExistingSamplerValues() {
    val existing = mapOf(
      ConfigKeys.TEMPERATURE.id to 0.5f,
      ConfigKeys.TOPK.id to 30,
      ConfigKeys.TOPP.id to 0.8f,
    )
    val result = buildPerRequestConfig(model(existing), seed = 42)!!
    assertEquals(0.5f, result[ConfigKeys.TEMPERATURE.id])
    assertEquals(30, result[ConfigKeys.TOPK.id])
    assertEquals(0.8f, result[ConfigKeys.TOPP.id])
    assertEquals(42, result[SAMPLER_SEED_CONFIG_KEY])
  }
}
