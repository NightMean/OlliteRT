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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val LONG_MS = 10_000L

class EmbeddingModelInstanceTest {
  @get:Rule val folder = TemporaryFolder()

  /** Works on "slow" until [finish] is called. */
  private class FakeEmbedder : TextEmbedder {
    val started = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val order = mutableListOf<String>()
    val closeCount = AtomicInteger()

    override fun embed(text: String, vectorSize: Int?): FloatArray {
      check(closeCount.get() == 0) { "Used after close" }
      order += text
      if (text == "slow") {
        started.countDown()
        finished.await()
      }
      return floatArrayOf(text.length.toFloat())
    }

    override fun close() {
      closeCount.incrementAndGet()
    }
  }

  private val embedder = FakeEmbedder()
  private val model = EmbeddingModelInstance(embedder, vectorSize = 1)

  @Test
  fun aSmallRequestGoesBetweenTheTextsOfALargeOne() = runBlocking {
    val large = async(start = CoroutineStart.UNDISPATCHED) {
      listOf("slow", "large 2").map { model.embed(it, null, LONG_MS) }
    }
    embedder.started.await()
    val small = async(start = CoroutineStart.UNDISPATCHED) { model.embed("small", null, LONG_MS) }
    embedder.finished.countDown()
    large.await()
    assertArrayEquals(floatArrayOf(5f), small.await(), 0f)
    assertEquals(listOf("slow", "small", "large 2"), embedder.order)
  }

  @Test
  fun aCancelledRequestKeepsItsTurnUntilTheRuntimeReturns() = runBlocking {
    val cancelled = async(start = CoroutineStart.UNDISPATCHED) { model.embed("slow", null, LONG_MS) }
    embedder.started.await()
    cancelled.cancelAndJoin()
    val next = async(start = CoroutineStart.UNDISPATCHED) { model.embed("next", null, LONG_MS) }
    assertEquals(listOf("slow"), embedder.order)
    embedder.finished.countDown()
    next.await()
    assertEquals(listOf("slow", "next"), embedder.order)
  }

  @Test
  fun aTextThatNeverEndsBlocksTheNextRequestsOnlyUntilItReturns() = runBlocking {
    assertThrows(EmbeddingTimeoutException::class.java) { runBlocking { model.embed("slow", null, 50) } }
    // Without a wait of its own.
    assertThrows(EmbeddingTimeoutException::class.java) { runBlocking { model.embed("next", null, Long.MAX_VALUE) } }
    embedder.finished.countDown()
    while (true) {
      try {
        model.embed("next", null, LONG_MS)
        break
      } catch (_: EmbeddingTimeoutException) {
        Thread.yield()
      }
    }
    assertEquals(listOf("slow", "next"), embedder.order)
  }

  @Test
  fun closeWaitsForTheCurrentTextAndRefusesTheNextOnes() = runBlocking {
    val current = async(start = CoroutineStart.UNDISPATCHED) { model.embed("slow", null, LONG_MS) }
    embedder.started.await()
    val closing = Thread(model::close).apply { start() }
    while (closing.state != Thread.State.TIMED_WAITING) Thread.yield()
    assertEquals(0, embedder.closeCount.get())
    embedder.finished.countDown()
    closing.join()
    current.await()
    assertThrows(EmbeddingModelClosedException::class.java) { runBlocking { model.embed("late", null, LONG_MS) } }
    model.close()
    assertEquals(1, embedder.closeCount.get())
  }

  @Test
  fun readsTheTokensOfATextThatIsTooLong() {
    val error = LiteRtTextEmbedder.tooLongError(
      RuntimeException("ComputeEmbedding failed: INVALID_ARGUMENT: Input sequence length (3001) exceeds maximum supported signature length (2048)."),
    )
    assertEquals(3001 to 2048, error?.let { it.tokens to it.maxTokens })
    assertNull(LiteRtTextEmbedder.tooLongError(RuntimeException("ComputeEmbedding failed: INTERNAL: error")))
  }

  @Test
  fun aVectorOfABrokenGpuIsNotUsable() {
    assertTrue(EmbeddingEngineFactory.isUsable(floatArrayOf(0f, 0.5f)))
    assertFalse(EmbeddingEngineFactory.isUsable(floatArrayOf(0f, 0f)))
    assertFalse(EmbeddingEngineFactory.isUsable(floatArrayOf(0.5f, Float.NaN)))
    assertFalse(EmbeddingEngineFactory.isUsable(floatArrayOf()))
  }

  @Test
  fun keepsOnlyTheCacheOfTheCurrentInputSize() {
    val file = folder.newFile("model.litertlm")
    val other = File(folder.newFolder("model2.litertlm_1_1.embedding_512"), "cache").apply { writeText("other model") }
    val small = checkNotNull(EmbeddingEngineFactory.prepareCacheDir(file, null, 512))
    File(small, "cache").writeText("small")
    assertEquals(small, EmbeddingEngineFactory.prepareCacheDir(file, null, 512))
    assertTrue(File(small, "cache").exists())

    val large = checkNotNull(EmbeddingEngineFactory.prepareCacheDir(file, null, 2048))

    assertTrue(large.isDirectory && other.exists())
    assertFalse(small.exists())
  }
}
