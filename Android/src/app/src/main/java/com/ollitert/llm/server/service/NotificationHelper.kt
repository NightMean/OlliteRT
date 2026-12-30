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
import com.ollitert.llm.server.diagnostics.Log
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
  ): Notification {
    val builder = NotificationCompat.Builder(context, CHANNEL_ID)
      .setContentTitle(title)
      .setContentText(text)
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
  ) {
    val notification = build(context, title, text, contentIntent, stopIntent, copyIntent, resetPositionIntent, showProgress, onlyAlertOnce)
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
    endpointUrl: String,
    contentIntent: PendingIntent,
    stopIntent: PendingIntent?,
    copyIntent: PendingIntent?,
    resetPositionIntent: PendingIntent?,
    cachedUpdateVersion: String?,
    thermal: ThermalSnapshot?,
  ) {
    val text = buildRunningNotificationText(
      context = context,
      modelName = modelName,
      endpointUrl = endpointUrl,
      cachedUpdateVersion = cachedUpdateVersion,
      thermal = thermal,
    )
    val title = when {
      thermal?.waitingForReading == true -> R.string.notif_server_paused_title
      thermal?.pause != null -> R.string.notif_server_cooling_title
      else -> R.string.notif_server_running_title
    }
    update(
      context = context,
      title = context.getString(title),
      text = text,
      contentIntent = contentIntent,
      stopIntent = stopIntent,
      copyIntent = copyIntent,
      resetPositionIntent = resetPositionIntent,
      onlyAlertOnce = true,
    )
  }

  internal fun buildRunningNotificationText(
    context: Context,
    modelName: String,
    endpointUrl: String,
    cachedUpdateVersion: String?,
    thermal: ThermalSnapshot? = null,
  ): String = buildString {
    // Android usually shows only the first line when the notification is collapsed.
    if (thermal?.pause == ThermalPause.ANDROID) {
      appendLine(context.getString(R.string.notif_thermal_android))
    }
    if (thermal?.batteryHot == true) {
      val battery = thermal.batteryTenthsC
      appendLine(
        if (battery == null) context.getString(R.string.notif_thermal_waiting_battery, thermal.resumeBelowC)
        else context.getString(R.string.notif_thermal_battery, battery / 10.0, thermal.resumeBelowC),
      )
    } else if (thermal?.pause == ThermalPause.UNAVAILABLE) {
      appendLine(context.getString(R.string.notif_thermal_waiting))
    }
    if (ServerPrefs.isNotifShowRequestCount(context)) {
      val count = ServerMetrics.requestCount.value
      append(context.resources.getQuantityString(R.plurals.notif_server_body_requests, count.toInt(), count))
      append("\n")
    }
    append(context.getString(R.string.notif_server_body_model, modelName))
    append("\n")
    append(context.getString(R.string.notif_server_body_url, endpointUrl))
    if (cachedUpdateVersion != null) {
      append("\n")
      append(context.getString(R.string.notif_server_body_update, cachedUpdateVersion.removePrefix("v")))
    }
  }
}
