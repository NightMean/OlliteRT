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

import com.google.protobuf.CodedInputStream
import com.ollitert.llm.server.common.chipProductNameOf
import com.ollitert.llm.server.common.hasMediaTekNpu
import com.ollitert.llm.server.common.hexagonNpuOf
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.knownVoiceLanguage
import com.ollitert.llm.server.data.prefs.MIN_MAX_TOKENS
import com.ollitert.llm.server.diagnostics.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale

/** What a model file does, according to its own sections. */
internal sealed interface ModelFileContent {
  data object Chat : ModelFileContent
  data class Embedding(val sizes: EmbeddingSizes) : ModelFileContent
  /** @property hasChatModel the file has an LLM, which can also run as a chat model with audio */
  data class SpeechToText(val hasChatModel: Boolean) : ModelFileContent
  data class TextToSpeech(val voices: List<Voice>) : ModelFileContent
}

/** The hardware a model file was built for, according to the file's own contents. */
internal sealed interface ModelFileTarget {
  /** Null for a file that could not be checked. */
  val content: ModelFileContent?

  /**
   * The file contains no compiled NPU code, so it runs on the GPU or CPU. [suggestedContextTokens]
   * is the default context size that its author chose. The model can support a larger one.
   */
  data class Portable(
    val suggestedContextTokens: Int? = null,
    override val content: ModelFileContent = ModelFileContent.Chat,
  ) : ModelFileTarget

  /**
   * The file contains compiled NPU code, so it cannot run on the GPU or CPU. [contextTokens] is the
   * context size that the code was compiled for, or null if the file does not show it.
   */
  sealed interface NpuOnly : ModelFileTarget {
    val contextTokens: Int?
  }

  /** NPU code that only runs on [chip]. */
  data class Compiled(
    val manufacturer: String,
    val chip: String,
    override val contextTokens: Int? = null,
    override val content: ModelFileContent = ModelFileContent.Chat,
  ) : NpuOnly

  /** NPU code for a chip that the file does not name. */
  data class UnnamedChip(
    override val contextTokens: Int? = null,
    override val content: ModelFileContent = ModelFileContent.Chat,
  ) : NpuOnly

  /** The file could not be checked. */
  data object Unknown : ModelFileTarget {
    override val content: ModelFileContent? = null
  }
}

internal val ModelFileContent.type: ModelType
  get() = when (this) {
    ModelFileContent.Chat -> ModelType.CHAT
    is ModelFileContent.Embedding -> ModelType.EMBEDDING
    is ModelFileContent.SpeechToText -> ModelType.SPEECH_TO_TEXT
    is ModelFileContent.TextToSpeech -> ModelType.TEXT_TO_SPEECH
  }

/** False if this file is saved as a type that it does not have, so that it could never start. */
internal fun ModelFileContent.canRunAs(savedType: ModelType): Boolean = when (this) {
  // The file says too little to be sure.
  ModelFileContent.Chat -> true
  is ModelFileContent.SpeechToText -> savedType == type || (hasChatModel && savedType == ModelType.CHAT)
  is ModelFileContent.Embedding, is ModelFileContent.TextToSpeech -> savedType == type
}

internal val ModelFileTarget.voices: List<Voice> get() = (content as? ModelFileContent.TextToSpeech)?.voices.orEmpty()

internal val ModelFileTarget.embedding: EmbeddingSizes? get() = (content as? ModelFileContent.Embedding)?.sizes

/** Checks which chip a file on this phone needs. */
internal fun readModelFileTarget(file: FileChannel): ModelFileTarget = readModelFileTarget { offset, length ->
  val buffer = ByteBuffer.allocate(length)
  while (buffer.hasRemaining() && file.read(buffer, offset + buffer.position()) >= 0) Unit
  buffer.array().copyOf(buffer.position())
}

