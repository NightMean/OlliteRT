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

package com.ollitert.llm.server.service.inference

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Converts images for the runtime, which cannot read some common formats, such as WebP. */
internal object ImageConverter {

  /** Models read images with much fewer pixels. The limit keeps a large photo from filling the memory. */
  private const val MAX_SIDE_PIXELS = 2048
  private const val JPEG_QUALITY = 95

  /** Android can need memory for all pixels of the source, about 4 bytes for each. Photos with 50 megapixels fit. */
  private const val MAX_SOURCE_PIXELS = 52_000_000L

  private const val BMP_HEADER_BYTES = 54
  private val BMP_NOT_PACKED = setOf(0, 3)

  /**
   * Whether LiteRT-LM can read the image. It ends the request with an error for other formats, and
   * for many files that end too early, for example after a stopped upload. So each file must have
   * the end that its format demands. The others go through Android, which reads incomplete files too.
   */
  fun isReadByRuntime(bytes: ByteArray): Boolean = when {
    bytes.startsWith(0xFF, 0xD8, 0xFF) -> isCompleteJpeg(bytes)
    // The last part of a PNG has the name IEND, and a checksum of 4 bytes after it.
    bytes.startsWith(0x89, 'P'.code, 'N'.code, 'G'.code) -> bytes.size >= 12 && String(bytes, bytes.size - 8, 4, Charsets.ISO_8859_1) == "IEND"
    bytes.startsWith('G'.code, 'I'.code, 'F'.code, '8'.code) -> bytes.last() == ';'.code.toByte()
    bytes.startsWith('B'.code, 'M'.code) -> isCompleteBmp(bytes)
    else -> false
  }

  /** Goes from part to part up to the image data, because the preview image in a photo has an end too. */
  private fun isCompleteJpeg(bytes: ByteArray): Boolean {
    var part = 2
    while (part + 3 < bytes.size && bytes.byteAt(part) == 0xFF) {
      if (bytes.byteAt(part + 1) == 0xDA) {
        // Some phones add their own data after the end.
        return (bytes.size - 2 downTo part + 2).any { bytes.byteAt(it) == 0xFF && bytes.byteAt(it + 1) == 0xD9 }
      }
      part += 2 + (bytes.byteAt(part + 2) shl 8) + bytes.byteAt(part + 3)
    }
    return false
  }

  /** The header has the size of the file. The runtime cannot read packed image data. */
  private fun isCompleteBmp(bytes: ByteArray): Boolean {
    if (bytes.size < BMP_HEADER_BYTES) return false
    val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    return header.getInt(2) in BMP_HEADER_BYTES..bytes.size && header.getInt(30) in BMP_NOT_PACKED
  }

  /** [bytes] as JPEG, or as PNG when the image has transparent parts. Null when Android cannot read it. */
  fun toReadableImage(bytes: ByteArray): ByteArray? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val longSide = maxOf(options.outWidth, options.outHeight)
    if (longSide <= 0 || options.outWidth.toLong() * options.outHeight > MAX_SOURCE_PIXELS) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (longSide / options.inSampleSize > MAX_SIDE_PIXELS) options.inSampleSize *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    return try {
      val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
      ByteArrayOutputStream().use { out -> if (bitmap.compress(format, JPEG_QUALITY, out)) out.toByteArray() else null }
    } finally {
      bitmap.recycle()
    }
  }

  private fun ByteArray.byteAt(index: Int): Int = this[index].toInt() and 0xFF

  private fun ByteArray.startsWith(vararg start: Int): Boolean =
    size >= start.size && start.indices.all { this[it] == start[it].toByte() }
}
