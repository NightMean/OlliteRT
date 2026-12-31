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

import com.ollitert.llm.server.common.EmbeddingSettings
import com.ollitert.llm.server.common.FloatingInferenceSettings
import com.ollitert.llm.server.common.NonChatSettings
import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.SpeechSettings
import com.ollitert.llm.server.common.formatAudioLength
import com.ollitert.llm.server.data.model.ModelType
import java.util.Locale

/** A model in the bottom part of the monitor, with the cards that show when it is open. */
internal data class MonitorModel(
  val name: String,
  val type: ModelType,
  val details: List<MonitorDetail>,
  val state: MonitorModelState = MonitorModelState.READY,
) {
  /** The icon shows the type too, so the state can use its place. A longer text would make the name smaller. */
  val label: String
    get() = when {
      state != MonitorModelState.READY -> state.name
      type == ModelType.SPEECH_TO_TEXT -> "STT"
      type == ModelType.TEXT_TO_SPEECH -> "TTS"
      else -> type.name
    }
}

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
    /** Null if a tap on the name does not open or close only this model. */
    val isOpen: Boolean? = null,
  )

  data class PlacedCard(val detail: MonitorDetail, val x: Float, val y: Float, val width: Float)

  /** The model that a tap on its name opens or closes, or null for a tap on another place. */
  fun toggledModel(y: Float): ModelType? =
    models.find { it.isOpen != null && y >= it.nameBaseline - NAME_ABOVE && y < it.nameBaseline + NAME_BELOW }?.model?.type

  companion object {
    /** The places of two closed models touch each other, so that no tap between them closes the box. */
    private const val NAME_ABOVE = 22f
    private const val NAME_BELOW = 8f
    const val BOX_TOP = 164f
    const val CARD_HEIGHT = 42f
  }
}

private const val GRID_COLUMNS = 3
private const val GRID_LEFT = 20f
private const val GRID_WIDTH = 208f
private const val CARD_GAP = 5f
private const val CLOSED_ROW_HEIGHT = 20f

/** With more models, the monitor would be too high for a phone in landscape if all of them were open. */
private const val MAX_OPEN_MODELS = 2

/**
 * Closed, the box lists only the names. Open, each name has its cards below it.
 * From three models on, only [openType] has them.
 */
internal fun layoutModelSection(models: List<MonitorModel>, expanded: Boolean, openType: ModelType? = null): ModelSectionLayout {
  val opensOne = models.size > MAX_OPEN_MODELS
  val placed = mutableListOf<ModelSectionLayout.PlacedModel>()
  val boxHeight = if (expanded) {
    var y = ModelSectionLayout.BOX_TOP
    models.forEachIndexed { index, model ->
      val separatorY = if (index == 0) null else y + 5f
      if (separatorY != null) y += 7f
      val nameBaseline = y + 16.5f
      y += 25f
      val cards = if (opensOne && model.type != openType) emptyList() else placeCards(model.details, top = y)
      val isOpen = cards.isNotEmpty().takeIf { opensOne && model.details.isNotEmpty() }
      placed += ModelSectionLayout.PlacedModel(model, nameBaseline, separatorY, cards, isOpen)
      if (cards.isNotEmpty()) y = cards.last().y + ModelSectionLayout.CARD_HEIGHT + CARD_GAP else if (opensOne) y -= 2f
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

/** The main model first. The other types have at most one model each. */
internal fun monitorModels(snapshot: FloatingMonitorSnapshot): List<MonitorModel> {
  val mainDetails = when (snapshot.mainType) {
    ModelType.CHAT -> monitorDetails(snapshot.inferenceSettings)
    // The large tiles of the monitor already show the last request.
    else -> typeDetails(snapshot.mainType, snapshot.mainSettings, snapshot).filterNot { it.label == LAST_REQUEST }.fillRow()
  }
  return listOf(MonitorModel(snapshot.modelName ?: "No model", snapshot.mainType, mainDetails)) +
    snapshot.secondaryModels.states.mapNotNull { (type, state) -> secondaryMonitorModel(type, state, snapshot) }
}

private fun secondaryMonitorModel(type: ModelType, state: SecondaryModelState, snapshot: FloatingMonitorSnapshot): MonitorModel? {
  fun model(name: String, modelState: MonitorModelState, details: List<MonitorDetail> = emptyList()) = MonitorModel(name, type, details, modelState)
  return when (state) {
    SecondaryModelState.None -> null
    is SecondaryModelState.Waiting -> model(state.modelName, MonitorModelState.LOADING)
    is SecondaryModelState.Loading -> model(state.modelName, MonitorModelState.LOADING)
    is SecondaryModelState.Failed -> model(state.modelName, MonitorModelState.FAILED)
    is SecondaryModelState.Running -> model(state.modelName, MonitorModelState.READY, typeDetails(type, state.settings, snapshot))
  }
}

private const val LAST_REQUEST = "LAST REQUEST"

/** The cards of a model that cannot chat. They fill one row. */
private fun typeDetails(type: ModelType, settings: NonChatSettings?, snapshot: FloatingMonitorSnapshot): List<MonitorDetail> = when (type) {
  ModelType.CHAT -> emptyList()
  ModelType.EMBEDDING -> (settings as? EmbeddingSettings).let {
    listOf(
      MonitorDetail("VECTOR SIZE", it?.vectorSize?.toString() ?: "—"),
      MonitorDetail("MAX INPUT", it?.maxTokens?.toString() ?: "—"),
      MonitorDetail(LAST_REQUEST, formatMonitorDuration(snapshot.embeddingMetrics.lastMs)),
    )
  }
  ModelType.SPEECH_TO_TEXT -> listOf(
    // The runtime finds the language itself and cannot be told one.
    MonitorDetail("LANGUAGE", "Auto"),
    MonitorDetail("LAST AUDIO", formatAudioLength(snapshot.speechToTextMetrics.lastAudioMs)),
    MonitorDetail(LAST_REQUEST, formatMonitorDuration(snapshot.speechToTextMetrics.lastMs)),
  )
  ModelType.TEXT_TO_SPEECH -> (settings as? SpeechSettings).let {
    listOf(
      MonitorDetail("VOICE", it?.voice?.ifEmpty { null } ?: "—"),
      MonitorDetail("SPEED", it?.let { speech -> "${speech.speed.toString().removeSuffix(".0")}×" } ?: "—"),
      MonitorDetail(LAST_REQUEST, formatMonitorDuration(snapshot.textToSpeechMetrics.lastMs)),
    )
  }
}

/** Makes the last card wider, so that the row has no empty place. */
private fun List<MonitorDetail>.fillRow() =
  dropLast(1) + last().copy(columnSpan = GRID_COLUMNS - (size - 1))

internal fun monitorDetails(settings: FloatingInferenceSettings): List<MonitorDetail> =
  listOfNotNull(
    settings.temperature?.let { MonitorDetail("TEMPERATURE", "%.2f".format(Locale.US, it)) },
    settings.topP?.let { MonitorDetail("TOP P", "%.2f".format(Locale.US, it)) },
    settings.topK?.let { MonitorDetail("TOP K", it.toString()) },
    settings.maxTokens?.let { MonitorDetail("MAX TOKENS", it.toString()) },
    settings.thinkingBudget?.let { MonitorDetail("THINKING BUDGET", it.toString(), columnSpan = 2) },
  )
