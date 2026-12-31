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

import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import android.content.Context
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.data.allowlist.ModelCatalogMerger
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

class ModelLifecycleSelectModelTest {

  private lateinit var lifecycle: ModelLifecycle

  private val testModel = Model(name = "Gemma-4-E2B-it")

  @Before
  fun setUp() {
    val context = mockk<Context>(relaxed = true)
    val modelCatalogMerger = mockk<ModelCatalogMerger>(relaxed = true)
    lifecycle = ModelLifecycle(
      context = context,
      modelCatalogMerger = modelCatalogMerger,
    )
  }

  @After
  fun tearDown() {
    lifecycle.destroy()
  }

  @Test
  fun requestAdmissionRemainsActiveUntilEveryLeaseCloses() {
    val first = requireNotNull(lifecycle.tryAcquireRequestAdmission())
    val second = requireNotNull(lifecycle.tryAcquireRequestAdmission())

    assertEquals(2, lifecycle.activeRequestAdmissionCount())

    first.close()
    first.close()
    assertEquals(1, lifecycle.activeRequestAdmissionCount())

    second.close()
    assertEquals(0, lifecycle.activeRequestAdmissionCount())
  }

  @Test
  fun emergencyUnloadWaitsForAdmissionsAndRejectsNewRequests() {
    lifecycle.defaultModel = testModel
    lifecycle.modelCache[testModel.name] = testModel
    val activeAdmission = requireNotNull(lifecycle.tryAcquireRequestAdmission())

    lifecycle.emergencyUnloadOnOom()

    assertNull(lifecycle.defaultModel)
    assertTrue(lifecycle.hasActiveIdleCleanup())
    assertNull(lifecycle.tryAcquireRequestAdmission())
    assertFalse(lifecycle.canAnswerRequests())

    activeAdmission.close()
    lifecycle.awaitIdleCleanup()

    assertFalse(lifecycle.hasActiveIdleCleanup())
    val recoveredAdmission = lifecycle.tryAcquireRequestAdmission()
    assertNotNull(recoveredAdmission)
    assertTrue(lifecycle.canAnswerRequests())
    recoveredAdmission?.close()
  }

  @Test(timeout = 10_000)
  fun requestThatIsAdmittedDuringEmergencyUnloadFailsInsteadOfWaitingForItself() {
    lifecycle.defaultModel = testModel
    val failedRequest = requireNotNull(lifecycle.tryAcquireRequestAdmission())
    val secondRequest = requireNotNull(lifecycle.tryAcquireRequestAdmission())
    assertTrue(lifecycle.emergencyUnloadOnOom())
    failedRequest.close()

    val selection = lifecycle.selectModel(null) as ModelLifecycle.ModelSelection.Error

    assertEquals(503, selection.statusCode)
    secondRequest.close()
    lifecycle.awaitIdleCleanup()
  }

  @Test
  fun requestsCanBeAnsweredOnlyWhileALoadedModelCanRun() {
    assertFalse(lifecycle.canAnswerRequests())

    lifecycle.defaultModel = testModel
    assertTrue(lifecycle.canAnswerRequests())

    lifecycle.isRuntimeBlocked = { true }
    assertFalse(lifecycle.canAnswerRequests())
  }

  /** The model list shows both models, so "not loaded" would be wrong. */
  @Test
  fun aRequestForTheModelOfTheOtherTypeNamesTheRightOne() {
    val embedder = Model(name = "Embedder", capabilities = setOf(ModelCapability.EMBEDDING))
    fun error(active: Model, neighbor: Model) =
      (selectByName(active, neighbor.name.lowercase(), mapOf(active.name to active.type, neighbor.name to neighbor.type)) as ModelLifecycle.ModelSelection.Error).message

    assertTrue(error(active = testModel, neighbor = embedder).startsWith("'Embedder' is an embedding model and cannot chat"))
    assertTrue(error(active = embedder, neighbor = testModel).startsWith("'Gemma-4-E2B-it' is a chat model"))
  }

