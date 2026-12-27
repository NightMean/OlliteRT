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

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelListImportManagerTest {

  @Test
  fun readBoundedBytesAcceptsStreamUpToExactLimit() {
    val data = "hello world".toByteArray(Charsets.UTF_8)
    val result = ByteArrayInputStream(data).readBoundedBytes(data.size.toLong())
    assertArrayEquals(data, result)
  }

  @Test
  fun readBoundedBytesRejectsOversizedStreamWithoutReadingUnboundedInput() {
    var totalRead = 0L
    val endlessStream = object : InputStream() {
      override fun read(): Int {
        totalRead++
        return 'a'.code
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = minOf(len, 1024)
        b.fill('a'.code.toByte(), off, off + count)
        totalRead += count
        return count
      }
    }

    val result = endlessStream.readBoundedBytes(4096L)
    assertNull(result)
    assertTrue("Should stop reading right after exceeding limit", totalRead <= 8192L)
  }
}
