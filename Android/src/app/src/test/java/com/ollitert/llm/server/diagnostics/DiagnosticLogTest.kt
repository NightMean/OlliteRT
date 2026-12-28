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

package com.ollitert.llm.server.diagnostics

import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.ollitert.llm.server.service.inference.InvalidInputException
import com.ollitert.llm.server.service.inference.InvalidMediaException
import io.ktor.http.cio.ParserException
import java.io.IOException
import java.net.URL
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The writer has the lowest priority, so a computer with many other tasks can delay it for seconds. */
private const val MAX_WAIT_MS = 60_000L

class DiagnosticLogTest {
  @get:Rule val folder = TemporaryFolder()

  private fun Exception.createdIn(vararg classes: String) = apply {
    stackTrace = classes.map { StackTraceElement(it, "method", null, 1) }.toTypedArray()
  }

  private fun DiagnosticLog.text(): String {
    assertTrue(flush(MAX_WAIT_MS))
    return files.joinToString("") { it.readText() }
  }

  @Test
  fun neverContainsSecrets() {
    val log = DiagnosticLog(folder.root)
    val error = IOException("Failed https://me:secret4@cdn.example.com/model.litertlm?X-Signature=secret1&id=2")
    log.write('E', "Tag", "Authorization: Bearer secret2, hf_abcdefghSecret3, ms-0123abcd-1234-1234-1234-0123456789ab", error, true)
    // Characters that a link can contain, although a text can also have them around a link.
    log.write('W', "Tag", "https://me:p'a@secret5@example.org/model(1)'s.litertlm?name=(a)'&X-Signature=secret6 failed", null, true)
    log.write('W', "Tag", "https://cdn.example?user=a@example.org&X-Signature=secret7", null, true)

    log.write('W', "Tag", "HTTP 404 for https://lists.example.net:8443/feeds/secret8/models.json", null, true)

    val text = log.text()
    listOf("secret1", "secret2", "Secret3", "secret4", "secret5", "secret6", "secret7", "secret8", "0123456789ab").forEach { assertFalse(it, it in text) }
    listOf("cdn.example.com", "lists.example.net:8443", "DiagnosticLogTest").forEach { assertTrue(it, it in text) }
  }

