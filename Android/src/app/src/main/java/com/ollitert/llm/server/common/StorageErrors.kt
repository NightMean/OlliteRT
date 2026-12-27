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

package com.ollitert.llm.server.common

import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

/**
 * Android gives a failed file write the system error as its cause. Little free space alone does
 * not show this: a broken connection can occur on an almost full phone too.
 */
internal fun Throwable.isCausedByFullStorage(): Boolean =
  generateSequence(this) { it.cause }.any { cause ->
    cause is SQLiteFullException ||
      (cause is ErrnoException && (cause.errno == OsConstants.ENOSPC || cause.errno == OsConstants.EDQUOT))
  }

/** Like [File.mkdirs], but a failure has the system error as its cause. */
internal fun createDirectories(directory: File) {
  if (directory.isDirectory || directory.mkdirs()) return
  // mkdirs() hides the reason, so repeat the step that failed.
  val firstMissing = generateSequence(directory) { it.parentFile }.takeWhile { !it.exists() }.lastOrNull()
  try {
    firstMissing?.let { Os.mkdir(it.path, OsConstants.S_IRWXU) }
  } catch (e: ErrnoException) {
    throw IOException("Could not create a directory", e)
  }
  if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create a directory")
}
