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

package com.ollitert.llm.server.runtime.npu

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NpuRuntimeTest {
  /** LiteRT loads the first library in the folder, so a second or a missing one breaks the NPU. */
  @Test fun eachChipMakerGetsOnlyItsOwnLibrary() {
    assumeTrue("The APK holds NPU libraries only for ARM64", Build.SUPPORTED_ABIS.first() == "arm64-v8a")
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    for ((soc, name) in listOf("mt6991" to "libLiteRtDispatch_MediaTek.so", "tensor g5" to "libLiteRtDispatch_GoogleTensor.so")) {
      val files = File(NpuRuntime.bundledLibraryDir(context, soc)).listFiles().orEmpty().toList()
      assertEquals(listOf(name), files.map { it.name })
      System.load(files.single().path)
    }
  }
}