private const val TAG = "OlliteRT.ModelFile"
private const val HEAD_BYTES = 64 * 1024
private const val SECTION_SAMPLE_BYTES = 48 * 1024
private const val MAX_HEADER_BYTES = 1024 * 1024
/** Kokoro has a section for each voice and each dictionary, 69 in total. */
private const val MAX_SECTIONS = 512
private const val MAX_SECTION_ITEMS = 64
private const val HEADER_END_OFFSET = 24
private const val HEADER_START = 32
private const val TFLITE_SECTION = 3
private const val METADATA_SECTION = 5
/** Only embedding models have this section. */
private const val EMBEDDING_METADATA_SECTION = 8
/** Only speech-to-text models have one of these: with an LLM, or with a decoder of their own. */
private val SPEECH_TO_TEXT_METADATA_SECTIONS = listOf(9, 11)
private const val TEXT_TO_SPEECH_METADATA_SECTION = 10
/** Raw data with a name: voices, dictionaries, and weights. */
private const val DATA_SECTION = 1
private const val VOICE_KEY = "name"
/** PocketTTS keeps the weights of each language apart from the voices that need them. */
private const val POCKET_TTS_WEIGHTS = "pocket_tts_weights"
private const val METADATA_SAMPLE_BYTES = 64 * 1024
/** Protobuf tag of `int32 max_num_tokens = 5` in LiteRT-LM's `LlmMetadata`. */
private const val MAX_NUM_TOKENS_TAG = 5 shl 3
/** Protobuf tag of the message field `embedding_model_type = 1` in LiteRT-LM's `EmbeddingMetadata`. */
private const val EMBEDDING_MODEL_TYPE_TAG = (1 shl 3) or 2
/** Protobuf tag of the message field `embedding_gemma_v2 = 2` in the model type. */
private const val EMBEDDING_GEMMA_V2_TAG = (2 shl 3) or 2
/** EmbeddingGemma 2 is trained so that the first numbers of its vector also work as a smaller vector. */
private val EMBEDDING_GEMMA_V2_VECTOR_SIZES = listOf(128, 256, 512, 768)
private const val STAMP_MANUFACTURER_BYTES = 125
private const val STAMP_CHIP_BYTES = 125
private val FILE_MAGIC = "LITERTLM".toByteArray(Charsets.US_ASCII)
private val KV_CACHE_NAME = "kv_cache_".toByteArray(Charsets.US_ASCII)
private val STAMP_NAME = "LiteRtStamp".toByteArray(Charsets.US_ASCII)
/** The operator that passes compiled code to the NPU. Files for the GPU or CPU do not have it. */
private val NPU_OPERATOR_NAME = "DISPATCH_OP".toByteArray(Charsets.US_ASCII)

/**
 * Finds the chip a `.litertlm` file was compiled for without downloading the whole file.
 *
 * The file header lists the position of each section but does not name a chip. NPU compilers
 * instead add a LiteRT build stamp near the start of each TFLite section they compile, and a file
 * can also hold sections that were left uncompiled. Every TFLite section must therefore be
 * sampled before the file can be called portable. Some published NPU files have no stamp, so the
 * NPU operator is also checked.
 *
 * [read] returns the bytes at an offset, and may return fewer only at the end of the file.
 */
internal fun readModelFileTarget(read: (offset: Long, length: Int) -> ByteArray): ModelFileTarget {
  val head = read(0, HEAD_BYTES)
  if (head.size < HEADER_START || !head.startsWith(FILE_MAGIC)) throw IOException("Not a LiteRT-LM file")
  val headerEnd = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getLong(HEADER_END_OFFSET)
  if (headerEnd !in (HEADER_START + 1L)..MAX_HEADER_BYTES) throw IOException("Invalid LiteRT-LM header size")
  val header = if (headerEnd <= head.size) head.copyOfRange(HEADER_START, headerEnd.toInt())
    else read(HEADER_START.toLong(), (headerEnd - HEADER_START).toInt())

  val readPart = { start: Long, length: Int ->
    if (start + length <= head.size) head.copyOfRange(start.toInt(), start.toInt() + length) else read(start, length)
  }

  val sections = readSections(header, TFLITE_SECTION)
  val speech = readSpeechContent(header)
  // PocketTTS has only raw weights, which run on the CPU.
  if (sections.isEmpty() && speech == null) throw IOException("LiteRT-LM file has no TFLite section")
  var compiled: ModelFileTarget.Compiled? = null
  var hasNpuCode = false
  var contextTokens: Int? = null
  for (section in sections) {
    val length = minOf(section.last - section.first, SECTION_SAMPLE_BYTES.toLong()).toInt()
    val sample = try {
      readPart(section.first, length)
    } catch (e: IOException) {
      // The chip decides if the file can run, so a failed read after it was found must not hide it.
      if (compiled != null || hasNpuCode) break else throw e
    }
    // A cut-off answer could hide the stamp, so it must not be taken for a portable file.
    if (sample.size < length && compiled == null && !hasNpuCode) throw IOException("LiteRT-LM section is incomplete")
    if (contextTokens == null) contextTokens = findContextTokens(sample)
    if (compiled == null) compiled = findStamp(sample)
    if (compiled == null && !hasNpuCode) hasNpuCode = sample.indexOf(NPU_OPERATOR_NAME) >= 0
    if (compiled != null && contextTokens != null) break
  }
  val content = speech
    ?: readSections(header, EMBEDDING_METADATA_SECTION).firstOrNull()?.let { metadata ->
      ModelFileContent.Embedding(readEmbeddingSizes(metadata, sections, readPart))
    }
    ?: ModelFileContent.Chat
  return when {
    compiled != null -> compiled.copy(contextTokens = contextTokens, content = content)
    hasNpuCode -> ModelFileTarget.UnnamedChip(contextTokens, content)
    else -> ModelFileTarget.Portable(readSuggestedContextTokens(header, readPart), content)
  }
}

