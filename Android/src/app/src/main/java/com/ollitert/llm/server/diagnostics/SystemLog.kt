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
import java.io.InputStream
import java.io.Writer
import java.util.Scanner
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val SYSTEM_LOG_TIMEOUT_SECONDS = 10L

/** With this tag and this text the app says that it creates an engine. Its next message says that this ended. */
internal const val ENGINE_TAG = "OlliteRT.EngineFactory"
internal const val CREATING_ENGINE = "Creating the engine: "

/** Writes the messages of this app that Android still has, also those of its earlier processes, without private data. */
internal fun copySystemLog(out: Writer, maxLines: Int? = null) {
  val command = listOfNotNull("logcat", "-d", "-v", "threadtime", maxLines?.let { "-t$it" })
  // stderr goes to stdout, so that the process cannot wait for a full stderr buffer.
  val process = ProcessBuilder(command).redirectErrorStream(true).start()
  thread(isDaemon = true, name = "OlliteRT-LogcatTimeout") {
    if (!process.waitFor(SYSTEM_LOG_TIMEOUT_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
  }
  process.inputStream.use { input ->
    withoutPrivateData(linesOf(input)).forEach { out.append(it).append('\n') }
  }
}

/** Only a line feed ends a line of logcat. A carriage return is a part of the message, and Kotlin's readers would split it there. */
internal fun linesOf(logcat: InputStream): Sequence<String> = Scanner(logcat, "UTF-8").useDelimiter("\n").asSequence()

private val LOGCAT_LINE = Regex("""^(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} +(\d+) +(\d+) (\w) (.*?) *: )(.*)""", RegexOption.DOT_MATCHES_ALL)
private val DIVIDER = Regex("""--------- (?:beginning of|switch to) \w+""")

/** The model runtime writes the time, the thread, and the position in its source before each message. */
private val RUNTIME_MESSAGE = Regex("""^[IWEF]\d{4} \d\d:\d\d:\d+\.\d+ +(\d+) (\w+\.(?:cc|h):\d+\]) (.*)""", RegexOption.DOT_MATCHES_ALL)
private val POSITION = Regex("""^\w+\.(?:cc|h):\d+\] """)

/** Android uses the name of the process as the tag, and can keep only its last 15 characters. Android 12 and older also remove the last one. */
private val APP_TAGS = with(BuildConfig.APPLICATION_ID.takeLast(15)) { setOf(BuildConfig.APPLICATION_ID, this, take(14)) }

/** The only line of an abort whose numbers cannot be a part of a request. */
private const val FATAL_SIGNAL = "Fatal signal "

private const val ABORT_MESSAGE = "Abort message: '"

/** The lines of a crash report that say what happened and where. The others can be a part of the abort message. */
private val CRASH_REPORT_LINE = Regex(
  """^(?:(?:\*{3} ){10,}\*{3}|Build fingerprint: '[\w./:-]+'|ABI: '\w+'|pid: \d+, tid: \d+, name: .{1,15} {2}>>> [\w.:]+ <<<|""" +
    """signal \d+ \(SIG\w+\), code -?\d+ \([\w ,]{1,60}\)(?:, fault addr [\w-]+)?(?: \(\w+\))?|Cause: null pointer dereference|backtrace:| +#\d\d pc [0-9a-f]{8,16} .*)$""",
)

/**
 * Decides about each line on its own, because a message can have many lines, Android removes the
 * oldest lines, and lines of other threads can be between them. So a line never depends on the start
 * of its message.
 */
internal fun withoutPrivateData(logcat: Sequence<String>): Sequence<String> {
  // An engine is created before the first conversation, so the runtime has no prompt at that time.
  val processesWithoutPrompt = HashSet<String>()
  return logcat.mapNotNull { line ->
    val match = LOGCAT_LINE.matchEntire(line) ?: return@mapNotNull line.takeIf(DIVIDER::matches)
    val (start, process, thread, level, tag, text) = match.destructured
    if (tag == ENGINE_TAG) {
      if (text.startsWith(CREATING_ENGINE)) processesWithoutPrompt.add(process) else processesWithoutPrompt.remove(process)
    }
    val safeText = when {
      // The diagnostic log has the messages of the app and its crashes, but without private data.
      tag == DIAGNOSTIC_LOG_TAG -> removeSecrets(text)
      tag.startsWith("OlliteRT") || tag == "AndroidRuntime" || tag == "System.err" || tag == "System.out" -> null
      tag == "DEBUG" && text.startsWith(ABORT_MESSAGE) -> ABORT_MESSAGE + knownPartsOfAbort(text.removePrefix(ABORT_MESSAGE).removeSuffix("'")) + "'"
      tag == "DEBUG" -> text.takeIf(CRASH_REPORT_LINE::matches)
      tag == "native" && process !in processesWithoutPrompt -> knownPartsOfRuntimeMessage(text, thread)
      // The reason of an abort, which Android repeats with the name of the app as the tag. Its lines can quote a request.
      level == "F" || (level == "E" && tag in APP_TAGS) -> knownPartsOf(text.replace(POSITION, ""), startsWithError = text.startsWith(FATAL_SIGNAL))
      // The GPU, the NPU, and Android get numbers from the runtime, but no text.
      else -> removeSecrets(text)
    }
    safeText?.let { start + it }
  }
}

/** Null for the second and the next lines of a message. */
private fun knownPartsOfRuntimeMessage(text: String, thread: String): String? {
  val (writer, position, message) = RUNTIME_MESSAGE.matchEntire(text)?.destructured ?: return null
  return if (writer == thread) "$position ${knownPartsOf(message)}" else null
}
