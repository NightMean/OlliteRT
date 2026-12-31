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

package com.ollitert.llm.server.floatingmonitor

import com.ollitert.llm.server.common.SecondaryModels
import com.ollitert.llm.server.common.NonChatSettings
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.ollitert.llm.server.diagnostics.Log
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import com.ollitert.llm.server.MainActivity
import com.ollitert.llm.server.OlliteRTLifecycleProvider
import com.ollitert.llm.server.common.EmbeddingMetrics
import com.ollitert.llm.server.common.FloatingInferenceSettings
import com.ollitert.llm.server.common.FloatingMonitorBounds
import com.ollitert.llm.server.common.FloatingMonitorPlacement
import com.ollitert.llm.server.common.FloatingMonitorRest
import com.ollitert.llm.server.common.ModelLoadPhase
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.SpeechMetrics
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.service.thermal.ThermalGuard
import com.ollitert.llm.server.data.prefs.ServerPrefs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OlliteRT.FloatingMonitor"

internal data class FloatingMonitorSnapshot(
  val status: ServerStatus = ServerStatus.STOPPED,
  val modelLoadPhase: ModelLoadPhase = ModelLoadPhase.STARTING,
  val isInferring: Boolean = false,
  val modelName: String? = null,
  val accelerator: String? = null,
  val thinkingEnabled: Boolean = false,
  val mtpEnabled: Boolean = false,
  val requestCount: Long = 0L,
  val decodeSpeed: Double = 0.0,
  val ttfbMs: Long = 0L,
  val errorCount: Long = 0L,
  val startedAtElapsedMs: Long = 0L,
  val inferenceSettings: FloatingInferenceSettings = FloatingInferenceSettings(),
  val mainType: ModelType = ModelType.CHAT,
  /** Null for a type without own settings. A chat model has [inferenceSettings]. */
  val mainSettings: NonChatSettings? = null,
  val secondaryModels: SecondaryModels = SecondaryModels(),
  val embeddingMetrics: EmbeddingMetrics = EmbeddingMetrics(),
  val speechToTextMetrics: SpeechMetrics = SpeechMetrics(),
  val textToSpeechMetrics: SpeechMetrics = SpeechMetrics(),
)

