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

import android.app.ActivityManager
import android.content.Context
import android.os.Debug

/** Current memory use of the app and the device, in bytes. */
data class MemoryReading(
  val nativeHeapBytes: Long,
  val appHeapUsedBytes: Long,
  val appTotalPssBytes: Long,
  val deviceAvailRamBytes: Long,
  val deviceTotalRamBytes: Long,
) {
  companion object {
    /**
     * Reads files in /proc, so do not call it on the main thread.
     *
     * PSS comes from [Debug.getPss], because Android limits
     * ActivityManager.getProcessMemoryInfo() to one new value in about 5 minutes.
     */
    fun read(context: Context): MemoryReading {
      val device = ActivityManager.MemoryInfo()
      (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(device)
      val runtime = Runtime.getRuntime()
      return MemoryReading(
        nativeHeapBytes = Debug.getNativeHeapAllocatedSize(),
        appHeapUsedBytes = runtime.totalMemory() - runtime.freeMemory(),
        appTotalPssBytes = Debug.getPss() * 1024L,
        deviceAvailRamBytes = device.availMem,
        deviceTotalRamBytes = device.totalRamBytes,
      )
    }
  }
}

/**
 * The RAM that the phone is sold with. Android reports a little less in [ActivityManager.MemoryInfo.totalMem].
 * Its advertisedMem can be much more, because some phones add the storage that they use as extra RAM.
 */
internal val ActivityManager.MemoryInfo.totalRamBytes: Long
  get() = soldRamBytes(totalMem)

internal fun soldRamBytes(usableBytes: Long): Long =
  SOLD_RAM_GB.map { it * BYTES_PER_GB }.firstOrNull { it >= usableBytes } ?: usableBytes

private val SOLD_RAM_GB = listOf(2, 3, 4, 6, 8, 10, 12, 16, 18, 20, 24, 32)
private const val BYTES_PER_GB = 1L shl 30
