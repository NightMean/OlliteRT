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

import android.os.Looper
import com.ollitert.llm.server.common.createDirectories
import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal const val DIAGNOSTIC_LOG_TAG = "OlliteRT.DiagnosticLog"
private const val MAX_QUEUED_LINES = 500
private const val MAX_MESSAGE_CHARS = 2_000

private const val IDLE_THREAD_SECONDS = 30L
private const val MAX_TRACKED_MESSAGES = 200
private const val COMPARED_CHARS = 80
private const val HOUR_MS = 3_600_000L
internal const val MAX_SIMILAR_IMPORTANT_PER_HOUR = 5

/** A log file with a fixed maximum size. The older half is dropped when it is full. */
private class RollingFile(directory: File, name: String, private val maxBytes: Long) {
  private val current = File(directory, "$name.log")
  private val previous = File(directory, "$name.old.log")

  /** Stack traces that the current file already contains, so that a repeated error stays short. */
  private val traces = HashSet<String>()

  val files: List<File> get() = listOf(previous, current).filter { it.exists() }

  fun append(message: String, trace: String?) {
    if (current.length() >= maxBytes / 2) {
      previous.delete()
      // A file that cannot be moved must not grow without a limit.
      if (!current.renameTo(previous)) current.writeText("")
      traces.clear()
    }
    val text = listOfNotNull(message, if (trace in traces) "(same stack trace as before)" else trace).joinToString("\n")
    current.appendText(text.trimEnd().replace("\n", "\n    ") + "\n")
    trace?.let(traces::add)
  }

  /** Also from the previous file, because the current one is almost empty after a change of files. */
  fun readEnd(maxBytes: Int): List<String> {
    val restBytes = maxBytes - current.length()
    return (if (restBytes > 0) readEnd(previous, restBytes.toInt()) else emptyList()) + readEnd(current, maxBytes)
  }

  private fun readEnd(file: File, maxBytes: Int): List<String> {
    val size = file.length()
    if (size == 0L) return emptyList()
    val start = (size - maxBytes).coerceAtLeast(0)
    val bytes = ByteArray((size - start).toInt())
    RandomAccessFile(file, "r").use {
      it.seek(start)
      it.readFully(bytes)
    }
    val messages = String(bytes, Charsets.UTF_8).trimEnd().split(NEXT_MESSAGE)
    // The first message is incomplete when the text starts in the middle of the file.
    return if (start == 0L) messages else messages.drop(1)
  }

  private companion object {
    val NEXT_MESSAGE = Regex("\n(?=\\S)")
  }
}

/**
 * A small log on disk that survives crashes and restarts, so that a problem can be examined
 * after it happened. It never contains prompts or answers.
 *
 * Each message goes to the file at once, so the data of a killed process is not lost.
 */