private fun readSpeechContent(header: ByteArray): ModelFileContent? = when {
  hasSection(header, TEXT_TO_SPEECH_METADATA_SECTION) -> ModelFileContent.TextToSpeech(voicesOf(readDataNames(header)))
  SPEECH_TO_TEXT_METADATA_SECTIONS.any { hasSection(header, it) } ->
    ModelFileContent.SpeechToText(hasChatModel = hasSection(header, METADATA_SECTION))
  else -> null
}

/** Nothing in the file marks a voice, so this leaves out all other known kinds of data. */
internal fun voicesOf(dataNames: List<String>): List<Voice> = dataNames
  .filter { name -> name.isNotEmpty() && '-' !in name && !name.contains("weights") && !name.startsWith("sp_tokenizer") }
  .map { Voice(it, knownVoiceLanguage(it)) }
  .filter { voice ->
    // The files for one language have the voices of all languages, but these cannot speak.
    POCKET_TTS_WEIGHTS !in dataNames || voice.language.isEmpty() || voice.language.startsWith("en") ||
      "${POCKET_TTS_WEIGHTS}_${voice.language.substringBefore('-')}" in dataNames
  }

/** The value is only a suggestion, so a file without it, or a failed read, must not fail the file check. */
private fun readSuggestedContextTokens(header: ByteArray, readPart: (Long, Int) -> ByteArray): Int? = try {
  readSections(header, METADATA_SECTION).firstOrNull()?.let { section ->
    val length = minOf(section.last - section.first, METADATA_SAMPLE_BYTES.toLong()).toInt()
    val metadata = CodedInputStream.newInstance(readPart(section.first, length))
    var tag = metadata.readTag()
    while (tag != 0 && tag != MAX_NUM_TOKENS_TAG) tag = if (metadata.skipField(tag)) metadata.readTag() else 0
    if (tag == 0) null else metadata.readInt32().takeIf { it > MIN_MAX_TOKENS }
  }
} catch (_: IOException) {
  null
}

/** Reads tables of a FlatBuffer. An invalid position throws [IndexOutOfBoundsException]. */
private class FlatBufferReader(private val size: Int, private val byteAt: (Int) -> Byte) {
  constructor(bytes: ByteArray) : this(bytes.size, bytes::get)

  fun byte(position: Int): Byte = byteAt(position)

  fun short(position: Int): Int =
    ((byteAt(position + 1).toInt() shl 8) or (byteAt(position).toInt() and 0xff)).toShort().toInt()

  fun int(position: Int): Int = (short(position + 2) shl 16) or (short(position) and 0xffff)

  fun long(position: Int): Long = (int(position + 4).toLong() shl 32) or (int(position).toLong() and 0xffff_ffffL)

  fun follow(position: Int) = position + int(position)

  fun field(table: Int, index: Int): Int? {
    val vtable = table - int(table)
    val entry = 4 + 2 * index
    if (entry >= short(vtable)) return null
    return short(vtable + entry).takeIf { it != 0 }?.let { table + it }
  }

