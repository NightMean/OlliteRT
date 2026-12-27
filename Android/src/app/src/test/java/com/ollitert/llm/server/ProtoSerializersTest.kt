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

package com.ollitert.llm.server

import androidx.datastore.core.CorruptionException
import com.ollitert.llm.server.data.prefs.BenchmarkResultsSerializer
import com.ollitert.llm.server.data.prefs.SettingsSerializer
import com.ollitert.llm.server.proto.BenchmarkResult
import com.ollitert.llm.server.proto.BenchmarkResults
import com.ollitert.llm.server.proto.LlmBenchmarkBasicInfo
import com.ollitert.llm.server.proto.LlmBenchmarkResult
import com.ollitert.llm.server.proto.LlmBenchmarkStats
import com.ollitert.llm.server.proto.Settings
import com.ollitert.llm.server.proto.ValueSeries
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ProtoSerializersTest {

  @Test
  fun settingsSerializerExposesDefaultInstance() {
    assertSame(Settings.getDefaultInstance(), SettingsSerializer.defaultValue)
  }

  @Test
  fun settingsSerializerRoundTripsProto() = runBlocking {
    val original =
      Settings.newBuilder()
        .setHasSeenBenchmarkComparisonHelp(true)
        .build()

    val output = ByteArrayOutputStream()
    SettingsSerializer.writeTo(original, output)

    val decoded = SettingsSerializer.readFrom(ByteArrayInputStream(output.toByteArray()))
    assertEquals(original, decoded)
  }

  @Test
  fun settingsSerializerRejectsInvalidBytes() = runBlocking {
    try {
      SettingsSerializer.readFrom(ByteArrayInputStream("not-a-proto".toByteArray()))
      fail("Expected invalid proto bytes to fail")
    } catch (e: Exception) {
      assertTrue(e is CorruptionException)
    }
  }

  @Test
  fun benchmarkResultsSerializerRoundTripsProto() = runBlocking {
    val prefillSeries =
      ValueSeries.newBuilder()
        .addAllValue(listOf(120.5, 130.0, 125.25))
        .setMin(120.5)
        .setMax(130.0)
        .setAvg(125.25)
        .setMedium(125.25)
        .setPct25(122.875)
        .setPct75(127.625)
        .build()
    val decodeSeries =
      ValueSeries.newBuilder()
        .addAllValue(listOf(18.0, 22.0, 20.0))
        .setMin(18.0)
        .setMax(22.0)
        .setAvg(20.0)
        .setMedium(20.0)
        .setPct25(19.0)
        .setPct75(21.0)
        .build()
    val ttftSeries =
      ValueSeries.newBuilder()
        .addAllValue(listOf(0.45, 0.35, 0.40))
        .setMin(0.35)
        .setMax(0.45)
        .setAvg(0.40)
        .setMedium(0.40)
        .setPct25(0.375)
        .setPct75(0.425)
        .build()
    val nonFirstInitSeries =
      ValueSeries.newBuilder()
        .addAllValue(listOf(210.0, 195.0))
        .setMin(195.0)
        .setMax(210.0)
        .setAvg(202.5)
        .setMedium(202.5)
        .setPct25(198.75)
        .setPct75(206.25)
        .build()

    val basicInfo =
      LlmBenchmarkBasicInfo.newBuilder()
        .setStartMs(1_700_000_000_000L)
        .setEndMs(1_700_000_015_000L)
        .setModelName("Gemma-4-E2B-it")
        .setAccelerator("GPU")
        .setPrefillTokens(256)
        .setDecodeTokens(128)
        .setNumberOfRuns(3)
        .setAppVersion("1.2.3")
        .setSpeculativeDecoding(true)
        .build()
    val stats =
      LlmBenchmarkStats.newBuilder()
        .setPrefillSpeed(prefillSeries)
        .setDecodeSpeed(decodeSeries)
        .setTimeToFirstToken(ttftSeries)
        .setFirstInitTimeMs(845.5)
        .setNonFirstInitTimeMs(nonFirstInitSeries)
        .build()
    val entry =
      BenchmarkResult.newBuilder()
        .setId("bench-1")
        .setLlmResult(
          LlmBenchmarkResult.newBuilder()
            .setBasicInfo(basicInfo)
            .setStats(stats)
            .build()
        )
        .build()
    val original = BenchmarkResults.newBuilder().addResult(entry).build()

    val output = ByteArrayOutputStream()
    BenchmarkResultsSerializer.writeTo(original, output)

    val decoded = BenchmarkResultsSerializer.readFrom(ByteArrayInputStream(output.toByteArray()))
    assertEquals(original, decoded)
    assertEquals(1, decoded.resultCount)
    val decodedEntry = decoded.getResult(0)
    assertEquals("bench-1", decodedEntry.id)
    assertEquals(basicInfo, decodedEntry.llmResult.basicInfo)
    assertEquals(stats, decodedEntry.llmResult.stats)
    assertEquals(listOf(120.5, 130.0, 125.25), decodedEntry.llmResult.stats.prefillSpeed.valueList)
    assertEquals(845.5, decodedEntry.llmResult.stats.firstInitTimeMs, 0.0)
  }

  @Test
  fun benchmarkResultsSerializerRejectsInvalidBytes() = runBlocking {
    try {
      BenchmarkResultsSerializer.readFrom(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
      fail("Expected invalid proto bytes to fail")
    } catch (e: Exception) {
      assertTrue(e is CorruptionException)
    }
  }

}
