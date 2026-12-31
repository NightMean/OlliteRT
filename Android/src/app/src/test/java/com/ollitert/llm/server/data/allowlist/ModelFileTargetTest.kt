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

import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.Voice
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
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

  @Test fun findsLargestContextSizeInAnySection() {
    val stamped = ModelFileSection(110_000, 200_000, TFLITE_SECTION, tensorG5)
    val withCache = { type: Int -> ModelFileSection(16_384, 100_000, type, cacheSizes = listOf(640, 4_096, 1_024)) }
    assertEquals(tensorG5.copy(contextTokens = 4_096), readModelFileTarget(reader(modelFile(withCache(TFLITE_SECTION), stamped))))
    assertEquals(tensorG5.copy(contextTokens = 4_096), readModelFileTarget(reader(modelFile(stamped, withCache(TFLITE_SECTION)))))
    // Without a chip, the user chooses the context size.
    assertEquals(ModelFileTarget.Portable(), readModelFileTarget(reader(modelFile(withCache(TFLITE_SECTION)))))
  }

  @Test fun keepsTheChipWhenTheContextSizeCannotBeRead() {
    val file = modelFile(ModelFileSection(16_384, 100_000, TFLITE_SECTION, tensorG5), ModelFileSection(110_000, 200_000, TFLITE_SECTION))
    assertEquals(tensorG5, readModelFileTarget { offset, length ->
      if (offset >= 110_000) throw IOException("connection lost")
      reader(file)(offset, length)
    })
  }

  @Test fun reportsPortableOnlyWhenNoTfliteSectionHasAStamp() {
    // A tokenizer can contain any text, so only TFLite sections decide.
    val file = modelFile(ModelFileSection(16_384, 30_000, 4, tensorG5), ModelFileSection(110_000, 200_000, TFLITE_SECTION))
    assertEquals(ModelFileTarget.Portable(), readModelFileTarget(reader(file)))
  }

  @Test fun readsTheSuggestedContextSizeOfAPortableFile() {
    val model = ModelFileSection(16_384, 100_000, TFLITE_SECTION)
    fun target(metadata: ByteArray, read: (ByteArray) -> (Long, Int) -> ByteArray = ::reader) =
      readModelFileTarget(read(modelFile(model, ModelFileSection(110_000, 110_000 + metadata.size, METADATA_SECTION, content = metadata))))
    // Field 2 with two bytes of text comes before field 5, which holds 8,192.
    val metadata = byteArrayOf(0x12, 2, 0x28, 1, 0x28, 0x80.toByte(), 0x40)
    assertEquals(ModelFileTarget.Portable(8_192), target(metadata))
    // The size is only a suggestion, so a file without a usable one is still portable.
    assertEquals(ModelFileTarget.Portable(), target(byteArrayOf(0x28, 0)))
    assertEquals(ModelFileTarget.Portable(), target(byteArrayOf(0x12, 100, 1)))
    assertEquals(ModelFileTarget.Portable(), target(metadata) { file ->
      { offset, length -> if (offset == 110_000L) throw IOException("connection lost") else reader(file)(offset, length) }
    })
  }

  @Test fun npuCodeWithoutAStampIsNotReportedAsPortable() {
    val file = modelFile(
      ModelFileSection(16_384, 100_000, TFLITE_SECTION, cacheSizes = listOf(4_096)),
      ModelFileSection(110_000, 200_000, TFLITE_SECTION, content = "DISPATCH_OP".toByteArray()),
    )
    assertEquals(ModelFileTarget.UnnamedChip(4_096), readModelFileTarget(reader(file)))
  }

  // The parts of a real file: a table of the words, the text encoder, and an encoder for images.
  private val wordTable = ModelSignature(listOf("token_ids" to listOf(1, 1)), listOf("embeddings" to listOf(1, 1, 512)))
  private val imageEncoder = ModelSignature(listOf("images" to listOf(1, 280, 768)), listOf("mask" to listOf(1, 280)))
  private fun textEncoder(vararg sizes: Int, vector: Int = 768) = sizes.map { size ->
    ModelSignature(listOf("input_mask" to listOf(1, size), "embeddings" to listOf(1, size, 512)), listOf("encodings" to listOf(1, vector)))
  }
  private fun embeddingFile(type: Byte, encoder: List<ModelSignature>, stamp: ModelFileTarget.Compiled? = null) = modelFile(
    // Field 1 of the metadata holds an empty message whose field number is the model type.
    ModelFileSection(16_384, 16_388, EMBEDDING_METADATA_SECTION, content = byteArrayOf(0x0a, 2, type, 0)),
    ModelFileSection(20_000, 40_000, TFLITE_SECTION, signatures = listOf(wordTable)),
    ModelFileSection(40_000, 60_000, TFLITE_SECTION, signatures = listOf(imageEncoder)),
    ModelFileSection(110_000, 200_000, TFLITE_SECTION, stamp, signatures = encoder),
  )

  @Test fun readsTheSizesOfAnEmbeddingModel() {
    val encoder = textEncoder(1_024, 128, 2_048)
    val sizes = EmbeddingSizes(listOf(128, 1_024, 2_048), listOf(128, 256, 512, 768))
    assertEquals(ModelFileTarget.Portable(content = ModelFileContent.Embedding(sizes)), readModelFileTarget(reader(embeddingFile(0x12, encoder))))
    assertEquals(tensorG5.copy(content = ModelFileContent.Embedding(sizes)), readModelFileTarget(reader(embeddingFile(0x12, encoder, tensorG5))))
    // Only EmbeddingGemma 2 is known to support smaller vectors.
    assertEquals(
      EmbeddingSizes(listOf(512), listOf(384)),
      readModelFileTarget(reader(embeddingFile(0x0a, textEncoder(512, vector = 384)))).embedding,
    )
  }

  @Test fun embeddingModelIsRecognizedWhenItsSizesCannotBeRead() {
    assertEquals(EmbeddingSizes(), readModelFileTarget(reader(embeddingFile(0x12, emptyList()))).embedding)
    var encoderReads = 0
    val file = embeddingFile(0x12, textEncoder(128))
    // The first read of the encoder decides the hardware. The connection ends after it.
    val target = readModelFileTarget { offset, length ->
      if (offset == 110_000L && ++encoderReads > 1) throw IOException("connection lost")
      reader(file)(offset, length)
    }
    assertEquals(ModelFileTarget.Portable(content = ModelFileContent.Embedding(EmbeddingSizes())), target)
  }

  @Test fun recognizesSpeechModels() {
    fun content(vararg sections: ModelFileSection) = readModelFileTarget(reader(modelFile(*sections))).content
    val tflite = ModelFileSection(20_000, 40_000, TFLITE_SECTION)
    // An LLM that writes down speech also has the metadata of a chat model.
    assertEquals(ModelFileContent.SpeechToText(hasChatModel = true), content(ModelFileSection(16_384, 16_388, 9), ModelFileSection(16_390, 16_394, METADATA_SECTION), tflite))
    assertEquals(ModelFileContent.SpeechToText(hasChatModel = false), content(ModelFileSection(16_384, 16_388, 11), tflite))
    // PocketTTS runs without TFLite, and its metadata is empty.
    assertEquals(ModelFileContent.TextToSpeech(emptyList()), content(ModelFileSection(16_384, 16_384, 10)))
  }

  @Test fun readsTheVoicesFromTheHeaderOfARealFile() {
    // The app reads the start of each section too. It has no build stamp, so zeros can replace it.
    val target = readModelFileTarget { offset, length -> ByteArray(length) { PHONON_HEADER.getOrElse(offset.toInt() + it) { 0 } } }
    assertEquals(listOf("freya", "claire", "lukas", "sofia", "lucas").sorted(), target.voices.map { it.id }.sorted())
  }

  @Test fun startsOnlyFilesThatCanRunAsTheirSavedType() {
    val speechWithLlm = ModelFileContent.SpeechToText(hasChatModel = true)
    assertTrue(speechWithLlm.canRunAs(ModelType.SPEECH_TO_TEXT))
    assertTrue(speechWithLlm.canRunAs(ModelType.CHAT))
    assertFalse(ModelFileContent.SpeechToText(hasChatModel = false).canRunAs(ModelType.CHAT))
    assertFalse(ModelFileContent.Embedding(EmbeddingSizes()).canRunAs(ModelType.CHAT))
    assertTrue(ModelFileContent.TextToSpeech(emptyList()).canRunAs(ModelType.TEXT_TO_SPEECH))
  }

  @Test fun findsTheVoicesAmongTheOtherDataOfAFile() {
    val kokoro = listOf("en-lexicon", "zh-t2s", "it-textnorm", "af_heart", "zm_yunxi", "bf_emma")
    assertEquals(listOf(Voice("af_heart", "en-US"), Voice("zm_yunxi", "zh-CN"), Voice("bf_emma", "en-GB")), voicesOf(kokoro))
    val pocket = listOf("pocket_tts_weights", "sp_tokenizer_fr", "alba", "estelle", "lola", "somebody_new")
    assertEquals(listOf("alba", "somebody_new"), voicesOf(pocket).map { it.id })
    assertEquals(listOf("alba", "estelle", "somebody_new"), voicesOf(pocket + "pocket_tts_weights_fr").map { it.id })
    assertEquals(listOf(Voice("freya", "en-US")), voicesOf(listOf("phonon_weights", "freya")))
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

  @Test fun aHugeCountInADamagedFileDoesNotUseUpTheMemory() {
    val signature = ModelSignature(listOf("tokens" to listOf(1, 256)), listOf("vector" to listOf(1, 768)))
    val begin = 16_384
    val file = modelFile(
      ModelFileSection(begin, Int.MAX_VALUE, TFLITE_SECTION, signatures = listOf(signature)),
      ModelFileSection(100_000, 100_010, EMBEDDING_METADATA_SECTION),
    )
    val bytes = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)
    // The field with the subgraphs, and from there the number of subgraphs.
    val model = begin + bytes.getInt(begin)
    val field = model + bytes.getShort(model - bytes.getInt(model) + 4 + 2 * 2)
    val count = field + bytes.getInt(field)
    assertEquals(1, bytes.getInt(count))
    bytes.putInt(count, 500_000_000)

    assertEquals(EmbeddingSizes(), readModelFileTarget(reader(file)).embedding)
  }

  @Test fun onlyMatchingChipIsSupported() {
    assertTrue(tensorG5.runsOn("tensor g5"))
    assertFalse(tensorG5.runsOn("tensor g6"))
    assertFalse(tensorG5.runsOn("unknown"))
    assertTrue(ModelFileTarget.Compiled("MediaTek", "MT6991").runsOn("mt6991"))
    assertFalse(ModelFileTarget.Compiled("MediaTek", "MT6991").runsOn("mt6993"))
    // LiteRT cannot use the NPU of this chip.
    assertFalse(ModelFileTarget.Compiled("MediaTek", "MT6886").runsOn("mt6886"))
    // OlliteRT has no NPU runtime for other chip makers, even when the chip is the same.
    assertFalse(ModelFileTarget.Compiled("Samsung", "E9965").runsOn("e9965"))
  }

  @Test fun qualcommFileRunsOnChipsWithTheSameHexagonVersionAndEnoughMemory() {
    fun runs(fileChip: String, phone: String) = ModelFileTarget.Compiled("Qualcomm", fileChip).runsOn(phone)
    assertTrue(runs("SM8750", "sm8750"))
    assertTrue(runs("QCS8275", "sm8650"))
    assertFalse(runs("SM8650", "sm8750"))
    assertTrue(runs("SM8635", "sm8550"))
    assertFalse(runs("SM8550", "sm8635"))
    // Older Hexagon versions have no LLM support, even when the chip is the same.
    assertFalse(runs("SM8450", "sm8450"))
    assertFalse(runs("SM8650", "tensor g5"))
  }

  @Test fun chipNamesAreReadable() {
    assertEquals("Tensor G5", tensorG5.displayName)
    assertEquals("Tensor G5", chipDisplayName("tensor g5"))
    assertEquals("Snapdragon 8 Gen 3", chipDisplayName("sm8650"))
    assertEquals("Snapdragon 8 Elite", ModelFileTarget.Compiled("Qualcomm", "SM8750").displayName)
    assertEquals("Qualcomm QCS8275", ModelFileTarget.Compiled("Qualcomm", "QCS8275").displayName)
    assertEquals("Dimensity 9400", ModelFileTarget.Compiled("MediaTek", "MT6991").displayName)
    assertEquals("MediaTek MT6886", ModelFileTarget.Compiled("MediaTek", "MT6886").displayName)
    assertEquals("Intel LNL", ModelFileTarget.Compiled("IntelOpenVINO", "LNL").displayName)
    assertEquals("Apple Silicon", ModelFileTarget.Compiled("Apple", "APPLE_SILICON").displayName)
  }

  private fun reader(file: ByteArray) = { offset: Long, length: Int ->
    file.copyOfRange(offset.toInt(), minOf(file.size, offset.toInt() + length))
  }
}

