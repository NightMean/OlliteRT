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
package com.ollitert.llm.server.data.allowlist

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelFileTargetTest {
  private val tensorG5 = ModelFileTarget.Compiled("Google", "Tensor_G5")

  @Test fun findsChipInFirstSectionWithOneRead() {
    val file = modelFile(ModelFileSection(16_384, 90_000, TFLITE_SECTION, tensorG5))
    var reads = 0
    assertEquals(tensorG5, readModelFileTarget { offset, length -> reads++; reader(file)(offset, length) })
    assertEquals(1, reads)
  }

  @Test fun findsChipWhenOnlyALaterSectionIsCompiled() {
    val chip = ModelFileTarget.Compiled("Qualcomm", "QCS8275")
    val file = modelFile(ModelFileSection(16_384, 100_000, TFLITE_SECTION), ModelFileSection(110_000, 200_000, TFLITE_SECTION, chip))
    assertEquals(chip, readModelFileTarget(reader(file)))
  }

  @Test fun reportsPortableOnlyWhenNoTfliteSectionHasAStamp() {
    // A tokenizer can contain any text, so only TFLite sections decide.
    val file = modelFile(ModelFileSection(16_384, 30_000, 4, tensorG5), ModelFileSection(110_000, 200_000, TFLITE_SECTION))
    assertEquals(ModelFileTarget.Portable, readModelFileTarget(reader(file)))
  }

  @Test fun cutOffSectionIsNotReportedAsPortable() {
    val file = modelFile(ModelFileSection(16_384, 100_000, TFLITE_SECTION), ModelFileSection(110_000, 200_000, TFLITE_SECTION)).copyOf(111_000)
    assertThrows(IOException::class.java) { readModelFileTarget(reader(file)) }
  }

  @Test fun rejectsFilesThatCannotBeChecked() {
    val valid = modelFile(ModelFileSection(16_384, 90_000, TFLITE_SECTION))
    val badHeaderEnd = valid.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putLong(24, Long.MAX_VALUE) }
    val badOffset = valid.copyOf().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(32, Int.MAX_VALUE) }
    val stampWithoutChip = valid.copyOf().also { "LiteRtStamp".toByteArray().copyInto(it, 20_000) }
    val noTflite = modelFile(ModelFileSection(16_384, 90_000, 4))
    listOf("<html>".toByteArray(), ByteArray(64), badHeaderEnd, badOffset, stampWithoutChip, noTflite).forEach { file ->
      assertThrows(IOException::class.java) { readModelFileTarget(reader(file)) }
    }
  }

  @Test fun onlyMatchingGoogleChipIsSupported() {
    assertTrue(tensorG5.runsOn("tensor g5"))
    assertFalse(tensorG5.runsOn("tensor g6"))
    assertFalse(tensorG5.runsOn("unknown"))
    // OlliteRT has no NPU runtime for other chip makers, even when the chip is the same.
    assertFalse(ModelFileTarget.Compiled("Qualcomm", "SM8750").runsOn("sm8750"))
  }

  @Test fun chipNamesAreReadable() {
    assertEquals("Tensor G5", tensorG5.displayName)
    assertEquals("Tensor G5", chipDisplayName("tensor g5"))
    assertEquals("Qualcomm QCS8275", ModelFileTarget.Compiled("Qualcomm", "QCS8275").displayName)
    assertEquals("Intel LNL", ModelFileTarget.Compiled("IntelOpenVINO", "LNL").displayName)
    assertEquals("Apple Silicon", ModelFileTarget.Compiled("Apple", "APPLE_SILICON").displayName)
  }

  private fun reader(file: ByteArray) = { offset: Long, length: Int ->
    file.copyOfRange(offset.toInt(), minOf(file.size, offset.toInt() + length))
  }
}