  /** Returns the position of each element of a vector field with 4-byte elements. */
  fun elements(table: Int, index: Int, limit: Int = MAX_ELEMENTS): List<Int> {
    val vector = follow(field(table, index) ?: return emptyList())
    val count = int(vector)
    if (count < 0 || count > minOf(limit, (size - vector) / 4)) throw IndexOutOfBoundsException()
    return List(count) { vector + 4 + 4 * it }
  }

  fun tables(table: Int, index: Int, limit: Int = MAX_ELEMENTS): List<Int> = elements(table, index, limit).map(::follow)

  fun hasPrefix(table: Int, index: Int, prefix: ByteArray): Boolean {
    val text = follow(field(table, index) ?: return false)
    return int(text) >= prefix.size && prefix.indices.all { byte(text + 4 + it) == prefix[it] }
  }

  fun text(table: Int, index: Int): String {
    val text = follow(field(table, index) ?: return "")
    val length = int(text)
    if (length !in 0..MAX_NAME_BYTES) throw IndexOutOfBoundsException()
    return String(ByteArray(length) { byte(text + 4 + it) }, Charsets.UTF_8)
  }
}

private const val PAGE_BYTES = 64 * 1024
/** The tables of the known files are on about 20 pages. The limit keeps a damaged file from being read completely. */
private const val MAX_PAGES = 64
private const val MAX_NAME_BYTES = 1024
/** More than the tensors of any known file. A damaged count must not use up the memory. */
private const val MAX_ELEMENTS = 64 * 1024

/** Reads only the needed pages of a section, because its tables can be far apart. */
private class PagedSection(private val section: LongRange, private val readPart: (Long, Int) -> ByteArray) {
  val size: Int = minOf(section.last - section.first, Int.MAX_VALUE.toLong()).toInt()
  private val pages = HashMap<Int, ByteArray>()

  fun byteAt(position: Int): Byte {
    if (position !in 0 until size) throw IndexOutOfBoundsException()
    val index = position / PAGE_BYTES
    val page = pages[index] ?: run {
      if (pages.size == MAX_PAGES) throw IOException("The tables of the LiteRT-LM section are too far apart")
      val start = index * PAGE_BYTES
      readPart(section.first + start, minOf(PAGE_BYTES, size - start)).also { pages[index] = it }
    }
    return page[position % PAGE_BYTES]
  }
}

/** The sizes are only needed for the settings, so a failed read must not hide that this is an embedding model. */
private fun readEmbeddingSizes(
  metadata: LongRange,
  tfliteSections: List<LongRange>,
  readPart: (Long, Int) -> ByteArray,
): EmbeddingSizes = try {
  tfliteSections.firstNotNullOfOrNull { section ->
    val pages = PagedSection(section, readPart)
    findEncoderSizes(FlatBufferReader(pages.size, pages::byteAt))
  }?.let { (maxTokens, vectorSize) ->
    val smaller = if (isEmbeddingGemmaV2(metadata, readPart)) EMBEDDING_GEMMA_V2_VECTOR_SIZES.filter { it < vectorSize } else emptyList()
    EmbeddingSizes(maxTokens, smaller + vectorSize)
  } ?: EmbeddingSizes()
} catch (_: IOException) {
  EmbeddingSizes()
}

private fun isEmbeddingGemmaV2(metadata: LongRange, readPart: (Long, Int) -> ByteArray): Boolean {
  val length = minOf(metadata.last - metadata.first, METADATA_SAMPLE_BYTES.toLong()).toInt()
  val input = CodedInputStream.newInstance(readPart(metadata.first, length))
  var tag = input.readTag()
  while (tag != 0 && tag != EMBEDDING_MODEL_TYPE_TAG) tag = if (input.skipField(tag)) input.readTag() else 0
  return tag != 0 && input.readBytes().newCodedInput().readTag() == EMBEDDING_GEMMA_V2_TAG
}

/**
 * Returns the token sizes and the size of the full vector, or null if this section is not the text
 * encoder. It has one signature for each token size. Other parts of the file, such as the table of
 * the words or the encoder for images, either have no text input or give more than one vector.
 */
