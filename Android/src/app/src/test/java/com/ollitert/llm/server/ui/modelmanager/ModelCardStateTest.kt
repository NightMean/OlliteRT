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

import com.ollitert.llm.server.common.SecondModelState
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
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
    ModelCardState.StopServer(alsoStops = null),
    ModelCardState.Start,
    ModelCardState.SwitchOrAdd("chat"),
    ModelCardState.SwitchOrAdd("chat"),
  )

  @Test
  fun embeddingModelRunsAlone() = assertCards(
    RunningModels(ServerStatus.RUNNING, "embedding", isMainEmbedding = true),
    ModelCardState.SwitchOrAdd("embedding"),
    ModelCardState.SwitchOrAdd("embedding"),
    ModelCardState.StopServer(alsoStops = null),
    ModelCardState.Start,
  )

  @Test
  fun bothRun() = assertCards(
    RunningModels(ServerStatus.RUNNING, "chat", second = SecondModelState.Running("embedding")),
    ModelCardState.StopServer(alsoStops = "embedding"),
    ModelCardState.Start,
    ModelCardState.StopSecond(keepsRunning = "chat"),
    ModelCardState.ReplaceSecond("embedding"),
  )

  @Test
  fun secondModelLoads() = assertCards(
    RunningModels(ServerStatus.RUNNING, "chat", second = SecondModelState.Loading("embedding")),
    ModelCardState.StopServer(alsoStops = "embedding"),
    ModelCardState.Start,
    ModelCardState.LoadingSecond,
    ModelCardState.ReplaceSecond("embedding"),
  )

  @Test
  fun secondModelWaitsForTheMainModel() {
    val running = RunningModels(ServerStatus.LOADING, "chat", second = SecondModelState.Waiting("embedding"))
    assertCards(running, ModelCardState.Loading, ModelCardState.Start, ModelCardState.LoadingSecond, ModelCardState.Start)
    assertTrue(running.isInUse(embedding))
  }

  @Test
  fun failedSecondModelCanBeAddedAgain() = assertCards(
    RunningModels(ServerStatus.RUNNING, "chat", second = SecondModelState.Failed("embedding", "error")),
    ModelCardState.StopServer(alsoStops = null),
    ModelCardState.Start,
    ModelCardState.SwitchOrAdd("chat"),
    ModelCardState.SwitchOrAdd("chat"),
  )

  /** The user must be able to stop the second model while the main model changes or has failed. */
  @Test
  fun secondModelKeepsItsStopButtonWithoutAMainModel() {
    val second = SecondModelState.Running("embedding")
    for (status in listOf(ServerStatus.STOPPED, ServerStatus.LOADING, ServerStatus.ERROR)) {
      val running = RunningModels(status, "chat", second = second)
      assertEquals(ModelCardState.StopSecond(keepsRunning = null), modelCardState(embedding, running))
      assertTrue(running.isInUse(embedding))
    }
    assertFalse(RunningModels(ServerStatus.ERROR, "chat", second = second).isInUse(chat))
  }

  @Test
  fun ramCheckKnowsWhichModelsRunTogetherAfterAStart() {
    fun neighbors(model: Model, second: SecondModelState = SecondModelState.None, add: Boolean = false, main: String = "chat") =
      neighborsAfterStart(model, RunningModels(ServerStatus.RUNNING, main, isMainEmbedding = main == "embedding", second = second), add)
    val second = SecondModelState.Running("embedding")

    assertEquals(Neighbors(kept = "chat"), neighbors(embedding, add = true))
    assertEquals(Neighbors(kept = "embedding"), neighbors(chat, add = true, main = "embedding"))
    assertEquals(Neighbors(kept = "chat", freed = "embedding"), neighbors(otherEmbedding, second))
    assertEquals(Neighbors(kept = "embedding", freed = "chat"), neighbors(otherChat, second))
    // The main model has failed, so it needs no RAM.
    val failed = RunningModels(ServerStatus.ERROR, "chat", second = second)
    assertEquals(Neighbors(kept = "embedding"), neighborsAfterStart(otherChat, failed, add = false))
    assertEquals(null, neighborsAfterStart(otherEmbedding, failed, add = false))
    // The model runs alone.
    assertEquals(null, neighbors(embedding))
    assertEquals(null, neighbors(otherChat))
    assertEquals(null, neighborsAfterStart(chat, RunningModels(), add = false))
  }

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
