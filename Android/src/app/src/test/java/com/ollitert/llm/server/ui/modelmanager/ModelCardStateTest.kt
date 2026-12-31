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

import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.SecondaryModels
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.ModelType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCardStateTest {
  private val chat = Model(name = "chat")
  private val otherChat = Model(name = "otherChat")
  private val embedding = Model(name = "embedding", capabilities = setOf(ModelCapability.EMBEDDING))
  private val otherEmbedding = Model(name = "otherEmbedding", capabilities = setOf(ModelCapability.EMBEDDING))

  @Test
  fun everyModelCanStartWhileNoMainModelRuns() {
    for (status in listOf(ServerStatus.STOPPED, ServerStatus.ERROR)) {
      val running = RunningModels(status, mainName = "chat")
      assertCards(running, ModelCardState.Start, ModelCardState.Start, ModelCardState.Start, ModelCardState.Start)
    }
  }

  @Test
  fun chatModelRunsAlone() = assertCards(
    RunningModels(ServerStatus.RUNNING, "chat"),
    ModelCardState.StopServer(alsoStops = emptyList()),
    ModelCardState.Start,
    ModelCardState.SwitchOrAdd("chat"),
    ModelCardState.SwitchOrAdd("chat"),
  )

  @Test
  fun embeddingModelRunsAlone() = assertCards(
    RunningModels(ServerStatus.RUNNING, "embedding", mainType = ModelType.EMBEDDING),
    ModelCardState.SwitchOrAdd("embedding"),
    ModelCardState.SwitchOrAdd("embedding"),
    ModelCardState.StopServer(alsoStops = emptyList()),
    ModelCardState.Start,
  )

  @Test
  fun bothRun() = assertCards(
    RunningModels(ServerStatus.RUNNING, "chat", secondary = embeddingIs(SecondaryModelState.Running("embedding"))),
    ModelCardState.StopServer(alsoStops = listOf("embedding")),
    ModelCardState.Start,
    ModelCardState.StopSecondary(keepsRunning = "chat"),
    ModelCardState.ReplaceSecond("embedding"),
  )

  @Test
  fun secondaryModelLoads() = assertCards(
    RunningModels(ServerStatus.RUNNING, "chat", secondary = embeddingIs(SecondaryModelState.Loading("embedding"))),
    ModelCardState.StopServer(alsoStops = listOf("embedding")),
    ModelCardState.Start,
    ModelCardState.LoadingSecondary,
    ModelCardState.ReplaceSecond("embedding"),
  )

  @Test
  fun secondaryModelWaitsForTheMainModel() {
    val running = RunningModels(ServerStatus.LOADING, "chat", secondary = embeddingIs(SecondaryModelState.Waiting("embedding")))
    assertCards(running, ModelCardState.Loading, ModelCardState.Start, ModelCardState.LoadingSecondary, ModelCardState.Start)
    assertTrue(running.isInUse(embedding))
  }

  @Test
  fun failedSecondaryModelCanBeAddedAgain() = assertCards(
    RunningModels(ServerStatus.RUNNING, "chat", secondary = embeddingIs(SecondaryModelState.Failed("embedding", "error"))),
    ModelCardState.StopServer(alsoStops = emptyList()),
    ModelCardState.Start,
    ModelCardState.SwitchOrAdd("chat"),
    ModelCardState.SwitchOrAdd("chat"),
  )

  /** The user must be able to stop the secondary model while the main model changes or has failed. */
  @Test
  fun secondaryModelKeepsItsStopButtonWithoutAMainModel() {
    val secondary = embeddingIs(SecondaryModelState.Running("embedding"))
    for (status in listOf(ServerStatus.STOPPED, ServerStatus.LOADING, ServerStatus.ERROR)) {
      val running = RunningModels(status, "chat", secondary = secondary)
      assertEquals(ModelCardState.StopSecondary(keepsRunning = null), modelCardState(embedding, running))
      assertTrue(running.isInUse(embedding))
    }
    assertFalse(RunningModels(ServerStatus.ERROR, "chat", secondary = secondary).isInUse(chat))
  }

  @Test
  fun ramCheckKnowsWhichModelsRunTogetherAfterAStart() {
    fun neighbors(model: Model, secondary: SecondaryModels = SecondaryModels(), add: Boolean = false, main: String = "chat") =
      neighborsAfterStart(model, RunningModels(ServerStatus.RUNNING, main, mainType = if (main == "embedding") ModelType.EMBEDDING else ModelType.CHAT, secondary = secondary), add)
    val secondary = embeddingIs(SecondaryModelState.Running("embedding"))

    assertEquals(Neighbors(kept = listOf("chat")), neighbors(embedding, add = true))
    assertEquals(Neighbors(kept = listOf("embedding")), neighbors(chat, add = true, main = "embedding"))
    assertEquals(Neighbors(kept = listOf("chat"), freed = "embedding"), neighbors(otherEmbedding, secondary))
    assertEquals(Neighbors(kept = listOf("embedding"), freed = "chat"), neighbors(otherChat, secondary))
    // The main model has failed, so it needs no RAM.
    val failed = RunningModels(ServerStatus.ERROR, "chat", secondary = secondary)
    assertEquals(Neighbors(kept = listOf("embedding")), neighborsAfterStart(otherChat, failed, add = false))
    assertEquals(null, neighborsAfterStart(otherEmbedding, failed, add = false))
    // The model runs alone.
    assertEquals(null, neighbors(embedding))
    assertEquals(null, neighbors(otherChat))
    assertEquals(null, neighborsAfterStart(chat, RunningModels(), add = false))
  }

  @Test
  fun eachTypeHasItsOwnPlaceNextToTheMainModel() {
    val listener = Model(name = "listener", capabilities = setOf(ModelCapability.SPEECH_TO_TEXT))
    val speaker = Model(name = "speaker", capabilities = setOf(ModelCapability.TEXT_TO_SPEECH))
    val otherSpeaker = Model(name = "otherSpeaker", capabilities = setOf(ModelCapability.TEXT_TO_SPEECH))
    val secondary = embeddingIs(SecondaryModelState.Running("embedding"))
      .with(ModelType.TEXT_TO_SPEECH, SecondaryModelState.Running("speaker"))
    val running = RunningModels(ServerStatus.RUNNING, "chat", secondary = secondary)

    assertEquals(ModelCardState.StopServer(alsoStops = listOf("embedding", "speaker")), modelCardState(chat, running))
    assertEquals(ModelCardState.SwitchOrAdd("chat"), modelCardState(listener, running))
    assertEquals(ModelCardState.StopSecondary(keepsRunning = "chat"), modelCardState(speaker, running))
    assertEquals(ModelCardState.ReplaceSecond("speaker"), modelCardState(otherSpeaker, running))

    assertEquals(Neighbors(listOf("chat", "embedding", "speaker")), neighborsAfterStart(listener, running, add = true))
    assertEquals(Neighbors(listOf("embedding", "speaker"), freed = "chat"), neighborsAfterStart(listener, running, add = false))
    assertEquals(Neighbors(listOf("chat", "embedding"), freed = "speaker"), neighborsAfterStart(otherSpeaker, running, add = false))
  }

  private fun embeddingIs(state: SecondaryModelState) = SecondaryModels().with(ModelType.EMBEDDING, state)

  private fun assertCards(
    running: RunningModels,
    chatState: ModelCardState,
    otherChatState: ModelCardState,
    embeddingState: ModelCardState,
    otherEmbeddingState: ModelCardState,
  ) {
    assertEquals(chatState, modelCardState(chat, running))
    assertEquals(otherChatState, modelCardState(otherChat, running))
    assertEquals(embeddingState, modelCardState(embedding, running))
    assertEquals(otherEmbeddingState, modelCardState(otherEmbedding, running))
  }
}
