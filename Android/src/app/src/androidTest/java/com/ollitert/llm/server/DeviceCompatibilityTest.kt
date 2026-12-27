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

package com.ollitert.llm.server

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ollitert.llm.server.common.SOC
import com.ollitert.llm.server.common.repositoryDeviceHint
import com.ollitert.llm.server.runtime.GpuAvailability
import com.ollitert.llm.server.worker.UpdateNotificationHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class DeviceCompatibilityTest {

  @Test
  fun packagedManifestAllowsAndroid10() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assertEquals(Build.VERSION_CODES.Q, context.applicationInfo.minSdkVersion)
  }

  @Test
  @Suppress("DEPRECATION")
  fun playStoreDetectionUsesInstallerOfRecord() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val expected = context.packageManager.getInstallerPackageName(context.packageName) == "com.android.vending"
    assertEquals(expected, UpdateNotificationHelper.isPlayStoreBuild(context))
  }

  @Test
  fun socDetectionReturnsNormalizedIdentifierWithoutCrashing() {
    // Evaluates SOC safely across API 29-37 without throwing NoSuchFieldError on pre-Android 12.
    assertTrue("SOC should be non-blank", SOC.isNotBlank())
    assertEquals("SOC should be lowercase", SOC.lowercase(Locale.ROOT), SOC)
    assertEquals(SOC, com.ollitert.llm.server.data.prefs.SOC)
  }

  @Test
  fun repositoryDeviceHintIncludesSocBoardAndHardware() {
    assertTrue("Device hint should not be blank", repositoryDeviceHint.isNotBlank())
    assertTrue("Device hint should include SOC", repositoryDeviceHint.contains(SOC))
    assertTrue("Device hint should include Build.BOARD", repositoryDeviceHint.contains(Build.BOARD))
    assertTrue("Device hint should include Build.HARDWARE", repositoryDeviceHint.contains(Build.HARDWARE))
  }

  @Test
  fun openClProbeCompletesWithoutThrowingAcrossApiLevels() {
    // Probes driver accessibility safely on Android 10+ (including x86_64 emulators lacking OpenCL).
    val accessible = GpuAvailability.isOpenClAccessible
    val isGenericX86Emulator =
      Build.FINGERPRINT.contains("generic") && Build.SUPPORTED_ABIS.any { it.startsWith("x86") }
    if (isGenericX86Emulator) {
      assertFalse("Generic x86 emulator should not report OpenCL accessible", accessible)
    }
  }
}