  @Test
  fun keepsOnlyTheKnownPartsOfAnErrorThatCanQuoteARequest() {
    val jsonError = runCatching { Json.parseToJsonElement("{\"content\": \"private\nprompt") }.exceptionOrNull()!!
    val runtimeError = LiteRtLmJniException(
      "Status Code: 3. Message: INVALID_ARGUMENT: Failed to parse FC tool calls: call:send{to:private\ntext}\n" +
        "=== Source Location Trace: ===\nruntime/conversation/conversation.cc:412",
    )
    val reduced = "LiteRtLmJniException: Status Code: 3 … INVALID_ARGUMENT … Failed to parse FC tool calls " +
      "(text removed, ${runtimeError.message!!.length} characters)"
    mapOf(
      runtimeError to reduced,
      LiteRtLmJniException("Failed to initialize miniaudio decoder, error code: -10") to
        "LiteRtLmJniException: Failed to initialize miniaudio decoder, error code: -10",
      LiteRtLmJniException("INTERNAL: Failed to apply template: Template creation failed: syntax error: unexpected private (in <string>:3)") to
        "LiteRtLmJniException: INTERNAL … Failed to apply template … Template creation failed … syntax error (text removed, 110 characters)",
      // The numbers of the runtime, and the same sentence with private numbers in a quoted request.
      LiteRtLmJniException("Status Code: 3. Message: INVALID_ARGUMENT: Input token ids are too long. Exceeding the maximum number of tokens allowed: 9002 >= 128") to
        "LiteRtLmJniException: Status Code: 3 … INVALID_ARGUMENT … Input token ids are too long. Exceeding the maximum number of tokens allowed: 9002 >= 128 (text removed, 132 characters)",
      LiteRtLmJniException("INTERNAL: Failed to decode base64 blob: Input token ids are too long. Exceeding the maximum number of tokens allowed: 5550100 >= 41") to
        "LiteRtLmJniException: INTERNAL … Failed to decode base64 blob … Input token ids are too long. Exceeding the maximum number of tokens allowed: N >= N (text removed, 131 characters)",
      LiteRtLmJniException("a new error: private") to "LiteRtLmJniException: (text removed, 20 characters)",
      ParserException("No colon in HTTP header in private") to "ParserException: (text removed, 34 characters)",
      runCatching { "private".toInt() }.exceptionOrNull()!! to "NumberFormatException: (text removed, 27 characters)",
      // An error of this app or of Java that repeats the text of its cause.
      IOException("The request failed: ${runtimeError.message}", runtimeError) to
        "IOException: ${reduced.substringAfter(": ").substringBefore(" (").replace("3", "N")} (text removed, ${runtimeError.message!!.length + 20} characters) ← $reduced",
      IOException("The model is not ready", runtimeError) to "IOException: The model is not ready ← $reduced",
      InvalidInputException("input: expected a string or an array") to "InvalidInputException: input: expected a string or an array",
      IOException("Invalid: type 'my private'", InvalidInputException("my private") { "type '$it'" }) to
        "IOException: (text removed, 26 characters) ← InvalidInputException: type 'unknown (10 characters)'",
      // A release build can move the code of a library into a class of this app.
      IllegalStateException("private") to "IllegalStateException: (text removed, 7 characters)",
      IOException("private").createdIn("androidx.work.Data", "kotlinx.io.Buffer") to "IOException: (text removed, 7 characters)",
      IOException("Connection timed out").createdIn("sun.nio.ch.SocketDispatcher", "io.ktor.network.Socket") to "IOException: Connection timed out",
      InvalidMediaException("Invalid image data: private", IllegalArgumentException("private")) to
        "InvalidMediaException: (text removed, 27 characters) ← IllegalArgumentException: (text removed, 7 characters)",
      // The runtime has no prompt when it creates an engine.
      RuntimeException("Load failed", EngineCreationException(LiteRtLmJniException("NOT_FOUND: TF_LITE_PREFILL_DECODE not found"))) to
        "RuntimeException: Load failed ← LiteRtLmJniException: NOT_FOUND: TF_LITE_PREFILL_DECODE not found",
      runCatching { URL("lists.example.net/feeds/private/model.litertlm") }.exceptionOrNull()!! to
        "MalformedURLException: no protocol (text removed, 59 characters)",
      IOException("/data/model.litertlm: open failed: ENOSPC") to "IOException: /data/model.litertlm: open failed: ENOSPC",
    ).forEach { (error, expected) -> assertEquals(expected, describeError(error)) }

    val text = describeError(jsonError)
    assertTrue(text, Regex("JsonDecodingException: Unexpected JSON token at offset \\d+ \\(text removed, \\d+ characters\\)").matches(text))
  }

  /** A prompt can have the text of any known part, and the word after it can be private. */
  @Test
  fun noKnownPartHasAPlaceForOtherWords() {
    val place = Regex("""\\[wWSDpP]|\[|(?<!\\)\.""")
    assertEquals(null, place.find(KNOWN_PARTS.pattern)?.let { KNOWN_PARTS.pattern.drop(it.range.first - 40).take(80) })
  }

  @Test
  fun keepsTheNewestMessagesWithinItsSize() {
    val log = DiagnosticLog(folder.root, maxBytesPerFile = 4_000)
    repeat(300) {
      log.write('I', "Tag", "message $it", null, isImportant = false)
      log.flush(MAX_WAIT_MS)
    }
    assertTrue(log.text().length <= 4_100)
    assertTrue(log.readEnd(1_000).last().endsWith("message 299"))
    // Only a part of them is in the current file.
    assertTrue(log.readEnd(2_100).size > 40)
  }

  @Test
  fun aRepeatedErrorDoesNotPushOutTheImportantMessages() {
    val log = DiagnosticLog(folder.root, maxBytesPerFile = 4_000)
    log.write('I', "Tag", "Model loaded", null, isImportant = true)
    repeat(300) {
      log.write('E', "Tag", "Request failed: 500, id $it", null, isImportant = true)
      log.flush(MAX_WAIT_MS)
    }
    val important = log.readImportant(10_000)
    assertEquals(1 + MAX_SIMILAR_IMPORTANT_PER_HOUR, important.size)
    assertTrue("Model loaded" in important.first())
    assertTrue("id 299" in log.text())
  }

  @Test
  fun aFailureWhileWritingDoesNotEndTheApp() {
    var failures = 0
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { _, _ -> failures++ }
    try {
      val blocked = folder.newFile("not a directory")
      val log = DiagnosticLog(blocked, describeState = { error("no state") })
      log.write('E', "Tag", "lost", null, isImportant = true)
      log.writeNow('E', "Tag", "lost", null)
      log.flush(MAX_WAIT_MS)
      assertTrue(blocked.delete())
      log.write('I', "Tag", "written", null, isImportant = true)
      assertTrue("(2 messages before this one are missing) written" in log.text())
      assertEquals(0, failures)
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previous)
    }
  }

  @Test
  fun writesTheStackTraceOfARepeatedErrorOnce() {
    val log = DiagnosticLog(folder.root)
    val error = IOException("broken")
    repeat(3) { log.write('W', "Tag", "try $it", error, isImportant = true) }
    assertTrue("DiagnosticLogTest" in log.text().substringBefore("try 1"))
    assertEquals(2, Regex("same stack trace").findAll(log.text()).count())
  }

  @Test
  fun joinsBothFilesInTheOrderOfTime() {
    val log = DiagnosticLog(folder.root)
    log.write('I', "Tag", "first", null, isImportant = false, time = 1_000)
    log.write('W', "Tag", "second\nwith a second line", null, isImportant = true, time = 2_000)
    log.write('I', "Tag", "third", null, isImportant = false, time = 3_000)
    log.flush(MAX_WAIT_MS)
    assertEquals(
      listOf("first", "second\n    with a second line", "third"),
      log.readEnd(10_000).map { it.substringAfter("Tag: ") },
    )
  }
}