/** The first bytes of the published file `phonon_int8.litertlm`. */
private val PHONON_HEADER = Base64.getDecoder().decode(
    "TElURVJUTE0BAAAAAAAAAAAAAAAAAAAAqAMAAAAAAAAQAAAAAAAAAAgADAAEAAgACAAAABADAAAEAAAAvvz//wQAAAAJAAAA4AIAALQCAABEAgAA2AEAAHQB" +
    "AAAYAQAAvAAAAGAAAAAEAAAA5P3//wAAAAEYAAAAAMAuBQAAAAAAqDIFAAAAAAAAAAABAAAABAAAAD79//8AAAAJCAAAABAAAAAEAAAAbmFtZQAAAAAy/f//" +
    "BAAAAAUAAABsdWNhcwAAADz+//8AAAABGAAAAADAKgUAAAAAAKguBQAAAAAAAAAAAQAAAAQAAACW/f//AAAACQgAAAAQAAAABAAAAG5hbWUAAAAAiv3//wQA" +
    "AAAFAAAAc29maWEAAACU/v//AAAAARgAAAAAwCYFAAAAAACoKgUAAAAAAAAAAAEAAAAEAAAA7v3//wAAAAkIAAAAEAAAAAQAAABuYW1lAAAAAOL9//8EAAAA" +
    "BQAAAGx1a2FzAAAA7P7//wAAAAEYAAAAAMAiBQAAAAAAqCYFAAAAAAAAAAABAAAABAAAAEb+//8AAAAJCAAAABAAAAAEAAAAbmFtZQAAAAA6/v//BAAAAAYA" +
    "AABjbGFpcmUAAKz///8AAAABFAAAAADAHgUAAAAAAKgiBQAAAAABAAAABAAAAJr+//8AAAAJCAAAABAAAAAEAAAAbmFtZQAAAACO/v//BAAAAAUAAABmcmV5" +
    "YQAAAAwAHAAIAAwAFAAHAAwAAAAAAAABFAAAAACAfgAAAAAAN5AeBQAAAAABAAAABAAAAPr+//8AAAAJCAAAABAAAAAEAAAAbmFtZQAAAADu/v//BAAAAA4A" +
    "AABwaG9ub25fd2VpZ2h0cwAADAAgAAgADAAUAAcADAAAAAAAAAMYAAAAAEABAAAAAABESn4AAAAAAAAAAAABAAAABAAAAGb///8AAAAJCAAAABQAAAAKAAAA" +
    "bW9kZWxfdHlwZQAAXv///wQAAAAWAAAAdGZfbGl0ZV90ZXh0X2VtYmVkZGluZwAA5P///wAAAAQAQAAAAAAAABU+AQAAAAAAAAAAAAwAHAAAAAgAEAAHAAwA" +
    "AAAAAAAKAEAAAAAAAAAAQAAAAAAAAAAAAADG////BAAAAAEAAAAQAAAAAAAKABAACAAHAAwACgAAAAAAAAkIAAAAGAAAAAYAAABhdXRob3IAAAAABgAIAAQA" +
    "BgAAAAQAAAAUAAAATWVkaWFQaXBlIEF1ZGlvIFRlYW0AAAAA",
)
