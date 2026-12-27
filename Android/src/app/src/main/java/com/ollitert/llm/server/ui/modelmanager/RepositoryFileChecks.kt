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
package com.ollitert.llm.server.ui.modelmanager

import android.util.Log
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.allowlist.runsOn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private const val TAG = "OlliteRT.FileCheck"
private const val MAX_PARALLEL_FILE_CHECKS = 4

/** Checks repository files a few at a time and reports each result as soon as it is known. */
internal suspend fun checkModelFiles(
  files: List<String>,
  dispatcher: CoroutineDispatcher,
  readTarget: (path: String) -> ModelFileTarget,
  onResult: (path: String, target: ModelFileTarget) -> Unit,
) = coroutineScope {
  val permits = Semaphore(MAX_PARALLEL_FILE_CHECKS)
  files.forEach { path ->
    launch {
      val target = permits.withPermit {
        withContext(dispatcher) {
          try {
            readTarget(path)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            // Network errors can include signed storage links, so log only the error type.
            Log.w(TAG, "Could not check $path: ${e.javaClass.simpleName}")
            ModelFileTarget.Unknown
          }
        }
      }
      onResult(path, target)
    }
  }
}

/**
 * The files that can be listed now. A filename often does not show the chip, so a file is left out
 * until its contents are checked. Otherwise it could be listed first and then disappear. With
 * [waitForAll], nothing is listed until the whole list is final.
 */
internal fun listableFiles(
  files: List<RepositoryFileVariant>,
  importedPaths: Set<String>,
  waitForAll: Boolean,
): List<RepositoryFileVariant> {
  // An imported file that is no longer in the repository is never checked.
  val ready = files.filter { it.target != null || it.path in importedPaths }
  return if (waitForAll && ready.size < files.size) emptyList() else ready
}

/** Whether a file holds NPU code. The filename is used until its contents are known. */
internal val RepositoryFileVariant.needsNpu: Boolean
  get() = when (target) {
    is ModelFileTarget.NpuOnly -> true
    is ModelFileTarget.Portable -> false
    ModelFileTarget.Unknown, null -> isNamedForNpu(path)
  }

/** Why a repository file is listed as unsupported on this phone. */
internal sealed interface UnsupportedReason {
  data class OtherChip(val target: ModelFileTarget.Compiled) : UnsupportedReason
  data object TooLarge : UnsupportedReason
  data object OtherHardware : UnsupportedReason
}

/**
 * Returns null when the file should run on this phone. The file's contents decide which chip it
 * needs; the filename is only a hint for what the contents do not show or could not be read.
 */
internal fun unsupportedReason(
  file: RepositoryFileVariant,
  totalMemory: Long?,
  device: String,
  soc: String,
): UnsupportedReason? {
  val target = file.target
  return when {
    target is ModelFileTarget.Compiled && !target.runsOn(soc) -> UnsupportedReason.OtherChip(target)
    isTooLargeForMemory(file.sizeBytes, totalMemory) -> UnsupportedReason.TooLarge
    target is ModelFileTarget.Compiled -> null
    target is ModelFileTarget.UnnamedChip && !unnamedNpuCodeMayRunOn(file.path, device) -> UnsupportedReason.OtherHardware
    !mayWorkOnDevice(file.path, file.sizeBytes, totalMemory, device) -> UnsupportedReason.OtherHardware
    else -> null
  }
}
