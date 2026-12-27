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

import android.content.Context
import android.util.Log
import com.ollitert.llm.server.data.allowlist.HuggingFaceCatalog
import com.ollitert.llm.server.data.allowlist.HuggingFaceFile
import com.ollitert.llm.server.data.allowlist.HuggingFaceModel
import com.ollitert.llm.server.data.allowlist.HuggingFaceSearchProgress
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.repository.PreferencesRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RepositoryFileChecksTest {
  private val dispatcher = StandardTestDispatcher()
  private val tensorG5 = ModelFileTarget.Compiled("Google", "Tensor_G5")

  @Before fun setup() {
    Dispatchers.setMain(dispatcher)
    mockkStatic(Log::class)
    every { Log.w(any(), any<String>()) } returns 0
  }

  @After fun teardown() {
    unmockkStatic(Log::class)
    Dispatchers.resetMain()
  }

  @Test fun fileContentsDecideTheChipBeforeTheName() {
    fun reason(path: String, target: ModelFileTarget?, soc: String = "tensor g5", size: Long = 10) =
      unsupportedReason(RepositoryFileVariant(path, size, target), totalMemory = 100, device = "Google $soc", soc = soc)

    assertNull(reason("model_Google_Tensor_G6.litertlm", tensorG5))
    assertEquals(UnsupportedReason.OtherChip(tensorG5), reason("model.litertlm", tensorG5, soc = "tensor g6"))
    assertEquals(UnsupportedReason.TooLarge, reason("model.litertlm", tensorG5, size = 51))
    // The name stays the only clue when the file has no chip or could not be read.
    assertEquals(UnsupportedReason.OtherHardware, reason("model_NPU_Uncompiled.litertlm", ModelFileTarget.Portable()))
    assertEquals(UnsupportedReason.OtherHardware, reason("model_sm8750.litertlm", ModelFileTarget.Unknown))
    assertNull(reason("model.litertlm", ModelFileTarget.Unknown))
  }

  @Test fun npuFileWithoutAChipUsesTheShortTensorNameOfTheFile() {
    fun reason(path: String, device: String) =
      unsupportedReason(RepositoryFileVariant(path, 10, ModelFileTarget.UnnamedChip()), totalMemory = 100, device = device, soc = "")

    assertNull(reason("model_aot_G5.litertlm", "Google tensor g5"))
    assertEquals(UnsupportedReason.OtherHardware, reason("model_aot_G6.litertlm", "Google tensor g5"))
    assertEquals(UnsupportedReason.OtherHardware, reason("model_aot_G5.litertlm", "QTI sm8650 pineapple qcom"))
    // Without a clue, only a phone with an NPU that OlliteRT supports can run it.
    assertNull(reason("model_aot.litertlm", "QTI sm8650 pineapple qcom"))
    assertNull(reason("model_aot.litertlm", "Mediatek mt6991"))
    assertEquals(UnsupportedReason.OtherHardware, reason("model_aot.litertlm", "Samsung s5e9965"))
  }

  @Test fun fileIsNotListedBeforeItsCheckIsDone() {
    val checked = RepositoryFileVariant("a.litertlm", 10, tensorG5)
    val pending = RepositoryFileVariant("b.litertlm", 10)
    val files = listOf(checked, pending)
    assertTrue(listableFiles(files, emptySet(), waitForAll = true).isEmpty())
    assertEquals(listOf(checked), listableFiles(files, emptySet(), waitForAll = false))
    // An imported file that left the repository has no check, so the list must not wait for it.
    assertEquals(files, listableFiles(files, setOf(pending.path), waitForAll = true))
  }

  @Test fun filenameDecidesNpuOnlyUntilContentsAreKnown() {
    val named = RepositoryFileVariant("model_Google_Tensor_G5.litertlm", 10)
    assertTrue(named.needsNpu)
    assertTrue(named.copy(target = ModelFileTarget.Unknown).needsNpu)
    assertFalse(named.copy(target = ModelFileTarget.Portable()).needsNpu)
    assertTrue(RepositoryFileVariant("model.litertlm", 10, tensorG5).needsNpu)
    assertFalse(RepositoryFileVariant("model.litertlm", 10).needsNpu)
  }

  @Test fun failedCheckIsUnknownAndDoesNotStopTheOthers() = runTest(dispatcher) {
    val vm = viewModel { url -> if ("broken" in url) throw IOException("offline") else tensorG5 }
    vm.open(HuggingFaceModel("author/model"))
    advanceUntilIdle()
    assertEquals(mapOf("broken.litertlm" to ModelFileTarget.Unknown, "good.litertlm" to tensorG5), vm.state.value.fileTargets)
  }

  @Test fun closingDetailsDropsPendingChecks() = runTest(dispatcher) {
    var reads = 0
    lateinit var vm: HuggingFaceExploreViewModel
    vm = viewModel { reads++; vm.closeDetails(); tensorG5 }
    vm.open(HuggingFaceModel("author/model"))
    advanceUntilIdle()
    assertEquals(1, reads)
    assertNull(vm.state.value.details)
    assertTrue(vm.state.value.fileTargets.isEmpty())
  }

  private fun viewModel(readFileTarget: (String) -> ModelFileTarget): HuggingFaceExploreViewModel {
    val initial = HuggingFaceSearchProgress(emptyList(), null)
    val details = HuggingFaceModel(
      "author/model", sha = "a".repeat(40),
      siblings = listOf(HuggingFaceFile("broken.litertlm", 10), HuggingFaceFile("good.litertlm", 10)),
    )
    val catalog = mockk<HuggingFaceCatalog> {
      every { initialSearch(any(), any()) } returns initial
      every { searchPage(any(), any()) } returns initial
      every { details(any(), any(), any()) } returns details
    }
    val preferences = mockk<PreferencesRepository> { every { getHfToken() } returns "" }
    return HuggingFaceExploreViewModel(mockk<Context>(relaxed = true), preferences, catalog, dispatcher, readFileTarget = readFileTarget)
  }
}
