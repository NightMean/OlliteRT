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

import com.ollitert.llm.server.common.EmbeddingMetrics
import com.ollitert.llm.server.common.EmbeddingSettings
import com.ollitert.llm.server.common.FloatingInferenceSettings
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.data.model.ModelType
import java.util.Locale

/** A model in the bottom part of the monitor, with the cards that show when it is open. */
internal data class MonitorModel(
  val name: String,
  val role: MonitorRole,
  val details: List<MonitorDetail>,
  val state: MonitorModelState = MonitorModelState.READY,
) {
  /** The icon shows the role too, so the state can use its place. A longer text would make the name smaller. */
  val label: String get() = if (state == MonitorModelState.READY) role.name else state.name
}

internal enum class MonitorRole { CHAT, EMBEDDING }

/** The status of the server shows the state of the main model, so only a secondary model needs this. */
internal enum class MonitorModelState { READY, LOADING, FAILED }

internal data class MonitorDetail(
  val label: String,
  val value: String,
  val columnSpan: Int = 1,
)

/** Positions of the model box and its content. All values are dp from the top left of the monitor. */
internal data class ModelSectionLayout(
  val models: List<PlacedModel>,
  val boxHeight: Float,
  val cornerRadius: Float,
  val captionBaseline: Float,
  val monitorHeight: Int,
) {
  data class PlacedModel(
    val model: MonitorModel,
    val nameBaseline: Float,
    val separatorY: Float?,
    val cards: List<PlacedCard>,
  )

  data class PlacedCard(val detail: MonitorDetail, val x: Float, val y: Float, val width: Float)

  companion object {
    const val BOX_TOP = 164f
    const val CARD_HEIGHT = 42f
  }
}

private const val GRID_COLUMNS = 3
private const val GRID_LEFT = 20f
private const val GRID_WIDTH = 208f
private const val CARD_GAP = 5f
private const val CLOSED_ROW_HEIGHT = 20f

/** Closed, the box lists only the names. Open, each name has its cards below it. */
internal fun layoutModelSection(models: List<MonitorModel>, expanded: Boolean): ModelSectionLayout {
  val placed = mutableListOf<ModelSectionLayout.PlacedModel>()
  val boxHeight = if (expanded) {
    var y = ModelSectionLayout.BOX_TOP
    models.forEachIndexed { index, model ->
      val separatorY = if (index == 0) null else y + 5f
      if (separatorY != null) y += 7f
      val nameBaseline = y + 16.5f
      y += 25f
      val cards = placeCards(model.details, top = y)
      placed += ModelSectionLayout.PlacedModel(model, nameBaseline, separatorY, cards)
      cards.lastOrNull()?.let { y = it.y + ModelSectionLayout.CARD_HEIGHT + CARD_GAP }
    }
    y + 3f - ModelSectionLayout.BOX_TOP
  } else {
    models.mapIndexedTo(placed) { index, model ->
      ModelSectionLayout.PlacedModel(model, ModelSectionLayout.BOX_TOP + 16.5f + index * CLOSED_ROW_HEIGHT, separatorY = null, cards = emptyList())
    }
    6f + models.size * CLOSED_ROW_HEIGHT
  }
  val captionBaseline = ModelSectionLayout.BOX_TOP + boxHeight + 15f
  return ModelSectionLayout(
    models = placed,
    boxHeight = boxHeight,
    cornerRadius = if (expanded) 16f else 13f,
    captionBaseline = captionBaseline,
    monitorHeight = (captionBaseline + 13f).toInt(),
  )
}

private fun placeCards(details: List<MonitorDetail>, top: Float): List<ModelSectionLayout.PlacedCard> {
  val columnWidth = (GRID_WIDTH - CARD_GAP * (GRID_COLUMNS - 1)) / GRID_COLUMNS
  var row = 0
  var column = 0
  return details.map { detail ->
    if (column + detail.columnSpan > GRID_COLUMNS) {
      row++
      column = 0
    }
    ModelSectionLayout.PlacedCard(
      detail = detail,
      x = GRID_LEFT + column * (columnWidth + CARD_GAP),
      y = top + row * (ModelSectionLayout.CARD_HEIGHT + CARD_GAP),
      width = columnWidth * detail.columnSpan + CARD_GAP * (detail.columnSpan - 1),
    ).also { column += detail.columnSpan }
  }
}

internal fun monitorModels(snapshot: FloatingMonitorSnapshot): List<MonitorModel> {
  val name = snapshot.modelName ?: "No model"
  val main = (snapshot.mainSettings as? EmbeddingSettings)?.let { MonitorModel(name, MonitorRole.EMBEDDING, embeddingDetails(it)) }
    ?: MonitorModel(name, MonitorRole.CHAT, monitorDetails(snapshot.inferenceSettings))
  return listOfNotNull(main, secondMonitorModel(snapshot.secondaryModels[ModelType.EMBEDDING], snapshot.embeddingMetrics))
}

private fun secondMonitorModel(second: SecondaryModelState, metrics: EmbeddingMetrics): MonitorModel? {
  fun model(name: String, state: MonitorModelState, details: List<MonitorDetail> = emptyList()) =
    MonitorModel(name, MonitorRole.EMBEDDING, details, state)
  return when (second) {
    SecondaryModelState.None -> null
    is SecondaryModelState.Waiting -> model(second.modelName, MonitorModelState.LOADING)
    is SecondaryModelState.Loading -> model(second.modelName, MonitorModelState.LOADING)
    is SecondaryModelState.Failed -> model(second.modelName, MonitorModelState.FAILED)
    is SecondaryModelState.Running ->
      model(second.modelName, MonitorModelState.READY, embeddingDetails(second.settings as? EmbeddingSettings ?: EmbeddingSettings(), lastRequestOf = metrics))
  }
}

/** @param lastRequestOf Null if the monitor shows the last request in its own metrics. */
private fun embeddingDetails(settings: EmbeddingSettings, lastRequestOf: EmbeddingMetrics? = null) = listOfNotNull(
  MonitorDetail("VECTOR SIZE", settings.vectorSize?.toString() ?: "—"),
  MonitorDetail("MAX INPUT", settings.maxTokens?.toString() ?: "—", columnSpan = if (lastRequestOf == null) 2 else 1),
  lastRequestOf?.let { MonitorDetail("LAST REQUEST", formatMonitorDuration(it.lastMs)) },
)

internal fun monitorDetails(settings: FloatingInferenceSettings): List<MonitorDetail> =
  listOfNotNull(
    settings.temperature?.let { MonitorDetail("TEMPERATURE", "%.2f".format(Locale.US, it)) },
    settings.topP?.let { MonitorDetail("TOP P", "%.2f".format(Locale.US, it)) },
    settings.topK?.let { MonitorDetail("TOP K", it.toString()) },
    settings.maxTokens?.let { MonitorDetail("MAX TOKENS", it.toString()) },
    settings.thinkingBudget?.let { MonitorDetail("THINKING BUDGET", it.toString(), columnSpan = 2) },
  )
