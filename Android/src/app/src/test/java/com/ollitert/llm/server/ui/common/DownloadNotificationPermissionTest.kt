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

package com.ollitert.llm.server.ui.common

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.core.content.ContextCompat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DownloadNotificationPermissionTest {
  private val context = mockk<Context>()
  private val launcher = mockk<ManagedActivityResultLauncher<String, Boolean>>(relaxed = true)
  private val startDownload = mockk<() -> Boolean>()

  @Before
  fun setUp() {
    mockkStatic(ContextCompat::class)
    every { startDownload() } returns true
    every {
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
    } returns PackageManager.PERMISSION_DENIED
  }

  @After
  fun tearDown() {
    unmockkStatic(ContextCompat::class)
  }

  @Test
  fun pre33DownloadsStartEvenWhenAppNotificationsAreDisabled() {
    for (sdk in listOf(30, 31, 32)) {
      assertTrue(checkNotificationPermissionAndStartDownload(context, launcher, sdk, startDownload))
    }

    verify(exactly = 3) { startDownload() }
    verify(exactly = 0) { launcher.launch(any()) }
    verify(exactly = 0) {
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
    }
  }

  @Test
  fun pre33ReturnsFailedDownloadStart() {
    every { startDownload() } returns false
    assertFalse(checkNotificationPermissionAndStartDownload(context, launcher, 30, startDownload))
  }

  @Test
  fun modernAndroidRequestsPermissionInsteadOfStartingTwice() {
    for (sdk in listOf(33, 34)) {
      assertTrue(checkNotificationPermissionAndStartDownload(context, launcher, sdk, startDownload))
    }
    verify(exactly = 0) { startDownload() }
    verify(exactly = 2) { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
  }

  @Test
  fun modernAndroidStartsDirectlyWhenPermissionAlreadyGranted() {
    every {
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
    } returns PackageManager.PERMISSION_GRANTED
    assertTrue(checkNotificationPermissionAndStartDownload(context, launcher, 33, startDownload))
    every { startDownload() } returns false
    assertFalse(checkNotificationPermissionAndStartDownload(context, launcher, 33, startDownload))
    verify(exactly = 2) { startDownload() }
    verify(exactly = 0) { launcher.launch(any()) }
  }
}