internal class DiagnosticLog(
  private val directory: File,
  maxBytesPerFile: Long = 1L shl 20,
  private val describeState: () -> String? = { null },
) {
  private val important = RollingFile(directory, "important", maxBytesPerFile)
  private val details = RollingFile(directory, "details", maxBytesPerFile)
  private val fileLock = Any()
  private val lostMessages = AtomicInteger()
  private var isWriteFailureReported = false

  private class Repetition(var since: Long, var count: Int = 0)

  private val repetitions = object : LinkedHashMap<String, Repetition>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Repetition>) = size > MAX_TRACKED_MESSAGES
  }

  private val writer = ThreadPoolExecutor(
    1, 1, IDLE_THREAD_SECONDS, TimeUnit.SECONDS, ArrayBlockingQueue(MAX_QUEUED_LINES),
  ) { task -> Thread(task, "OlliteRT-DiagnosticLog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    .apply { allowCoreThreadTimeOut(true) }

  fun write(
    level: Char,
    tag: String,
    message: String,
    error: Throwable?,
    isImportant: Boolean,
    time: Long = System.currentTimeMillis(),
    hasState: Boolean = level == 'E',
  ) {
    try {
      // A message can contain a value of a client with many MB, and many messages can wait.
      val text = message.take(MAX_UNFILTERED_CHARS)
      // A client that repeats a failing request all day must not push out the rest.
      val file = if (isImportant && !isRepeatedOften("$level$tag$text", time)) important else details
      val needsState = hasState && file === important
      // An error needs the memory of this moment, but the main thread must not wait for it.
      val stateOfError = if (needsState && level == 'E' && Looper.myLooper() != Looper.getMainLooper()) stateOrNull() else null
      // The text of an error can be as long, so the queue must not hold the error itself.
      val errorText = orNull { error?.let(::describeError) }
      val trace = orNull { error?.let(::stackTraceOf) }
      writer.execute {
        append(file, time, level, tag, text, errorText, trace)
        val state = stateOfError ?: if (needsState) stateOrNull() else null
        if (state != null) append(file, time, level, tag, "State: $state")
      }
    } catch (_: Throwable) {
      // The queue is full, or there is no memory, also not for the writer thread, which ends when it
      // has no work. The caller often handles a failure and must still clean up.
      lostMessages.incrementAndGet()
    }
  }

  /** Writes in the thread of the caller, for a process that is about to end. */
  fun writeNow(level: Char, tag: String, message: String, error: Throwable?) {
    val time = System.currentTimeMillis()
    append(important, time, level, tag, message, orNull { error?.let(::describeError) }, orNull { error?.let(::stackTraceOf) })
    // After the message, because this can fail or take long in a broken process.
    stateOrNull()?.let { append(important, time, level, tag, "State: $it") }
  }

  private fun isRepeatedOften(message: String, time: Long): Boolean = synchronized(repetitions) {
    val repetition = repetitions.getOrPut(message.filterNot(Char::isDigit).take(COMPARED_CHARS)) { Repetition(time) }
    if (time - repetition.since !in 0..HOUR_MS) {
      repetition.since = time
      repetition.count = 0
    }
    ++repetition.count > MAX_SIMILAR_IMPORTANT_PER_HOUR
  }

  private fun stateOrNull(): String? = orNull(describeState)

  /** The message itself must be written also when its details fail, for example without memory. */
  private fun orNull(details: () -> String?): String? = try {
    details()
  } catch (_: Throwable) {
    null
  }

  private fun append(
    file: RollingFile,
    time: Long,
    level: Char,
    tag: String,
    message: String,
    errorText: String? = null,
    trace: String? = null,
  ) {
    val lost = lostMessages.get()
    try {
      val text = buildString {
        append(timestamp(time)).append(' ').append(level).append('/').append(tag).append(": ")
        if (lost > 0) append("($lost messages before this one are missing) ")
        append(removeSecrets(message).take(MAX_MESSAGE_CHARS))
        if (errorText != null) append("\nError: ").append(errorText)
      }
      synchronized(fileLock) {
        createDirectories(directory)
        file.append(text, trace)
        isWriteFailureReported = false
      }
      lostMessages.addAndGet(-lost)
    } catch (e: Throwable) {
      // Also OutOfMemoryError: a log must never end the app that it describes.
      lostMessages.incrementAndGet()
      // Not our own Log, which would come back here.
      if (!isWriteFailureReported) android.util.Log.w(DIAGNOSTIC_LOG_TAG, "Could not write the diagnostic log", e)
      isWriteFailureReported = true
    }
  }

  /** Waits until the messages of all earlier [write] calls are in the file. */
  fun flush(timeoutMs: Long): Boolean {
    val done = CountDownLatch(1)
    return try {
      writer.execute(done::countDown)
      done.await(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: RejectedExecutionException) {
      false
    }
  }

  /** The newest messages of both files in the order of their time. */
  fun readEnd(maxBytesPerFile: Int): List<String> =
    synchronized(fileLock) { important.readEnd(maxBytesPerFile) + details.readEnd(maxBytesPerFile) }.sortedBy { it.take(TIMESTAMP_CHARS) }

  fun readImportant(maxBytes: Int): List<String> = synchronized(fileLock) { important.readEnd(maxBytes) }

  /** All files, the important messages first. */
  val files: List<File> get() = important.files + details.files

  companion object {
    private const val TIMESTAMP_CHARS = 23
    private val TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    internal fun timestamp(time: Long): String = TIMESTAMP.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))
  }
}
