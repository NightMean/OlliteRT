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

import android.content.Context
import android.util.Log
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.service.http.ChatContent
import com.ollitert.llm.server.service.http.ChatMessage
import com.ollitert.llm.server.service.http.ContentPart
import com.ollitert.llm.server.service.http.ImageUrl
import com.ollitert.llm.server.service.http.InputAudio
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64 as JavaBase64

class MultimodalPayloadDecoderTest {

  private val context: Context = mockk(relaxed = true)

  @Before
  fun setUp() {
    mockkStatic(Log::class)
    every { Log.w(any<String>(), any<String>(), any()) } returns 0
    every { Log.w(any<String>(), any<String>()) } returns 0
    mockkObject(RequestLogStore)
    every { RequestLogStore.addEvent(any(), any(), any(), any(), any()) } returns Unit
  }

  @After
  fun tearDown() {
    unmockkAll()
  }

  private fun imageMessage(uri: String, text: String = "see"): ChatMessage =
    ChatMessage(
      role = "user",
      content = ChatContent(
        text = text,
        parts = listOf(
          ContentPart(type = "text", text = text),
          ContentPart(type = "image_url", image_url = ImageUrl(uri)),
        ),
      ),
    )

  @Test
  fun prepareAndDecodeDecodesHistoricalImageOnlyOnce() {
    var decodeCalls = 0
    val decoder = MultimodalPayloadDecoder(
      context = context,
      activeModelName = { "vision-model" },
      base64Decoder = { raw ->
        decodeCalls++
        JavaBase64.getMimeDecoder().decode(raw)
      },
    )
    val oldBytes = byteArrayOf(1, 2, 3, 4)
    val newBytes = byteArrayOf(5, 6, 7)
    val oldUri = "data:image/png;base64,${JavaBase64.getEncoder().encodeToString(oldBytes)}"
    val newUri = "data:image/png;base64,${JavaBase64.getEncoder().encodeToString(newBytes)}"
    val messages = listOf(
      imageMessage(oldUri, "turn 1"),
      ChatMessage("assistant", ChatContent("reply 1")),
      imageMessage(newUri, "turn 2"),
    )

    val prepared = decoder.prepareUnusableOldMedia(messages, hasImages = true, hasAudio = false)
    assertEquals(1, decodeCalls)

    val (images, audio) = decoder.decodeMediaPayloads(
      messages = prepared.messages,
      includeImages = true,
      includeAudio = false,
      prepared = prepared,
    )
    // Historical image reused from cache, so only the new-turn image was decoded in pass 2.
    assertEquals(2, decodeCalls)
    assertEquals(2, images.size)
    assertTrue(audio.isEmpty())
    assertArrayEquals(oldBytes, images[0])
    assertArrayEquals(newBytes, images[1])
  }

  @Test
  fun aNewImageLinkIsRefusedWhenTheClientStartsTheAnswer() {
    val decoder = MultimodalPayloadDecoder(context = context, activeModelName = { "vision-model" })
    val question = imageMessage("https://example.com/new.png")
    val start = ChatMessage("assistant", ChatContent("I see"))

    val prepared = decoder.prepareUnusableOldMedia(
      listOf(imageMessage("https://example.com/old.png"), start, question, start), hasImages = true, hasAudio = false,
    )

    assertTrue(prepared.messages[0].content.parts.none { it.type == "image_url" })
    assertEquals(question, prepared.messages[2])
    assertThrows(InvalidMediaException::class.java) {
      decoder.decodeMediaPayloads(prepared.messages, includeImages = true, includeAudio = false, prepared = prepared)
    }
  }

  @Test
  fun oldMediaThatTheModelCannotReadBecomesANote() {
    val decoder = MultimodalPayloadDecoder(
      context = context, activeModelName = { "text-model" }, base64Decoder = { JavaBase64.getMimeDecoder().decode(it) },
    )
    val image = imageMessage("data:image/png;base64,AAAA", text = "")
    val audio = ChatMessage(
      "user", ChatContent("", listOf(ContentPart(type = "input_audio", input_audio = InputAudio(data = "AAAA", format = "wav")))),
    )
    val answer = ChatMessage("assistant", ChatContent("I see"))

    val messages = listOf(image, answer, audio, answer, ChatMessage("user", ChatContent("What did I send?")))

    val withoutAudio = decoder.prepareUnusableOldMedia(messages, hasImages = true, hasAudio = false).messages
    val withoutImages = decoder.prepareUnusableOldMedia(messages, hasImages = false, hasAudio = true).messages

    assertEquals(image, withoutAudio[0])
    assertEquals("[audio not available]", withoutAudio[2].content.text)
    assertEquals("[image not available]", withoutImages[0].content.text.trim())
    assertEquals(audio, withoutImages[2])
  }

