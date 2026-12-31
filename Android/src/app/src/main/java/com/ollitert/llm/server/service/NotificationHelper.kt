/*
 * Copyright 2025 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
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

package com.ollitert.llm.server.service

import com.ollitert.llm.server.common.SecondaryModelState
import com.ollitert.llm.server.common.SecondaryModels
import com.ollitert.llm.server.common.activeName
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.service.thermal.ThermalPause
import com.ollitert.llm.server.service.thermal.ThermalSnapshot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.ui.common.shortLabelResId
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.isNotifShowRequestCount

/**
 * Builds and updates the foreground service notification for ServerService.
 * Extracted to isolate notification construction from service lifecycle and
 * inference concerns.
 *
 * The server notification supports three states:
 * - **Loading:** indeterminate progress bar, no action buttons
 * - **Running:** thermal availability, model name, request count, API URL, Stop/Copy actions
 * - **Error:** error message, Stop action only
 */
object NotificationHelper {

  private const val TAG = "OlliteRT.Notify"
  const val CHANNEL_ID = "ollitert-server"
  const val NOTIFICATION_ID = 42

  /** Creates the notification channel. Safe to call multiple times. */
  fun createChannel(context: Context) {
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    if (mgr == null) {
      Log.e(TAG, "NotificationManager unavailable — cannot create channel")
      return
    }
    val ch = NotificationChannel(
      CHANNEL_ID,
      context.getString(R.string.llm_http_channel_name),
      NotificationManager.IMPORTANCE_LOW,
    )
    mgr.createNotificationChannel(ch)
  }

