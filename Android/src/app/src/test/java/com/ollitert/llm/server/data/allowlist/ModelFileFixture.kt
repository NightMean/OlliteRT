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

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val TFLITE_SECTION = 3
internal const val METADATA_SECTION = 5
internal const val EMBEDDING_METADATA_SECTION = 8

/** One entry point of a TFLite model, with the name and the shape of each input and output. */
internal class ModelSignature(val inputs: List<Pair<String, List<Int>>>, val outputs: List<Pair<String, List<Int>>> = emptyList())

private fun cacheSignature(size: Int) =
  ModelSignature(listOf("embeddings" to listOf(1, 999_999), "kv_cache_k_0" to listOf(1, 1, size, 256)))

internal class ModelFileSection(
  val begin: Int,
  val end: Int,
  val type: Int,
  val stamp: ModelFileTarget.Compiled? = null,
  cacheSizes: List<Int> = emptyList(),
  val signatures: List<ModelSignature> = cacheSizes.map(::cacheSignature),
  val content: ByteArray = ByteArray(0),
)

/** Writes a TFLite model in which each signature has a subgraph of its own. */
private fun writeSignatures(file: ByteBuffer, start: Int, content: List<ModelSignature>) {
  var end = start + 4
  // A table with all fields as 4-byte values, so that field i is at offset 4 + 4 * i.
  fun table(fields: Int): Int {
    val vtable = end
    file.putShort(vtable, (4 + 2 * fields).toShort())
    file.putShort(vtable + 2, (4 + 4 * fields).toShort())
    repeat(fields) { file.putShort(vtable + 4 + 2 * it, (4 + 4 * it).toShort()) }
    val table = (vtable + 4 + 2 * fields + 3) / 4 * 4
    file.putInt(table, table - vtable)
    end = table + 4 + 4 * fields
    // Fields that a test does not fill must still point to something: an empty vector.
    repeat(fields) { file.putInt(table + 4 + 4 * it, end - (table + 4 + 4 * it)) }
    end += 4
    return table
  }
  fun vector(table: Int, field: Int, values: List<Int>): Int {
    val at = table + 4 + 4 * field
    file.putInt(at, end - at)
    file.putInt(end, values.size)
    val first = end + 4
    values.forEachIndexed { i, value -> file.putInt(first + 4 * i, value) }
    end = first + 4 * values.size
    return first
  }
  fun tables(table: Int, field: Int, count: Int, fields: Int): List<Int> {
    val first = vector(table, field, List(count) { 0 })
    return List(count) { i -> table(fields).also { file.putInt(first + 4 * i, it - (first + 4 * i)) } }
  }
  val model = table(8)
  file.putInt(start, model - start)
  val subgraphs = tables(model, 2, content.size, 1)
  val signatures = tables(model, 7, content.size, 5)
  content.forEachIndexed { i, signature ->
    val all = signature.inputs + signature.outputs
    tables(subgraphs[i], 0, all.size, 1).forEachIndexed { tensor, table -> vector(table, 0, all[tensor].second) }
    file.putInt(signatures[i] + 4 + 4 * 4, i)
    fun entries(field: Int, names: List<String>, firstTensor: Int) {
      tables(signatures[i], field, names.size, 2).forEachIndexed { index, entry ->
        val name = names[index]
        file.putInt(entry + 4, end - (entry + 4))
        file.putInt(end, name.length)
        name.toByteArray().copyInto(file.array(), end + 4)
        end = (end + 4 + name.length + 4) / 4 * 4
        file.putInt(entry + 8, firstTensor + index)
      }
    }
    entries(0, signature.inputs.map { it.first }, 0)
    entries(1, signature.outputs.map { it.first }, signature.inputs.size)
  }
}

/** Writes the same FlatBuffer tables as a real file: root, section metadata, and one table per section. */
internal fun modelFile(vararg sections: ModelFileSection): ByteArray {
  val file = ByteBuffer.allocate(210_000).order(ByteOrder.LITTLE_ENDIAN)
  file.put("LITERTLM".toByteArray())
  val header = 32
  val tables = 60 + 4 * sections.size
  file.putLong(24, (header + tables + 24 * sections.size).toLong())
  fun shorts(at: Int, vararg values: Int) = values.forEachIndexed { i, value -> file.putShort(header + at + 2 * i, value.toShort()) }
  fun int(at: Int, value: Int) = file.putInt(header + at, value)
  int(0, 16)
  shorts(4, 8, 8, 0, 4)
  int(16, 12)
  int(20, 12)
  shorts(24, 6, 8, 4)
  int(32, 8)
  int(36, 20)
  shorts(40, 12, 24, 0, 4, 12, 20)
  int(56, sections.size)
  sections.forEachIndexed { i, section ->
    val table = tables + 24 * i
    int(60 + 4 * i, table - (60 + 4 * i))
    int(table, table - 40)
    file.putLong(header + table + 4, section.begin.toLong())
    file.putLong(header + table + 12, section.end.toLong())
    file.put(header + table + 20, section.type.toByte())
    if (section.signatures.isNotEmpty()) writeSignatures(file, section.begin, section.signatures)
    section.content.copyInto(file.array(), section.begin)
    section.stamp?.let { stamp ->
      val start = section.begin + 10_000
      "LiteRtStamp".toByteArray().copyInto(file.array(), start)
      stamp.manufacturer.toByteArray().copyInto(file.array(), start + 40)
      stamp.chip.toByteArray().copyInto(file.array(), start + 40 + 125)
    }
  }
  return file.array()
}