  @Test
  fun oldImagesAboveTheLimitBecomeANote() {
    val decoder = MultimodalPayloadDecoder(
      context = context, activeModelName = { "vision-model" }, maxMediaItems = 2,
      base64Decoder = { JavaBase64.getMimeDecoder().decode(it) },
    )
    fun image(byte: Int) = imageMessage("data:image/png;base64,${JavaBase64.getEncoder().encodeToString(byteArrayOf(byte.toByte()))}")
    fun sentImages(vararg messages: ChatMessage): List<Int> {
      val answer = ChatMessage("assistant", ChatContent("I see"))
      val prepared = decoder.prepareUnusableOldMedia(messages.flatMap { listOf(it, answer) }.dropLast(1), hasImages = true, hasAudio = false)
      assertEquals("see [image not available]", prepared.messages[0].content.text)
      return decoder.decodeMediaPayloads(prepared.messages, includeImages = true, includeAudio = false, prepared = prepared)
        .first.map { it.single().toInt() }
    }

    assertEquals(listOf(2, 3), sentImages(image(1), image(2), image(3), ChatMessage("user", ChatContent("What was in the first one?"))))
    assertEquals(listOf(2, 3), sentImages(image(1), image(2), image(3)))
  }

  @Test
  fun totalDecodedByteCapRejectsCumulativeOverflow() {
    val decoder = MultimodalPayloadDecoder(
      context = context,
      activeModelName = { "vision-model" },
      maxMediaBytes = 10L,
      base64Decoder = { raw -> JavaBase64.getMimeDecoder().decode(raw) },
    )
    val sixBytes = ByteArray(6) { it.toByte() }
    val uri1 = "data:image/png;base64,${JavaBase64.getEncoder().encodeToString(sixBytes)}"
    val uri2 = "data:image/png;base64,${JavaBase64.getEncoder().encodeToString(sixBytes)}"
    val messages = listOf(
      ChatMessage(
        role = "user",
        content = ChatContent(
          text = "",
          parts = listOf(
            ContentPart(type = "image_url", image_url = ImageUrl(uri1)),
            ContentPart(type = "image_url", image_url = ImageUrl(uri2)),
          ),
        ),
      ),
    )

    val error = runCatching {
      decoder.decodeMediaPayloads(messages, includeImages = true, includeAudio = false)
    }.exceptionOrNull()
    assertTrue("Expected InvalidMediaException, got $error", error is InvalidMediaException)
  }

  @Test
  fun attachmentCountCapRejectsExcessMediaItems() {
    val decoder = MultimodalPayloadDecoder(
      context = context,
      activeModelName = { "vision-model" },
      maxMediaItems = 2,
      base64Decoder = { raw -> JavaBase64.getMimeDecoder().decode(raw) },
    )
    val uri = "data:image/png;base64,${JavaBase64.getEncoder().encodeToString(byteArrayOf(1))}"
    val messages = listOf(
      ChatMessage(
        role = "user",
        content = ChatContent(
          text = "",
          parts = listOf(
            ContentPart(type = "image_url", image_url = ImageUrl(uri)),
            ContentPart(type = "image_url", image_url = ImageUrl(uri)),
            ContentPart(type = "image_url", image_url = ImageUrl(uri)),
          ),
        ),
      ),
    )

    val error = runCatching {
      decoder.decodeMediaPayloads(messages, includeImages = true, includeAudio = false)
    }.exceptionOrNull()
    assertTrue("Expected InvalidMediaException, got $error", error is InvalidMediaException)
    assertTrue(error!!.message.orEmpty().contains("Too many media attachments"))
  }

  @Test
  fun whitespaceWrappedBase64AtExactByteCapSucceeds() {
    val decoder = MultimodalPayloadDecoder(
      context = context,
      activeModelName = { "vision-model" },
      maxMediaBytes = 6L,
      base64Decoder = { raw -> JavaBase64.getMimeDecoder().decode(raw) },
    )
    val payload = byteArrayOf(10, 20, 30, 40, 50, 60)
    val encoded = JavaBase64.getEncoder().encodeToString(payload)
    // Wrap with MIME CRLF whitespace so raw string length * 3/4 exceeds 6 bytes, while decoded size is exactly 6.
    val wrapped = encoded.chunked(2).joinToString("\r\n")
    val messages = listOf(imageMessage("data:image/png;base64,$wrapped"))

    val (images, _) = decoder.decodeMediaPayloads(messages, includeImages = true, includeAudio = false)
    assertEquals(1, images.size)
    assertArrayEquals(payload, images[0])
  }
}