private fun findEncoderSizes(reader: FlatBufferReader): Pair<List<Int>, Int>? = try {
  val model = reader.follow(0)
  val subgraphs = reader.tables(model, 2)
  val sizes = reader.tables(model, 7, limit = 256).mapNotNull { signature ->
    val tensors = reader.elements(subgraphs[reader.field(signature, 4)?.let(reader::int) ?: 0], 0)
    fun shapes(field: Int): List<Pair<String, List<Int>>> = reader.tables(signature, field, limit = 1024).map { entry ->
      val tensor = reader.follow(tensors[reader.field(entry, 1)?.let(reader::int) ?: 0])
      reader.text(entry, 0) to reader.elements(tensor, 0, limit = 8).map(reader::int)
    }
    val vector = shapes(1).singleOrNull()?.second?.takeIf { it.size == 2 && it[0] == 1 && it[1] > 1 } ?: return@mapNotNull null
    val text = shapes(0).firstOrNull { (name, shape) -> shape.size in 2..3 && TEXT_INPUT_NAMES.any { it in name } }
    text?.let { it.second[1] to vector[1] }
  }
  sizes.lastOrNull()?.let { (_, vectorSize) -> EmbeddingSizes(sizes.map { it.first }).normalized().maxTokens to vectorSize }
} catch (_: IndexOutOfBoundsException) {
  null
}

/** The text encoder gets either token IDs or the embeddings of the tokens. */
private val TEXT_INPUT_NAMES = listOf("embeddings", "ids", "tokens")

/**
 * Returns the context size from the start of a TFLite section, or null if the section does not show it.
 *
 * The length of the KV cache is the context size. A file can hold signatures for several sizes, and
 * the runtime changes to a larger one when it needs to, so the largest one is the limit. The runtime
 * finds the limit in the same way.
 */
private fun findContextTokens(section: ByteArray): Int? = try {
  val reader = FlatBufferReader(section)
  val model = reader.follow(0)
  val subgraphs = reader.tables(model, 2)
  // The limits keep a damaged file from causing endless work.
  reader.tables(model, 7, limit = 256).flatMap { signature ->
    val subgraph = subgraphs[reader.field(signature, 4)?.let(reader::int) ?: 0]
    val tensors = reader.elements(subgraph, 0)
    reader.tables(signature, 0, limit = 1024).filter { reader.hasPrefix(it, 0, KV_CACHE_NAME) }.flatMap { input ->
      val tensor = reader.follow(tensors[reader.field(input, 1)?.let(reader::int) ?: 0])
      reader.elements(tensor, 0, limit = 8).map(reader::int)
    }
  }.maxOrNull()?.takeIf { it > MIN_MAX_TOKENS }
} catch (_: IndexOutOfBoundsException) {
  // The sample ends before the tables, or the section has another format.
  null
}

/** Returns the start and end offsets of the sections of one [type] in the FlatBuffer file header. */
private fun readSections(header: ByteArray, type: Int): List<LongRange> = mapSections(header, type) { reader, section ->
  val begin = reader.field(section, 1)?.let(reader::long) ?: 0
  val end = reader.field(section, 2)?.let(reader::long) ?: 0
  if (begin <= 0 || end <= begin) throw IOException("Invalid LiteRT-LM section range")
  begin..end
}

/** Also true for an empty section, as PocketTTS and Phonon have. */
private fun hasSection(header: ByteArray, type: Int): Boolean = mapSections(header, type) { _, _ -> }.isNotEmpty()

private fun readDataNames(header: ByteArray): List<String> = mapSections(header, DATA_SECTION) { reader, section ->
  reader.tables(section, 0, limit = MAX_SECTION_ITEMS).firstOrNull { reader.text(it, 0) == VOICE_KEY }?.let { item ->
    // The value is a table with the text as its only field.
    reader.field(item, 2)?.let { reader.text(reader.follow(it), 0) }
  }.orEmpty()
}

