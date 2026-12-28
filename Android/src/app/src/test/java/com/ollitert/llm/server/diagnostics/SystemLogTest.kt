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

import com.ollitert.llm.server.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Test

private const val DIVIDER = "--------- beginning of main"

class SystemLogTest {
  private fun line(tag: String, text: String, level: String = "I", process: Int = 4028, thread: Int = 4030) =
    "12-28 01:22:52.110  $process  $thread $level ${tag.padEnd(8)}: $text"

  private fun runtime(message: String, thread: Int = 4030, process: Int = 4028) =
    line("native", "E1228 01:22:52.110123    4030 conversation.cc:412] $message", "E", process, thread)

  private fun filtered(vararg lines: String): List<String> = withoutPrivateData(linesOf(lines.joinToString("\n").byteInputStream())).toList()

  @Test
  fun keepsOnlyTheKnownPartsOfAMessageOfTheRuntime() {
    val position = line("native", "conversation.cc:412] ", "E")
    assertEquals(
      listOf(DIVIDER, "${position}INVALID_ARGUMENT … Failed to parse tool calls (text removed, 59 characters)", "$position(text removed, 7 characters)"),
      filtered(
        DIVIDER,
        // The rest of a message whose start Android already removed.
        line("native", "private"),
        runtime("INVALID_ARGUMENT: Failed to parse tool calls: call:private\r"),
        // The next lines of a message, and a prompt that looks like a line of this log.
        line("native", "private"),
        line("native", "E1228 01:22:52.110123    4031 conversation.cc:412] private"),
        "12-28 private",
        runtime("private"),
      ),
    )
  }

  @Test
  fun keepsTheMessagesOfTheRuntimeWhileItCreatesAnEngine() {
    val message = "NOT_FOUND: TF_LITE_PREFILL_DECODE not found in the model"
    val reduced = runtime("NOT_FOUND (text removed, ${message.length} characters)").replace(Regex("E1228 \\S+ +4030 "), "")
    val creating = line(ENGINE_TAG, "${CREATING_ENGINE}model on GPU")
    assertEquals(
      listOf(runtime(message), reduced.replace("  4028  ", "  4029  "), reduced),
      filtered(creating, runtime(message), runtime(message, process = 4029), line(ENGINE_TAG, "Creating the conversation"), runtime(message)),
    )
  }

  @Test
  fun keepsTheReasonAndThePlaceOfANativeCrashWithoutQuotedText() {
    val jniError = "JNI DETECTED ERROR IN APPLICATION: input is not valid Modified UTF-8: illegal start byte 0xf0"
    val safeReason = "JNI DETECTED ERROR IN APPLICATION: input is not valid Modified UTF-8 (text removed, ${jniError.length} characters)"
    val frame = line("DEBUG", "      #00 pc 0000000000051724  /apex/com.android.runtime/lib64/bionic/libc.so (abort+164)", "F")
    val signal = line("DEBUG", "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0000000000000010", "F")
    val app = BuildConfig.APPLICATION_ID.takeLast(15)
    assertEquals(
      listOf(
        line(app, "JNI DETECTED ERROR IN APPLICATION (text removed, ${jniError.length} characters)", "F"), line(app, "Limit of N bytes exceeded (text removed, 31 characters)", "F"),
        line("DEBUG", "Abort message: '$safeReason'", "F"), signal, frame, line("tflite", "Replacing 12 out of 40 node(s)"),
      ),
      filtered(
        line(app, jniError, "F"), line(app, "java_vm_ext.cc:577] Limit of 5550100 bytes exceeded", "F"),
        line("DEBUG", "Abort message: '$jniError'", "F"), line("DEBUG", "string: 'private'", "F"), signal, frame,
        line("tflite", "Replacing 12 out of 40 node(s)"), line("OlliteRT.ToolCallParser", "private", "W"), line("AndroidRuntime", "private", "E"),
      ),
    )
  }
}
