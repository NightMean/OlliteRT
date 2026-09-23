/*
 * Copyright 2025-2026 @NightMean (https://github.com/NightMean)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ollitert.llm.server.worker

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.ollitert.llm.server.OlliteRTLifecycleProvider
import com.ollitert.llm.server.R
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class DownloadCompletionNotifierTest(
  private val sdkInt: Int,
  private val runtimePermissionRequired: Boolean,
) {
  private val context = mockk<Context>()
  private val packageManager = mockk<PackageManager>()
  private val manager = mockk<NotificationManagerCompat>(relaxUnitFun = true)
  private val lifecycleProvider = mockk<OlliteRTLifecycleProvider>()
  private val notifier = DownloadCompletionNotifier(context, lifecycleProvider)
  private val notification = mockk<Notification>()
  private val packageName = "com.ollitert.llm.server"
  private val modelName = "Test Model"

  @Before
  fun setUp() {
    mockkStatic(NotificationManagerCompat::class, ContextCompat::class, PendingIntent::class, Uri::class)
    mockkConstructor(NotificationCompat.Builder::class)
    every { lifecycleProvider.isAppInForeground } returns false
    every { NotificationManagerCompat.from(context) } returns manager
    every { context.getSystemService(Context.NOTIFICATION_SERVICE) } returns mockk<NotificationManager>()
    every { context.packageManager } returns packageManager
    every { context.packageName } returns packageName
    every { packageManager.getLaunchIntentForPackage(packageName) } returns mockk<Intent>()
    every { context.getString(R.string.notif_channel_download_name) } returns "Downloads"
    every { context.getString(R.string.notification_title_success) } returns "Downloaded"
    every { context.getString(R.string.notification_content_success, modelName) } returns "Model downloaded"
    every { context.getString(R.string.notification_title_fail) } returns "Download failed"
    every { context.getString(R.string.notification_content_fail, modelName) } returns "Model download failed"
    every { PendingIntent.getActivity(context, any(), any<Intent>(), any()) } returns mockk()
    every { Uri.parse(any()) } returns mockk()
    every { anyConstructed<NotificationCompat.Builder>().build() } returns notification
    setPermission(PackageManager.PERMISSION_DENIED)
  }

  @After
  fun tearDown() {
    unmockkConstructor(NotificationCompat.Builder::class)
    unmockkStatic(NotificationManagerCompat::class, ContextCompat::class, PendingIntent::class, Uri::class)
  }

  @Test
  fun deniedPermissionOnlySuppressesCompletionOnApi33AndLater() {
    notifier.post(modelName, succeeded = true, sdkInt = sdkInt)
    notifier.post(modelName, succeeded = false, sdkInt = sdkInt)

    verify(exactly = if (runtimePermissionRequired) 0 else 2) { manager.notify(any(), notification) }
    verify(exactly = if (runtimePermissionRequired) 2 else 0) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
    }
  }

  @Test
  fun grantedPermissionPostsSuccessAndFailureWithTheirMessages() {
    setPermission(PackageManager.PERMISSION_GRANTED)

    notifier.post(modelName, succeeded = true, sdkInt = sdkInt)
    notifier.post(modelName, succeeded = false, sdkInt = sdkInt)

    verify(exactly = 2) { manager.notify(any(), notification) }
    verify(exactly = 1) { context.getString(R.string.notification_content_success, modelName) }
    verify(exactly = 1) { context.getString(R.string.notification_content_fail, modelName) }
  }

  @Test
  fun foregroundSkipsPermissionCheckAndPosting() {
    every { lifecycleProvider.isAppInForeground } returns true

    notifier.post(modelName, succeeded = true, sdkInt = sdkInt)

    verify(exactly = 0) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
    }
    verify(exactly = 0) { manager.notify(any(), any()) }
  }

  @Test
  fun aNotificationFailureDoesNotEscapeTheNotifier() {
    setPermission(PackageManager.PERMISSION_GRANTED)
    every { manager.notify(any(), notification) } throws SecurityException("Notifications disabled")

    notifier.post(modelName, succeeded = true, sdkInt = sdkInt)

    verify(exactly = 1) { manager.notify(any(), notification) }
  }

  private fun setPermission(result: Int) {
    every {
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
    } returns result
  }

  companion object {
    @JvmStatic
    @Parameterized.Parameters(name = "API {0}")
    fun platforms(): List<Array<Any>> = listOf(
      arrayOf(30, false),
      arrayOf(31, false),
      arrayOf(32, false),
      arrayOf(33, true),
      arrayOf(34, true),
    )
  }
}
