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

package com.ollitert.llm.server.ui.benchmark

import com.ollitert.llm.server.proto.LlmBenchmarkBasicInfo
import com.ollitert.llm.server.proto.LlmBenchmarkResult
import com.ollitert.llm.server.proto.LlmBenchmarkStats
import org.junit.Assert.assertEquals
import org.junit.Test

class BenchmarkCsvExportTest {

  @Test
  fun csvEscapeLeavesPlainStringsUnchanged() {
    assertEquals("Gemma-4-E2B-it", csvEscape("Gemma-4-E2B-it"))
    assertEquals("", csvEscape(""))
  }

  @Test
  fun csvEscapeQuotesCommasQuotesAndNewlines() {
    assertEquals("\"Model, v2\"", csvEscape("Model, v2"))
    assertEquals("\"Model \"\"Fast\"\"\"", csvEscape("Model \"Fast\""))
    assertEquals("\"Line1\nLine2\"", csvEscape("Line1\nLine2"))
    assertEquals("\"Line1\r\nLine2\"", csvEscape("Line1\r\nLine2"))
  }

  @Test
  fun singleRunEmitsBlankSteadyInitTime() {
    val result = makeLlmResult(
      modelName = "Gemma-3-1B",
      numberOfRuns = 1,
      prefill = listOf(100.0),
      decode = listOf(20.0),
      ttft = listOf(0.5),
      firstInitMs = 1500.0,
      nonFirstInitMs = emptyList(),
    )

    val lines = getBenchmarkResultCsv(result, Aggregation.AVG).split("\n")
    assertEquals(2, lines.size)
    val columns = lines[1].split(",")
    assertEquals(14, columns.size)
    assertEquals("1500.0", columns[12])
    assertEquals("", columns[13])
  }

  @Test
  fun multiRunEscapesStringCellsAndAppliesAggregations() {
    val result = makeLlmResult(
      modelName = "Model, \"Pro\"\nTest",
      accelerator = "GPU,1",
      appVersion = "1.0.0\"beta\"",
      numberOfRuns = 3,
      prefill = listOf(100.0, 200.0, 300.0),
      decode = listOf(10.0, 20.0, 60.0),
      ttft = listOf(0.2, 0.4, 0.9),
      firstInitMs = 1200.0,
      nonFirstInitMs = listOf(300.0, 500.0),
    )

    val expectedHeader =
      "start time (ms),end time (ms),model name,accelerator,speculative decoding," +
        "prefill tokens count,decode tokens count,runs count,app version," +
        "prefill speed (tokens/sec),decode speed (tokens/sec),time to first token (sec)," +
        "first init time (ms),steady init time (ms)"

    val avgCsv = getBenchmarkResultCsv(result, Aggregation.AVG)
    assertEquals(
      "$expectedHeader\n" +
        "1000,2000,\"Model, \"\"Pro\"\"\nTest\",\"GPU,1\",true,128,256,3,\"1.0.0\"\"beta\"\"\",200.0,30.0,0.5,1200.0,400.0",
      avgCsv,
    )

    val medianCsv = getBenchmarkResultCsv(result, Aggregation.MEDIAN)
    assertEquals(
      "$expectedHeader\n" +
        "1000,2000,\"Model, \"\"Pro\"\"\nTest\",\"GPU,1\",true,128,256,3,\"1.0.0\"\"beta\"\"\",200.0,20.0,0.4,1200.0,400.0",
      medianCsv,
    )

    val minCsv = getBenchmarkResultCsv(result, Aggregation.MIN)
    assertEquals(
      "$expectedHeader\n" +
        "1000,2000,\"Model, \"\"Pro\"\"\nTest\",\"GPU,1\",true,128,256,3,\"1.0.0\"\"beta\"\"\",100.0,10.0,0.2,1200.0,300.0",
      minCsv,
    )

    val maxCsv = getBenchmarkResultCsv(result, Aggregation.MAX)
    assertEquals(
      "$expectedHeader\n" +
        "1000,2000,\"Model, \"\"Pro\"\"\nTest\",\"GPU,1\",true,128,256,3,\"1.0.0\"\"beta\"\"\",300.0,60.0,0.9,1200.0,500.0",
      maxCsv,
    )
  }

  private fun makeLlmResult(
    modelName: String,
    accelerator: String = "GPU",
    appVersion: String = "1.0.0",
    numberOfRuns: Int,
    prefill: List<Double>,
    decode: List<Double>,
    ttft: List<Double>,
    firstInitMs: Double,
    nonFirstInitMs: List<Double>,
  ): LlmBenchmarkResult =
    LlmBenchmarkResult.newBuilder()
      .setBasicInfo(
        LlmBenchmarkBasicInfo.newBuilder()
          .setStartMs(1000)
          .setEndMs(2000)
          .setModelName(modelName)
          .setAccelerator(accelerator)
          .setSpeculativeDecoding(true)
          .setPrefillTokens(128)
          .setDecodeTokens(256)
          .setNumberOfRuns(numberOfRuns)
          .setAppVersion(appVersion)
          .build()
      )
      .setStats(
        LlmBenchmarkStats.newBuilder()
          .setPrefillSpeed(calculateValueSeries(prefill))
          .setDecodeSpeed(calculateValueSeries(decode))
          .setTimeToFirstToken(calculateValueSeries(ttft))
          .setFirstInitTimeMs(firstInitMs)
          .setNonFirstInitTimeMs(calculateValueSeries(nonFirstInitMs))
          .build()
      )
      .build()
}
