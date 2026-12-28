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

package com.ollitert.llm.server.service.routes

import com.ollitert.llm.server.service.inference.MAX_FILE_SIZE_BYTES
import io.ktor.http.ContentDisposition
import io.ktor.http.HttpHeaders
import io.ktor.http.cio.HttpHeadersMap
import io.ktor.http.cio.MultipartEvent
import io.ktor.http.cio.parseMultipart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.discard
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.io.readByteArray
import java.io.IOException

private const val MAX_AUDIO_MULTIPART_PARTS = 32
private const val MAX_AUDIO_FORM_FIELD_CHARS = 65_536
// Upper bound on UTF-8 bytes for MAX_AUDIO_FORM_FIELD_CHARS (at most 4 bytes per code point).
private const val MAX_AUDIO_FORM_FIELD_BYTES = MAX_AUDIO_FORM_FIELD_CHARS.toLong() * 4L

internal class AudioMultipartLimitException(message: String, cause: Exception? = null) : IOException(message, cause)
internal data class AudioMultipart(val fileBytes: ByteArray?, val fields: Map<String, String>)

internal suspend fun readAudioMultipart(call: ApplicationCall): AudioMultipart {
  val contentType = call.request.headers[HttpHeaders.ContentType]
    ?: throw BadRequestException("Missing Content-Type header")
  val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.takeIf { it >= 0 }
  val channel = call.receiveChannel()

  // Use Ktor's streaming multipart parser directly instead of receiveMultipart() so text form
  // fields are bounded to MAX_AUDIO_FORM_FIELD_BYTES before decoding into String, while audio
  // file parts can still stream up to MAX_FILE_SIZE_BYTES. Ktor's receiveMultipart() applies a
  // single formFieldLimit to all parts and buffers form fields unboundedly in partToData().
  return try {
    coroutineScope {
      val events = parseMultipart(
        channel,
        contentType,
        contentLength,
        MAX_FILE_SIZE_BYTES,
      )
      var fileBytes: ByteArray? = null
      val fields = mutableMapOf<String, String>()
      var partCount = 0
      try {
        for (event in events) {
          when (event) {
            is MultipartEvent.MultipartPart -> {
              var headers: HttpHeadersMap? = null
              var failure: Throwable? = null
              try {
                headers = event.headers.await()
                if (++partCount > MAX_AUDIO_MULTIPART_PARTS) {
                  throw AudioMultipartLimitException("Too many multipart parts")
                }
                val dispositionHeader = headers["Content-Disposition"]?.toString()
                val disposition = dispositionHeader?.let { ContentDisposition.parse(it) }
                val filename = disposition?.parameter(ContentDisposition.Parameters.FileName)
                if (filename != null) {
                  if (fileBytes != null) {
                    throw AudioMultipartLimitException("Multiple file parts are not supported")
                  }
                  val bytes = event.body.readBuffer(MAX_FILE_SIZE_BYTES + 1).readByteArray()
                  if (bytes.size > MAX_FILE_SIZE_BYTES) {
                    throw AudioMultipartLimitException("File too large")
                  }
                  fileBytes = bytes
                } else {
                  val bytes = event.body.readBuffer(MAX_AUDIO_FORM_FIELD_BYTES + 1).readByteArray()
                  if (bytes.size > MAX_AUDIO_FORM_FIELD_BYTES) {
                    throw AudioMultipartLimitException("Form field too large")
                  }
                  val value = bytes.decodeToString()
                  if (value.length > MAX_AUDIO_FORM_FIELD_CHARS) {
                    throw AudioMultipartLimitException("Form field too large")
                  }
                  val name = disposition?.parameter(ContentDisposition.Parameters.Name) ?: ""
                  fields[name] = value
                }
              } catch (t: Throwable) {
                failure = t
                event.body.cancel(t)
                throw t
              } finally {
                headers?.release()
                if (failure == null) {
                  try {
                    event.body.discard()
                  } catch (e: Exception) {
                    if (e is CancellationException) throw e
                  }
                }
              }
            }
            else -> event.releaseSuspend()
          }
        }
      } finally {
        events.cancel()
      }
      AudioMultipart(fileBytes, fields.toMap())
    }
  } catch (e: IOException) {
    (e.findCause { it is AudioMultipartLimitException } as? AudioMultipartLimitException)?.let { throw it }
    (e.findCause { it is PayloadTooLargeException } as? PayloadTooLargeException)?.let { throw it }
    // Ktor's multipart body scanner throws a plain IOException when a part exceeds maxPartSize.
    val msg = e.message.orEmpty()
    if (msg.startsWith("Multipart content length exceeds limit") || msg.startsWith("Limit of ")) {
      throw AudioMultipartLimitException(msg, e)
    }
    throw e
  }
}

private fun Throwable.findCause(predicate: (Throwable) -> Boolean): Throwable? {
  var cur: Throwable? = this
  var depth = 0
  while (cur != null && depth++ < 8) {
    if (predicate(cur)) return cur
    cur = cur.cause
  }
  return null
}