  @Test
  fun modelsTakenForCleanupAreNotReloadedByALaterRequest() {
    lifecycle.defaultModel = testModel
    lifecycle.emergencyUnloadOnOom()

    lifecycle.takeModelsForCleanup()

    assertNull(lifecycle.keepAliveUnloadedModelName)
  }

  @Test
  fun selectModel_returnsOk_whenModelLoadedAndNoModelRequested() {
    lifecycle.defaultModel = testModel
    val result = lifecycle.selectModel(null)
    assertTrue(result is ModelLifecycle.ModelSelection.Ok)
    assertEquals(testModel, (result as ModelLifecycle.ModelSelection.Ok).model)
  }

  @Test
  fun selectModel_returnsOk_whenRequestedModelIsEmpty() {
    lifecycle.defaultModel = testModel
    val result = lifecycle.selectModel("")
    assertTrue(result is ModelLifecycle.ModelSelection.Ok)
  }

  @Test
  fun selectModel_returnsOk_whenRequestedModelIsLocal() {
    lifecycle.defaultModel = testModel
    val result = lifecycle.selectModel("local")
    assertTrue(result is ModelLifecycle.ModelSelection.Ok)
  }

  @Test
  fun selectModel_returnsOk_whenRequestedModelIsDefault() {
    lifecycle.defaultModel = testModel
    val result = lifecycle.selectModel("default")
    assertTrue(result is ModelLifecycle.ModelSelection.Ok)
  }

  @Test
  fun selectModel_returnsOk_whenRequestedModelMatchesNormalized() {
    lifecycle.defaultModel = testModel
    val result = lifecycle.selectModel("gemma_4_e2b_it")
    assertTrue(result is ModelLifecycle.ModelSelection.Ok)
  }

  @Test
  fun selectModelAcceptsLegacyImportedFilename() {
    val importedModel = Model(
      name = "Qwen3.5-2B_int8",
      downloadFileName = "__imports/Qwen3.5-2B_int8.litertlm",
      imported = true,
    )
    lifecycle.defaultModel = importedModel

    val result = lifecycle.selectModel("Qwen3.5-2B_int8.litertlm")

    assertTrue(result is ModelLifecycle.ModelSelection.Ok)
    assertEquals(importedModel, (result as ModelLifecycle.ModelSelection.Ok).model)
  }

  @Test
  fun selectModel_returns400_whenRequestedModelDoesNotMatch() {
    lifecycle.defaultModel = testModel
    val result = lifecycle.selectModel("llama-3-8b")
    assertTrue(result is ModelLifecycle.ModelSelection.Error)
    assertEquals(400, (result as ModelLifecycle.ModelSelection.Error).statusCode)
    assertTrue(result.message.contains("not loaded"))
  }

  @Test
  fun selectModel_returns503_whenNoModelLoaded() {
    lifecycle.defaultModel = null
    val result = lifecycle.selectModel(null)
    assertTrue(result is ModelLifecycle.ModelSelection.Error)
    assertEquals(503, (result as ModelLifecycle.ModelSelection.Error).statusCode)
  }

  @Test
  fun eachTypeOfModelAnswersOnlyItsOwnRequests() {
    lifecycle.defaultModel = Model(name = "Embedder", capabilities = setOf(ModelCapability.EMBEDDING))
    val chat = lifecycle.selectModel("Embedder") as ModelLifecycle.ModelSelection.Error
    assertEquals(400, chat.statusCode)
    assertTrue(chat.message, "/v1/embeddings" in chat.message)
    val access = lifecycle.acquireModel(ModelType.EMBEDDING, "embedder") as ModelAccess.Ready
    assertEquals(1, lifecycle.activeRequestAdmissionCount())
    access.close()
    assertEquals(0, lifecycle.activeRequestAdmissionCount())
    assertTrue(lifecycle.acquireModel(ModelType.EMBEDDING, "another model") is ModelAccess.Refused)
    assertEquals(0, lifecycle.activeRequestAdmissionCount())

    lifecycle.defaultModel = testModel
    assertEquals(400, (lifecycle.acquireModel(ModelType.EMBEDDING, null) as ModelAccess.Refused).error.statusCode)
  }
}