@Singleton
class FloatingMonitorController @Inject constructor(
  @param:ApplicationContext private val context: Context,
  private val lifecycleProvider: OlliteRTLifecycleProvider,
  private val thermalGuard: ThermalGuard,
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val appContext = context.applicationContext
  // Match the proven PR pattern: WindowManager owns the physical-display bounds. Do not ask
  // an application context for Context.display, which is unsupported after backgrounding.
  private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
  private var snapshot = FloatingMonitorSnapshot()
  private var monitorView: FloatingMonitorView? = null
  private var uptimeTicker: Job? = null
  private var rest = FloatingMonitorRest(yPx = 0, heightPx = 0)

  fun start() {
    observe(ServerMetrics.status) { snapshot = snapshot.copy(status = it) }
    observe(ServerMetrics.modelLoadPhase) { snapshot = snapshot.copy(modelLoadPhase = it) }
    observe(ServerMetrics.isInferring) { snapshot = snapshot.copy(isInferring = it) }
    observe(ServerMetrics.activeModelName) { snapshot = snapshot.copy(modelName = it) }
    observe(ServerMetrics.activeAccelerator) { snapshot = snapshot.copy(accelerator = it) }
    observe(ServerMetrics.thinkingEnabled) { snapshot = snapshot.copy(thinkingEnabled = it) }
    observe(ServerMetrics.speculativeDecodingEnabled) { snapshot = snapshot.copy(mtpEnabled = it) }
    observe(ServerMetrics.requestCount) { snapshot = snapshot.copy(requestCount = it) }
    observe(ServerMetrics.lastDecodeSpeed) { snapshot = snapshot.copy(decodeSpeed = it) }
    observe(ServerMetrics.lastTtfbMs) { snapshot = snapshot.copy(ttfbMs = it) }
    observe(ServerMetrics.errorCount) { snapshot = snapshot.copy(errorCount = it) }
    observe(ServerMetrics.startedAtElapsedMs) { snapshot = snapshot.copy(startedAtElapsedMs = it) }
    observe(ServerMetrics.inferenceSettings) { snapshot = snapshot.copy(inferenceSettings = it) }
    observe(ServerMetrics.mainModelType) { snapshot = snapshot.copy(mainType = it) }
    observe(ServerMetrics.mainSettings) { snapshot = snapshot.copy(mainSettings = it) }
    observe(ServerMetrics.secondaryModels) { snapshot = snapshot.copy(secondaryModels = it) }
    observe(ServerMetrics.embeddingMetrics) { snapshot = snapshot.copy(embeddingMetrics = it) }
    observe(ServerMetrics.speechMetrics(ModelType.SPEECH_TO_TEXT)) { snapshot = snapshot.copy(speechToTextMetrics = it) }
    observe(ServerMetrics.speechMetrics(ModelType.TEXT_TO_SPEECH)) { snapshot = snapshot.copy(textToSpeechMetrics = it) }
    observe(lifecycleProvider.appInForeground) { reconcile() }
    reconcile()
  }

  fun reconcile() {
    if (windowManager == null) {
      Log.w(TAG, "WindowManager unavailable; floating monitor cannot be shown")
      return
    }
    if (!shouldShowFloatingMonitor(
        enabled = ServerPrefs.isFloatingMonitorEnabled(context),
        hasOverlayPermission = Settings.canDrawOverlays(context),
        isAppInForeground = lifecycleProvider.isAppInForeground,
        status = snapshot.status,
      )) {
      removeMonitor()
      return
    }
    if (monitorView == null) addMonitor() else render()
  }

  private fun <T> observe(flow: kotlinx.coroutines.flow.StateFlow<T>, update: (T) -> Unit) {
    scope.launch {
      flow.collect {
        update(it)
        reconcile()
      }
    }
  }

  private fun addMonitor() {
    val view = FloatingMonitorView(
      context = appContext,
      thermalState = thermalGuard.state,
      onPlacementChanged = { x, y ->
        updatePosition(x, y, persist = true)
      },
      onPositionChanged = { x, y -> updatePosition(x, y, persist = false) },
      onSizeChanged = { updateLayout() },
      // The window keeps its pixel position after a rotation, which can be outside the new screen area.
      onDisplayChanged = { moveTo(savedPlacement()) },
      onOpenApp = ::openApp,
    )
    monitorView = view
    try {
      windowManager?.addView(view, layoutParams(view, savedPlacement()))
      render()
      uptimeTicker = scope.launch {
        while (true) {
          delay(1_000L)
          monitorView?.render(snapshot, SystemClock.elapsedRealtime())
        }
      }
    } catch (e: RuntimeException) {
      monitorView = null
      Log.w(TAG, "Unable to attach floating monitor", e)
    }
  }

  private fun render() {
    monitorView?.render(snapshot, SystemClock.elapsedRealtime())
  }

  private fun updateLayout() {
    val view = monitorView ?: return
    val manager = windowManager ?: return
    try {
      val current = view.layoutParams as? WindowManager.LayoutParams ?: return
      current.height = view.desiredHeightPx
      current.y = rest.yForHeight(current.height, usableHeightPx())
      manager.updateViewLayout(view, current)
    } catch (e: RuntimeException) {
      Log.w(TAG, "Unable to update floating monitor layout", e)
    }
  }

  fun resetPosition() {
    val defaultPlacement = FloatingMonitorPlacement.DEFAULT
    ServerPrefs.setFloatingMonitorPlacement(context, defaultPlacement.xFraction, defaultPlacement.yFraction)
    moveTo(defaultPlacement)
  }

  private fun savedPlacement(): FloatingMonitorPlacement {
    val (xFraction, yFraction) = ServerPrefs.getFloatingMonitorPlacement(context)
    return FloatingMonitorPlacement(xFraction, yFraction).clamped()
  }

  private fun moveTo(placement: FloatingMonitorPlacement) {
    val view = monitorView ?: return
    val manager = windowManager ?: return
    try {
      manager.updateViewLayout(view, layoutParams(view, placement))
    } catch (e: RuntimeException) {
      Log.w(TAG, "Unable to move floating monitor", e)
    }
  }

  private fun openApp() {
    try {
      appContext.startActivity(MainActivity.openIntent(appContext).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
    } catch (e: RuntimeException) {
      Log.w(TAG, "Unable to open app from floating monitor", e)
    }
  }

  private fun removeMonitor() {
    uptimeTicker?.cancel()
    uptimeTicker = null
    val view = monitorView ?: return
    monitorView = null
    try {
      windowManager?.removeViewImmediate(view)
    } catch (e: RuntimeException) {
      Log.w(TAG, "Unable to remove floating monitor", e)
    }
  }

  private fun layoutParams(view: FloatingMonitorView, placement: FloatingMonitorPlacement): WindowManager.LayoutParams {
    val (x, restingY) = placement.toWindowPosition(displayBounds(), view.desiredWidthPx, view.closedHeightPx)
    rest = FloatingMonitorRest(restingY, view.closedHeightPx)
    val y = rest.yForHeight(view.desiredHeightPx, usableHeightPx())
    return WindowManager.LayoutParams(
      view.desiredWidthPx,
      view.desiredHeightPx,
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.TOP or Gravity.START
      this.x = x
      this.y = y
    }
  }

  private fun updatePosition(x: Int, y: Int, persist: Boolean) {
    val view = monitorView ?: return
    val manager = windowManager ?: return
    try {
      val current = view.layoutParams as? WindowManager.LayoutParams ?: return
      current.x = x
      current.y = y
      manager.updateViewLayout(view, current)
      rest = FloatingMonitorRest(y, view.desiredHeightPx)
      if (persist) {
        val placement = FloatingMonitorPlacement.fromWindowPosition(
          x, y, displayBounds(), view.desiredWidthPx, view.closedHeightPx,
        )
        ServerPrefs.setFloatingMonitorPlacement(context, placement.xFraction, placement.yFraction)
      }
    } catch (e: RuntimeException) {
      Log.w(TAG, "Unable to update floating monitor position", e)
    }
  }

  /** The window starts below the status bar, and the system takes the taps on the navigation bar. */
  private fun usableHeightPx(): Int {
    val manager = requireNotNull(windowManager)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val metrics = manager.currentWindowMetrics
      val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
      )
      return metrics.bounds.height() - bars.top - bars.bottom
    }
    // Before Android 15, this height does not include the bars.
    val resources = appContext.resources
    return (resources.configuration.screenHeightDp * resources.displayMetrics.density).toInt()
  }

  @Suppress("DEPRECATION")
  private fun displayBounds(): FloatingMonitorBounds {
    val manager = requireNotNull(windowManager)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      val bounds = manager.currentWindowMetrics.bounds
      return FloatingMonitorBounds(bounds.width(), bounds.height())
    }

    // Android 10 uses the full display area for this application overlay.
    val size = Point()
    manager.defaultDisplay.getRealSize(size)
    return FloatingMonitorBounds(size.x, size.y)
  }
}