  /**
   * Builds a foreground notification. Does not post it — the caller must
   * pass it to [android.app.Service.startForeground] or [NotificationManager.notify].
   *
   * @param collapsedText Shown until the user expands the notification. Android puts it in one line and cuts the end.
   */
  fun build(
    context: Context,
    title: String,
    text: String,
    contentIntent: PendingIntent,
    stopIntent: PendingIntent? = null,
    copyIntent: PendingIntent? = null,
    resetPositionIntent: PendingIntent? = null,
    showProgress: Boolean = false,
    onlyAlertOnce: Boolean = false,
    collapsedText: String = text,
  ): Notification {
    val builder = NotificationCompat.Builder(context, CHANNEL_ID)
      .setContentTitle(title)
      .setContentText(collapsedText)
      .setStyle(NotificationCompat.BigTextStyle().bigText(text))
      .setSmallIcon(R.mipmap.ic_launcher_monochrome)
      .setContentIntent(contentIntent)
      .setOnlyAlertOnce(onlyAlertOnce)
      .setOngoing(true)
    if (stopIntent != null) {
      builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, context.getString(R.string.notif_action_stop_server), stopIntent)
    }
    if (copyIntent != null) {
      builder.addAction(android.R.drawable.ic_menu_share, context.getString(R.string.notif_action_copy_url), copyIntent)
    }
    if (resetPositionIntent != null && ServerPrefs.isFloatingMonitorEnabled(context)) {
      builder.addAction(android.R.drawable.ic_menu_revert, context.getString(R.string.notif_action_reset_monitor_position), resetPositionIntent)
    }
    if (showProgress) {
      builder.setProgress(0, 0, true) // indeterminate progress bar
    }
    return builder.build()
  }

  /**
   * Builds and immediately posts a notification update via [NotificationManager].
   * Used after the initial [android.app.Service.startForeground] call to update
   * the notification content (loading → running, running → error, etc.).
   */
  fun update(
    context: Context,
    title: String,
    text: String,
    contentIntent: PendingIntent,
    stopIntent: PendingIntent? = null,
    copyIntent: PendingIntent? = null,
    resetPositionIntent: PendingIntent? = null,
    showProgress: Boolean = false,
    onlyAlertOnce: Boolean = false,
    collapsedText: String = text,
  ) {
    val notification = build(
      context, title, text, contentIntent, stopIntent, copyIntent, resetPositionIntent, showProgress, onlyAlertOnce, collapsedText,
    )
    val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    if (mgr == null) {
      Log.e(TAG, "NotificationManager unavailable — cannot update notification")
      return
    }
    mgr.notify(NOTIFICATION_ID, notification)
  }

  /** Android removes the notification of a stopped service itself, but not a later update of it. */
  fun cancel(context: Context) {
    (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(NOTIFICATION_ID)
  }

  /**
   * Refreshes the "Running" notification with the current model/URL, optional request count
   * (only when the "Show Request Count" preference is enabled), and optional update-available badge.
   *
   * @param cachedUpdateVersion The version string from the background update checker,
   *   or null if no update is available. Appended as a subtle extra line.
   */
  internal fun refreshRunning(
    context: Context,
    modelName: String,
    modelType: ModelType,
    secondaryModels: SecondaryModels,
    endpointUrl: String,
    contentIntent: PendingIntent,
    stopIntent: PendingIntent?,
    copyIntent: PendingIntent?,
    resetPositionIntent: PendingIntent?,
    cachedUpdateVersion: String?,
    thermal: ThermalSnapshot?,
  ) {
    fun text(collapsed: Boolean) = buildRunningNotificationText(
      context = context,
      modelName = modelName,
      modelType = modelType,
      secondaryModels = secondaryModels,
      endpointUrl = endpointUrl,
      cachedUpdateVersion = cachedUpdateVersion,
      thermal = thermal,
      collapsed = collapsed,
    )
    val title = when {
      thermal?.waitingForReading == true -> R.string.notif_server_paused_title
      thermal?.pause != null -> R.string.notif_server_cooling_title
      else -> R.string.notif_server_running_title
    }
    update(
      context = context,
      title = context.getString(title),
      text = text(collapsed = false),
      collapsedText = text(collapsed = true),
      contentIntent = contentIntent,
      stopIntent = stopIntent,
      copyIntent = copyIntent,
      resetPositionIntent = resetPositionIntent,
      onlyAlertOnce = true,
    )
  }

  /** @param collapsed With more than one model, leaves out what Android would cut from its single line. */
  internal fun buildRunningNotificationText(
    context: Context,
    modelName: String,
    endpointUrl: String,
    cachedUpdateVersion: String?,
    thermal: ThermalSnapshot? = null,
    modelType: ModelType = ModelType.CHAT,
    secondaryModels: SecondaryModels = SecondaryModels(),
    collapsed: Boolean = false,
  ): String {
    val short = collapsed && secondaryModels.states.isNotEmpty()
    fun modelLine(type: ModelType, name: String) =
      if (type == ModelType.CHAT) context.getString(R.string.notif_server_body_model, name)
      else context.getString(R.string.notif_server_body_model_of_type, context.getString(type.shortLabelResId), name)
    return buildList {
      // Problems come first, because Android cuts the end when the notification is collapsed.
      if (thermal?.pause == ThermalPause.ANDROID) {
        add(context.getString(R.string.notif_thermal_android))
      }
      if (thermal?.batteryHot == true) {
        val battery = thermal.batteryTenthsC
        add(
          if (battery == null) context.getString(R.string.notif_thermal_waiting_battery, thermal.resumeBelowC)
          else context.getString(R.string.notif_thermal_battery, battery / 10.0, thermal.resumeBelowC),
        )
      } else if (thermal?.pause == ThermalPause.UNAVAILABLE) {
        add(context.getString(R.string.notif_thermal_waiting))
      }
      val failed = secondaryModels.states.mapNotNull { (type, state) -> (state as? SecondaryModelState.Failed)?.let { type to it } }
      for ((type, state) in failed) {
        add(
          context.getString(
            if (state.isLowRam) R.string.notif_server_body_low_ram else R.string.notif_server_body_load_failed,
            context.getString(type.shortLabelResId),
          ),
        )
      }
      if (short && failed.isNotEmpty()) return@buildList
      if (ServerPrefs.isNotifShowRequestCount(context)) {
        val count = ServerMetrics.requestCount.value
        add(context.resources.getQuantityString(R.plurals.notif_server_body_requests, count.toInt(), count))
      }
      val running = secondaryModels.states.values.filterIsInstance<SecondaryModelState.Running>()
      if (!short || running.isEmpty()) add(modelLine(modelType, modelName))
      else if (running.size == 1) add(context.getString(R.string.notif_server_body_two_models, modelName, running.single().modelName))
      else add(context.getString(R.string.notif_server_body_more_models, modelName, running.size))
      if (short) return@buildList
      for ((type, state) in secondaryModels.states) {
        when (state) {
          is SecondaryModelState.Running -> add(modelLine(type, state.modelName))
          is SecondaryModelState.Loading, is SecondaryModelState.Waiting ->
            add(context.getString(R.string.notif_server_body_model_loading, modelLine(type, state.activeName.orEmpty())))
          is SecondaryModelState.Failed, SecondaryModelState.None -> Unit
        }
      }
      add(context.getString(R.string.notif_server_body_url, endpointUrl))
      if (cachedUpdateVersion != null) {
        add(context.getString(R.string.notif_server_body_update, cachedUpdateVersion.removePrefix("v")))
      }
    }.joinToString(if (short) " · " else "\n")
  }
}
