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

package com.ollitert.llm.server.runtime

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelFileHeaderTest {
  @get:Rule val folder = TemporaryFolder()

  @Test
  fun findsNpuBuildStampOnlyInItsOwnPart() {
    // Moves the start of the embedder close to the main part, so that a small file has both.
    val mainStart = ModelFileHeader.partRange(QWEN_HEADER, MAIN_PART)!!.first
    val embedderStart = mainStart + 100_000
    val header = ByteBuffer.wrap(QWEN_HEADER.copyOf()).order(ByteOrder.LITTLE_ENDIAN).apply {
      val oldStart = ModelFileHeader.partRange(QWEN_HEADER, EMBEDDER)!!.first
      putLong((0..limit() - Long.SIZE_BYTES).single { getLong(it) == oldStart }, embedderStart)
    }.array()
    val model = File(folder.root, "model.litertlm").apply { writeBytes(header) }
    assertFalse("file ends before the part", ModelFileHeader.isCompiledForNpu(model, MAIN_PART))

    RandomAccessFile(model, "rw").use {
      it.setLength(embedderStart + 100_000)
      it.seek(mainStart + 2_000)
      it.write("LiteRtStamp".toByteArray())
    }

    assertTrue(ModelFileHeader.isCompiledForNpu(model, MAIN_PART))
    assertFalse(ModelFileHeader.isCompiledForNpu(model, EMBEDDER))
    assertFalse("model has no vision part", ModelFileHeader.isCompiledForNpu(model, ModelFileHeader.VISION_PART_TYPE))
  }

  private companion object {
    const val MAIN_PART = "tf_lite_prefill_decode"
    const val EMBEDDER = "tf_lite_embedder"
  }
}
