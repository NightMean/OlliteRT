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

package com.ollitert.llm.server.floatingmonitor

import android.os.PowerManager
import com.ollitert.llm.server.common.ModelLoadPhase
import com.ollitert.llm.server.data.prefs.THERMAL_LIMIT
import com.ollitert.llm.server.service.thermal.ThermalReadings
import com.ollitert.llm.server.service.thermal.evaluateThermalState
import com.ollitert.llm.server.ui.common.StatusPillState
import com.ollitert.llm.server.ui.common.statusPillState
import com.ollitert.llm.server.common.EmbeddingMetrics
import com.ollitert.llm.server.common.EmbeddingSettings
import com.ollitert.llm.server.common.FloatingInferenceSettings
import com.ollitert.llm.server.common.FloatingMonitorBounds
import com.ollitert.llm.server.common.FloatingMonitorPlacement
import com.ollitert.llm.server.common.FloatingMonitorRest
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.SecondaryModels
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.SpeechMetrics
import com.ollitert.llm.server.common.SpeechSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingMonitorStateTest {

  @Test fun `formats compact uptime at unit boundaries`() {
    val startedAt = 1_000L
    assertEquals("0s", formatCompactUptime(startedAt, startedAt))
    assertEquals("59s", formatCompactUptime(startedAt, startedAt + 59_000L))
    assertEquals("1m", formatCompactUptime(startedAt, startedAt + 60_000L))
    assertEquals("1h", formatCompactUptime(startedAt, startedAt + 3_600_000L))
    assertEquals("1d", formatCompactUptime(startedAt, startedAt + 86_400_000L))
    assertEquals("—", formatCompactUptime(0L, 10_000L))
  }

  @Test fun `visibility requires background permission enabled and active server`() {
    assertTrue(shouldShowFloatingMonitor(true, true, false, ServerStatus.RUNNING))
    assertTrue(shouldShowFloatingMonitor(true, true, false, ServerStatus.LOADING))
    assertFalse(shouldShowFloatingMonitor(false, true, false, ServerStatus.RUNNING))
    assertFalse(shouldShowFloatingMonitor(true, false, false, ServerStatus.RUNNING))
    assertFalse(shouldShowFloatingMonitor(true, true, true, ServerStatus.RUNNING))
    assertFalse(shouldShowFloatingMonitor(true, true, false, ServerStatus.STOPPED))
    assertFalse(shouldShowFloatingMonitor(true, true, false, ServerStatus.ERROR))
  }

  @Test fun `floating monitor enables only after overlay permission is granted`() {
    assertTrue(resolveFloatingMonitorEnabled(requestedEnabled = true, hasOverlayPermission = true))
    assertFalse(resolveFloatingMonitorEnabled(requestedEnabled = true, hasOverlayPermission = false))
    assertFalse(resolveFloatingMonitorEnabled(requestedEnabled = false, hasOverlayPermission = true))
  }

  @Test fun `thermal pauses override processing only on a running server`() {
    val limit = THERMAL_LIMIT.default
    val phase = ModelLoadPhase.STARTING
    val hot = evaluateThermalState(null, limit, ThermalReadings(limit * 10))
    val waiting = evaluateThermalState(hot, limit, ThermalReadings(null, PowerManager.THERMAL_STATUS_NONE))
    val severe = evaluateThermalState(null, limit, ThermalReadings(null, PowerManager.THERMAL_STATUS_SEVERE))
    val missing = evaluateThermalState(null, limit, ThermalReadings())
    val ready = evaluateThermalState(waiting, limit, ThermalReadings(hot.resumeBelowC * 10 - 1))

    assertEquals(StatusPillState.COOLING, statusPillState(ServerStatus.RUNNING, true, phase, hot))
    assertEquals(StatusPillState.COOLING, statusPillState(ServerStatus.RUNNING, false, phase, severe))
    assertEquals(StatusPillState.PAUSED, statusPillState(ServerStatus.RUNNING, true, phase, waiting))
    assertEquals(StatusPillState.PAUSED, statusPillState(ServerStatus.RUNNING, false, phase, missing))
    assertEquals(StatusPillState.RUNNING, statusPillState(ServerStatus.RUNNING, false, phase, ready))
    assertEquals(StatusPillState.PROCESSING, statusPillState(ServerStatus.RUNNING, true, phase, null))
    assertEquals(StatusPillState.STOPPED, statusPillState(ServerStatus.STOPPED, true, phase, hot))
    assertEquals(StatusPillState.ERROR, statusPillState(ServerStatus.ERROR, false, phase, hot))
    assertEquals(StatusPillState.STARTING, statusPillState(ServerStatus.LOADING, false, phase, hot))
    assertEquals(
      StatusPillState.RETRYING_CPU,
      statusPillState(ServerStatus.LOADING, false, ModelLoadPhase.RETRYING_CPU, hot),
    )
  }

  @Test fun `placement clamps invalid and edge values`() {
    assertEquals(FloatingMonitorPlacement(0f, 1f), FloatingMonitorPlacement(-1f, 2f).clamped())
    assertEquals(FloatingMonitorPlacement.DEFAULT, FloatingMonitorPlacement(Float.NaN, Float.POSITIVE_INFINITY).clamped())
  }

  @Test fun `placement converts through one display coordinate system`() {
    val bounds = FloatingMonitorBounds(widthPx = 1080, heightPx = 2400)
    val placement = FloatingMonitorPlacement(0.5f, 0.25f)

    val (x, y) = placement.toWindowPosition(bounds, monitorWidthPx = 248, monitorHeightPx = 188)

    assertEquals(416, x)
    assertEquals(553, y)
    val restored = FloatingMonitorPlacement.fromWindowPosition(x, y, bounds, 248, 188)
    assertEquals(placement.xFraction, restored.xFraction, 0.001f)
    assertEquals(placement.yFraction, restored.yFraction, 0.001f)
  }

  @Test fun `a monitor that grows stays on the screen and returns to its place`() {
    val middle = FloatingMonitorRest(yPx = 500, heightPx = 400)
    val bottom = FloatingMonitorRest(yPx = 1400, heightPx = 400)
    val aboveScreen = FloatingMonitorRest(yPx = -100, heightPx = 400)

    assertEquals(500, middle.yForHeight(800, usableHeightPx = 1776))
    assertEquals(976, bottom.yForHeight(800, usableHeightPx = 1776))
    assertEquals(1400, bottom.yForHeight(400, usableHeightPx = 1776))
    assertEquals(-100, aboveScreen.yForHeight(800, usableHeightPx = 1776))
    assertEquals(0, bottom.yForHeight(1900, usableHeightPx = 1776))
  }

  @Test fun `model cards stay inside the box and never overlap`() {
    val settings = FloatingInferenceSettings(temperature = 0.7, topP = 0.95, topK = 64, maxTokens = 4096)
    val withBudget = settings.copy(thinkingBudget = 1024)
    val model = { details: FloatingInferenceSettings -> MonitorModel("Model", ModelType.CHAT, monitorDetails(details)) }
    val sections = listOf(
      listOf(model(FloatingInferenceSettings())),
      listOf(model(settings)),
      listOf(model(withBudget)),
      listOf(model(withBudget), model(settings)),
    )

    for (models in sections) {
      val section = layoutModelSection(models, expanded = true)
      val boxBottom = ModelSectionLayout.BOX_TOP + section.boxHeight
      val cards = section.models.flatMap { it.cards }

      assertEquals(models.sumOf { it.details.size }, cards.size)
      assertTrue(cards.all { it.x >= 12f && it.x + it.width <= 236f && it.y + ModelSectionLayout.CARD_HEIGHT <= boxBottom })
      cards.zipWithNext { first, second ->
        assertTrue(second.y >= first.y + ModelSectionLayout.CARD_HEIGHT || second.x >= first.x + first.width)
      }
      section.models.zipWithNext { above, below ->
        val lastCard = above.cards.last()
        assertTrue(checkNotNull(below.separatorY) > lastCard.y + ModelSectionLayout.CARD_HEIGHT)
        assertTrue(below.nameBaseline > below.separatorY)
      }
    }
    assertEquals(218, layoutModelSection(sections[2], expanded = false).monitorHeight)
    assertEquals(314, layoutModelSection(sections[2], expanded = true).monitorHeight)
  }

  @Test fun `each state of the secondary model has its own row next to the chat model`() {
    fun second(state: SecondaryModelState) =
      monitorModels(FloatingMonitorSnapshot(modelName = "Chat", secondaryModels = SecondaryModels().with(ModelType.EMBEDDING, state), embeddingMetrics = EmbeddingMetrics(requests = 2, lastMs = 180, totalMs = 390)))
        .also { assertEquals("CHAT", it.first().label) }.drop(1).singleOrNull()
    fun cards(model: MonitorModel?) = checkNotNull(model).details.map { "${it.label} ${it.value}" }

    assertEquals(null, second(SecondaryModelState.None))
    assertEquals("LOADING", second(SecondaryModelState.Waiting("Embedder"))?.label)
    assertEquals("LOADING", second(SecondaryModelState.Loading("Embedder"))?.label)
    assertEquals("FAILED", second(SecondaryModelState.Failed("Embedder", "Unsupported"))?.label)
    val running = second(SecondaryModelState.Running("Embedder", settings = EmbeddingSettings(vectorSize = 768, maxTokens = 1024)))
    assertEquals("EMBEDDING", running?.label)
    assertEquals(listOf("VECTOR SIZE 768", "MAX INPUT 1024", "LAST REQUEST 180ms"), cards(running))
    assertEquals(listOf("VECTOR SIZE —", "MAX INPUT —", "LAST REQUEST 180ms"), cards(second(SecondaryModelState.Running("Embedder"))))
  }

  @Test fun `an embedding model alone shows request times instead of text speed`() {
    val alone = FloatingMonitorSnapshot(
      modelName = "Embedder",
      mainType = ModelType.EMBEDDING,
      mainSettings = EmbeddingSettings(vectorSize = 768, maxTokens = 1024),
      embeddingMetrics = EmbeddingMetrics(requests = 2, lastMs = 180, totalMs = 390),
    )

    val model = monitorModels(alone).single()
    assertEquals("EMBEDDING", model.label)
    assertEquals(listOf("VECTOR SIZE", "MAX INPUT"), model.details.map(MonitorDetail::label))
    assertEquals(MonitorDetail("LAST REQUEST", "180ms") to MonitorDetail("AVG REQUEST", "195ms"), monitorSpeed(alone))
  }

  @Test fun `with three models a tap on a name opens only that model`() {
    val models = monitorModels(
      FloatingMonitorSnapshot(
        modelName = "Chat",
        inferenceSettings = FloatingInferenceSettings(temperature = 0.7),
        secondaryModels = SecondaryModels()
          .with(ModelType.TEXT_TO_SPEECH, SecondaryModelState.Running("Speaker", settings = SpeechSettings("af_heart", 1f)))
          .with(ModelType.SPEECH_TO_TEXT, SecondaryModelState.Loading("Listener")),
        textToSpeechMetrics = SpeechMetrics(requests = 1, audioMs = 4200, lastAudioMs = 4200, lastMs = 620, totalMs = 620),
      ),
    )
    val chatOpen = layoutModelSection(models, expanded = true, openType = ModelType.CHAT)

    assertEquals(listOf("CHAT", "LOADING", "TTS"), models.map { it.label })
    assertEquals(listOf(1, 0, 0), chatOpen.models.map { it.cards.size })
    fun tapOn(index: Int) = chatOpen.toggledModel(chatOpen.models[index].nameBaseline)
    assertEquals(listOf(ModelType.CHAT, null, ModelType.TEXT_TO_SPEECH), List(3, ::tapOn))
    val speakerOpen = layoutModelSection(models, expanded = true, openType = tapOn(2))
    assertEquals(
      listOf("VOICE af_heart", "SPEED 1×", "LAST REQUEST 620ms"),
      speakerOpen.models.flatMap { it.cards }.map { "${it.detail.label} ${it.detail.value}" },
    )
    assertEquals(null, layoutModelSection(models.take(2), expanded = true).toggledModel(chatOpen.models[0].nameBaseline))
  }

  @Test fun `details exclude inference settings already shown as badges`() {
    val details = monitorDetails(
      FloatingInferenceSettings(
        temperature = 0.75,
        maxTokens = 32_000,
        topK = 40,
        topP = 0.9,
        thinkingEnabled = true,
        thinkingBudget = 128,
      ),
    )

    assertEquals(
      listOf("TEMPERATURE", "TOP P", "TOP K", "MAX TOKENS", "THINKING BUDGET"),
      details.map(MonitorDetail::label),
    )
    assertFalse(details.any { it.label == "THINKING" })
    assertEquals(listOf(1, 1, 1, 1, 2), details.map(MonitorDetail::columnSpan))
  }

  @Test fun `formats decode speed with its unit`() {
    assertEquals("9.8 t/s", formatMonitorSpeed(9.84))
    assertEquals("—", formatMonitorSpeed(0.0))
  }

  @Test fun `keeps metric values within the available card width`() {
    val fitted = fitMonitorMetricText(
      value = "100 t/s",
      availableWidthPx = 40f,
      measureWidth = { text, sizeDp -> text.length * sizeDp.toFloat() / 2f },
    )

    assertEquals("100 t/s", fitted.value)
    assertTrue(fitted.sizeDp < 16)
  }

  @Test fun `keeps five digit max tokens in a standard detail card`() {
    val fitted = fitMonitorMetricText(
      value = "32000",
      availableWidthPx = 40f,
      measureWidth = { text, sizeDp -> text.length * sizeDp.toFloat() / 2f },
    )

    assertEquals("32000", fitted.value)
  }

  @Test fun `shortens metric values only when the minimum size cannot fit`() {
    val fitted = fitMonitorMetricText(
      value = "123456789 ms",
      availableWidthPx = 20f,
      measureWidth = { text, sizeDp -> text.length * sizeDp.toFloat() },
    )

    assertEquals("1…", fitted.value)
    assertEquals(8, fitted.sizeDp)
  }
}
