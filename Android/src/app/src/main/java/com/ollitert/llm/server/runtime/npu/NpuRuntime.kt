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
package com.ollitert.llm.server.runtime.npu

import android.content.Context
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SOC
import com.ollitert.llm.server.common.hasMediaTekNpu
import com.ollitert.llm.server.common.hexagonNpuOf
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.getAcceptedNpuLicense
import com.ollitert.llm.server.data.prefs.setAcceptedNpuLicense
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.worker.isStorageFull
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal fun isNpuLabel(accelerator: String): Boolean =
  accelerator == Accelerator.NPU.label || accelerator == Accelerator.TPU.label

/** True when model settings select the NPU for the text or the image part. */
internal fun usesNpu(configValues: Map<String, Any>): Boolean =
  listOf(ConfigKeys.ACCELERATOR, ConfigKeys.VISION_ACCELERATOR).any { isNpuLabel(configValues[it.id].toString()) }

internal val Model.usesNpu: Boolean get() = usesNpu(configValues)

/**
 * Provides the NPU libraries of this phone.
 *
 * The APK holds the libraries for Google Tensor and MediaTek chips. Qualcomm's libraries have their own
 * licence, so they are downloaded after the user accepts it. Each chip maker gets a folder of its own
 * because LiteRT uses the first dispatch library that it finds in a folder, in no fixed order.
 */
internal object NpuRuntime {
  private const val TAG = "OlliteRT.NpuRuntime"
  private const val FOLDER = "npu-libs"
  private const val BUNDLED_FOLDER = "npu-lib"
  const val LICENSE_ASSET = "qualcomm_npu_license.pdf"

  /** Fewer attempts than at a server start, because the user waits and can try again. */
  val INTERACTIVE_RETRY_DELAYS_MS = listOf(1_000L)

  private class Download(val id: String, val files: List<NpuLibraryFile>)

  /** What this phone must download, or null when the APK holds all the libraries that can help it. */
  private val download: Download? by lazy {
    hexagonNpuOf(SOC)?.let { npu ->
      QualcommNpuPackages.hexagonFiles[npu.version]?.let { files ->
        Download(
          id = "litert-${QualcommNpuPackages.LITERT_VERSION}-qnn-${QualcommNpuPackages.QNN_VERSION}-v${npu.version}",
          files = QualcommNpuPackages.sharedFiles + files,
        )
      }
    }
  }

  val downloadBytes: Long get() = download?.files.orEmpty().sumOf { it.compressedSize.toLong() }

  private val _downloadedBytes = MutableStateFlow<Long?>(null)

  /** Progress towards [downloadBytes], or null while no download runs. */
  val downloadedBytes: StateFlow<Long?> = _downloadedBytes.asStateFlow()

  /** True when a model can use the NPU without a licence question or a download. */
  fun isReady(context: Context): Boolean {
    val download = download ?: return true
    return !needsLicense(context) && store(context).find(download.id, download.files) != null
  }

  private fun store(
    context: Context,
    retryDelaysMs: List<Long> = STARTUP_RETRY_DELAYS_MS,
    isCancelled: () -> Boolean = { false },
  ) = NpuLibraryStore(
    root = File(context.noBackupFilesDir, FOLDER),
    retryDelaysMs = retryDelaysMs,
    onProgress = { _downloadedBytes.value = it },
    isCancelled = isCancelled,
  )

  /** True when the user must accept a licence before a model can use the NPU of this phone. */
  fun needsLicense(context: Context): Boolean =
    download != null && ServerPrefs.getAcceptedNpuLicense(context) != QualcommNpuPackages.LICENSE_ID

  fun acceptLicense(context: Context) = ServerPrefs.setAcceptedNpuLicense(context, QualcommNpuPackages.LICENSE_ID)

  /**
   * Returns the folder with the NPU libraries. Downloads them first when they are missing, so call
   * it from a background thread. This also runs without a user, for example after an app update.
   * The download stops when [isCancelled] returns true.
   *
   * @throws IOException with a text for the user
   */
  @Synchronized
  fun libraryDir(
    context: Context,
    retryDelaysMs: List<Long> = STARTUP_RETRY_DELAYS_MS,
    isCancelled: () -> Boolean = { false },
  ): String {
    val download = download ?: return bundledLibraryDir(context)
    if (needsLicense(context)) throw IOException(context.getString(R.string.error_npu_license_needed))
    val store = store(context, retryDelaysMs, isCancelled)
    store.find(download.id, download.files)?.let { return it.path }

    val size = "%.1f MB".format(Locale.US, downloadBytes / 1_000_000.0)
    Log.i(TAG, "Downloading ${download.id} ($size)")
    addEvent("Downloading NPU libraries ($size)")
    _downloadedBytes.value = 0
    val folder = try {
      store.install(download.id, download.files)
    } catch (e: IOException) {
      Log.e(TAG, "NPU library download failed", e)
      val cause = when {
        isStorageFull(e) -> context.getString(R.string.download_error_disk_full)
        e is SocketTimeoutException -> context.getString(R.string.download_error_timeout)
        e is UnknownHostException -> context.getString(R.string.download_error_no_internet)
        e is SocketException -> context.getString(R.string.download_error_connection_lost)
        else -> e.message ?: e.javaClass.simpleName
      }
      throw IOException(context.getString(R.string.error_npu_download_failed, cause), e)
    } finally {
      _downloadedBytes.value = null
    }
    addEvent("NPU libraries installed (LiteRT ${QualcommNpuPackages.LITERT_VERSION}, QNN ${QualcommNpuPackages.QNN_VERSION})")
    return folder.path
  }

  /**
   * Returns a folder that holds only a link to the dispatch library of this phone's chip maker. The
   * link is made again each time because the folder of the APK's libraries moves with an app update.
   */
  internal fun bundledLibraryDir(context: Context, soc: String = SOC): String {
    val name = if (hasMediaTekNpu(soc)) "libLiteRtDispatch_MediaTek.so" else "libLiteRtDispatch_GoogleTensor.so"
    val folder = File(context.codeCacheDir, BUNDLED_FOLDER)
    folder.deleteRecursively()
    Files.createDirectories(folder.toPath())
    Files.createSymbolicLink(File(folder, name).toPath(), File(context.applicationInfo.nativeLibraryDir, name).toPath())
    return folder.path
  }

  private fun addEvent(text: String) = RequestLogStore.addEvent(text, level = LogLevel.INFO, category = EventCategory.MODEL)
}