private fun <T> mapSections(header: ByteArray, type: Int, read: (FlatBufferReader, Int) -> T): List<T> {
  val reader = FlatBufferReader(header)
  try {
    val metadata = reader.follow(reader.field(reader.follow(0), 1) ?: throw IOException("LiteRT-LM header has no sections"))
    val sections = reader.follow(reader.field(metadata, 0) ?: throw IOException("LiteRT-LM header has no sections"))
    val count = reader.int(sections)
    if (count !in 1..MAX_SECTIONS) throw IOException("Invalid LiteRT-LM section count")
    return (0 until count).mapNotNull { index ->
      val section = reader.follow(sections + 4 + 4 * index)
      if (reader.field(section, 3)?.let { reader.byte(it).toInt() } != type) return@mapNotNull null
      read(reader, section)
    }
  } catch (e: IndexOutOfBoundsException) {
    throw IOException("Invalid LiteRT-LM header", e)
  }
}

/** The stamp holds two fixed-size, zero-padded text fields: the chip maker and the chip. */
private fun findStamp(bytes: ByteArray): ModelFileTarget.Compiled? {
  val name = bytes.indexOf(STAMP_NAME)
  if (name < 0) return null
  for (start in name + STAMP_NAME.size..bytes.size - STAMP_MANUFACTURER_BYTES - STAMP_CHIP_BYTES) {
    if (bytes[start - 1] != 0.toByte()) continue
    val manufacturer = bytes.paddedText(start, STAMP_MANUFACTURER_BYTES) ?: continue
    val chip = bytes.paddedText(start + STAMP_MANUFACTURER_BYTES, STAMP_CHIP_BYTES) ?: continue
    return ModelFileTarget.Compiled(manufacturer, chip)
  }
  throw IOException("LiteRT build stamp has no chip name")
}

private fun ByteArray.paddedText(start: Int, size: Int): String? {
  var end = start
  while (end < start + size && this[end] in 0x20..0x7e) end++
  if (end - start < 2 || end == start + size || (end until start + size).any { this[it] != 0.toByte() }) return null
  return String(this, start, end - start, Charsets.US_ASCII)
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean = prefix.indices.all { this[it] == prefix[it] }

private fun ByteArray.indexOf(pattern: ByteArray): Int =
  (0..size - pattern.size).firstOrNull { start -> pattern.indices.all { this[start + it] == pattern[it] } } ?: -1

/**
 * OlliteRT can use the NPU of Google Tensor, Qualcomm, and MediaTek chips, so a file for another chip
 * maker does not run even when it was compiled for this exact phone. A file for a Qualcomm chip also runs on
 * other chips with the same Hexagon version.
 */
internal fun ModelFileTarget.Compiled.runsOn(soc: String): Boolean = when (manufacturer.lowercase(Locale.ROOT)) {
  "google" -> chip.chipKey() == soc.chipKey()
  "qualcomm" -> hexagonNpuOf(chip)?.let { hexagonNpuOf(soc)?.canRunFilesFor(it) } == true
  "mediatek" -> hasMediaTekNpu(chip) && chip.equals(soc, ignoreCase = true)
  else -> false
}

/** Android reports "Tensor G5" where compiled files say "Tensor_G5". */
private fun String.chipKey(): String = lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

/** Chip name for people, such as "Tensor G5", "Snapdragon 8 Gen 3", or "Qualcomm QCS8275". */
internal val ModelFileTarget.Compiled.displayName: String
  get() {
    chipProductNameOf(chip)?.let { return it }
    val name = chipDisplayName(chip)
    val maker = if (manufacturer == "IntelOpenVINO") "Intel" else manufacturer
    return if (maker == "Google" || name.startsWith(maker, ignoreCase = true)) name else "$maker $name"
  }

/** Turns a chip ID such as "tensor g5", "sm8650", or "mt6886" into "Tensor G5", "Snapdragon 8 Gen 3", or "MT6886". */
internal fun chipDisplayName(id: String): String = chipProductNameOf(id) ?: id.split('_', ' ').filter { it.isNotEmpty() }.joinToString(" ") { word ->
  if (word.length <= 3 || word.any { it.isDigit() }) word.uppercase(Locale.ROOT)
  else word.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
}

/** The type of this file on the phone, or null if it cannot be checked. */
internal fun readModelFileContent(file: File): ModelFileContent? = try {
  file.inputStream().use { readModelFileTarget(it.channel).content }
} catch (e: IOException) {
  Log.w(TAG, "Could not check the type of the model file", e)
  null
}
