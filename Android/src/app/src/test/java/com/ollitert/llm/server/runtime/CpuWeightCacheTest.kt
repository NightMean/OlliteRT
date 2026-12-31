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
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The first 656 bytes of the Qwen2-0.5B model. It has an embedder of 140 MB next to the main part. */
internal val QWEN_HEADER: ByteArray = Base64.getDecoder().decode(
  "TElURVJUTE0BAAAABQAAAAAAAAAAAAAAkAIAAAAAAAAQAAAAAAAAAAgADAAIAAQACAAAAAgAAABMAQAA0v3//wQAAAAEAAAAGAEA" +
  "AOQAAAB4AAAABAAAAJz///8AAAADsDOWJgAAAAAAQEEeAAAAAAQAAAABAAAABAAAAIb+//8MAAAAAAAACSQAAAAi/v//BAAAABAA" +
  "AAB0Zl9saXRlX2VtYmVkZGVyAAAAAAoAAABtb2RlbF90eXBlAAAMABwAGAAQAAgABwAMAAAAAAAAA1AjQR4AAAAAAEAhAAAAAAAE" +
  "AAAAAQAAAAQAAAD2/v//DAAAAAAAAAkoAAAAkv7//wQAAAAWAAAAdGZfbGl0ZV9wcmVmaWxsX2RlY29kZQAACgAAAG1vZGVsX3R5" +
  "cGUAANz///8AAAAG2i4hAAAAAAAAgAAAAAAAAAAAAAAEAAAAAAAAAAwAIAAcABAACAAHAAwAAAAAAAAFZEEAAAAAAAAAQAAAAAAA" +
  "AAAAAAAEAAAAAAAAABr///8EAAAAAwAAAMgAAABsAAAABAAAAKb///8MAAAAAAAACTQAAABC////BAAAACAAAAAyMDI2LTA2LTI2" +
  "VDEwOjI4OjA4LjEzMTkyMiswMDowMAAAAAASAAAAY3JlYXRpb25fdGltZXN0YW1wAAAAAAoAEAAMAAsABAAKAAAADAAAAAAAAAk4" +
  "AAAApv///wQAAAAkAAAAMzAyZDYzNzItNzYwOC00Yzc4LThiMDctMjQxNWM3MjhmNjc0AAAAAAQAAAB1dWlkAAAKABIADAALAAQA" +
  "CgAAABQAAAAAAAAJIAAAAAAABgAIAAQABgAAAAQAAAAEAAAAT0RNTAAAAAAHAAAAQXV0aG9ycwA=",
)

class CpuWeightCacheTest {
  @get:Rule val folder = TemporaryFolder()

  @Test
  fun readsMainPartWithoutEmbedder() {
    assertEquals(505_406_288L, CpuWeightCache.mainPartBytes(QWEN_HEADER))
  }

  @Test
  fun subtractsExistingCacheOfSameModelFile() {
    val model = File(folder.root, "model.litertlm").apply {
      writeBytes(QWEN_HEADER)
      setLastModified(1_798_262_849_000)
    }
    assertEquals(505_406_288L, CpuWeightCache.missingBytes(model, folder.root))

    File(folder.root, "model.litertlm_1798262849_656.xnnpack_cache").writeBytes(ByteArray(288))

    assertEquals(505_406_000L, CpuWeightCache.missingBytes(model, folder.root))
  }

  @Test
  fun readsMainPartOfAnEmbeddingModel() {
    val model = File(folder.root, "model.litertlm").apply {
      writeBytes(QWEN_HEADER.withTextEncoder())
      setLastModified(1_798_262_849_000)
    }
    File(folder.root, "model.litertlm_1798262849_656.text_encoder.xnnpack_cache").writeBytes(ByteArray(288))

    assertEquals(505_406_000L, CpuWeightCache.missingBytes(model, folder.root))
  }

  @Test
  fun aSpeechModelNeedsSpaceForAllItsParts() {
    val model = File(folder.root, "speech.litertlm").apply { writeBytes(QWEN_HEADER) }
    val caches = folder.newFolder("caches")
    val all = checkNotNull(CpuWeightCache.missingSpeechBytes(model, caches))
    val parts = listOf("tf_lite_prefill_decode", "tf_lite_embedder").sumOf { type ->
      checkNotNull(ModelFileHeader.partRange(QWEN_HEADER, type)).let { it.last + 1 - it.first }
    }
    assertEquals(parts, all)

    File(caches, "a.xnnpack_cache").writeBytes(ByteArray(200))
    File(caches, "b.xnnpack_cache").writeBytes(ByteArray(88))
    File(caches, "a_mldrift_weight_cache.bin").writeBytes(ByteArray(500))

    assertEquals(all - 288, CpuWeightCache.missingSpeechBytes(model, caches))
  }

  /** The main part gets the name that it has in an embedding model. */
  private fun ByteArray.withTextEncoder(): ByteArray {
    val name = "tf_lite_text_encoder"
    val start = String(this, Charsets.ISO_8859_1).indexOf("tf_lite_prefill_decode")
    return copyOf().also {
      name.toByteArray().copyInto(it, start)
      it[start - Int.SIZE_BYTES] = name.length.toByte()
    }
  }

  @Test
  fun returnsNullForDamagedOrOtherFiles() {
    assertNull(CpuWeightCache.mainPartBytes(ByteArray(656)))
    assertNull(ModelFileHeader.tfliteBytes(ByteArray(656)))
    for (size in 8 until QWEN_HEADER.size step 8) CpuWeightCache.mainPartBytes(QWEN_HEADER.copyOf(size))
    for (index in 32 until QWEN_HEADER.size) {
      val damaged = QWEN_HEADER.copyOf().also { it[index] = 0x7f }
      CpuWeightCache.mainPartBytes(damaged)
      ModelFileHeader.tfliteBytes(damaged)
    }
  }
}
