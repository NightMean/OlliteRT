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

internal class ModelFileSection(val begin: Int, val end: Int, val type: Int, val stamp: ModelFileTarget.Compiled? = null)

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
    section.stamp?.let { stamp ->
      val start = section.begin + 300
      "LiteRtStamp".toByteArray().copyInto(file.array(), start)
      stamp.manufacturer.toByteArray().copyInto(file.array(), start + 40)
      stamp.chip.toByteArray().copyInto(file.array(), start + 40 + 125)
    }
  }
  return file.array()
}
