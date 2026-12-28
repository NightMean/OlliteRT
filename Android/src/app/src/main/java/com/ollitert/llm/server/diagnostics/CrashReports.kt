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

import com.ollitert.llm.server.proto.NativeCrash
import java.io.InputStream

private const val MAX_NATIVE_FRAMES = 40
private const val MAX_MAIN_THREAD_LINES = 60

/** The text form of Android's native crash report, reduced to the thread that crashed. */
internal fun describeNativeCrash(report: InputStream): String {
  val crash = NativeCrash.parseFrom(report)
  val signal = crash.signalInfo
  return buildString {
    append("signal ${signal.number} (${signal.name}), code ${signal.code} (${signal.codeName})")
    if (signal.hasFaultAddress) append(", fault address 0x${java.lang.Long.toHexString(signal.faultAddress)}")
    if (crash.abortMessage.isNotEmpty()) append("\nabort message: ${knownPartsOfAbort(crash.abortMessage)}")
    crash.causesList.forEach { append("\ncause: ${it.humanReadable}") }
    val thread = crash.threadsMap[crash.tid] ?: return@buildString
    append("\nthread '${thread.name}'")
    thread.currentBacktraceList.take(MAX_NATIVE_FRAMES).forEachIndexed { index, frame ->
      append("\n  #%02d pc %016x %s".format(java.util.Locale.US, index, frame.relPc, frame.fileName))
      if (frame.functionName.isNotEmpty()) append(" (${frame.functionName}+${frame.functionOffset})")
      if (frame.buildId.isNotEmpty()) append(" (BuildId: ${frame.buildId})")
    }
  }
}

/** What the main thread did, from the report of an app that did not respond. */
internal fun mainThreadOf(report: String): String =
  report.lineSequence().dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }.take(MAX_MAIN_THREAD_LINES).joinToString("\n")
