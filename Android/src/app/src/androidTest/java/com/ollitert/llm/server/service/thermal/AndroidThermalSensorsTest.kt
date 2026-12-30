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

package com.ollitert.llm.server.service.thermal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.getThermalLimit
import com.ollitert.llm.server.data.prefs.isThermalProtectionEnabled
import com.ollitert.llm.server.data.prefs.setThermalProtectionEnabled
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidThermalSensorsTest {
  // The system battery command always supplies a temperature. Inject incomplete
  // broadcasts here without changing the phone's battery state or thermal service.
  private class BatteryOnlyContext(base: Context) : ContextWrapper(base) {
    lateinit var receiver: BroadcastReceiver

    override fun getSystemService(name: String): Any? =
      if (name == POWER_SERVICE) null else super.getSystemService(name)

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent {
      this.receiver = checkNotNull(receiver)
      return Intent(Intent.ACTION_BATTERY_CHANGED)
    }

    override fun unregisterReceiver(receiver: BroadcastReceiver) {
      check(receiver === this.receiver)
    }

    fun send(value: Int?, present: Boolean = true) {
      receiver.onReceive(this, Intent(Intent.ACTION_BATTERY_CHANGED).apply {
        putExtra(BatteryManager.EXTRA_PRESENT, present)
        if (value != null) putExtra(BatteryManager.EXTRA_TEMPERATURE, value)
      })
    }
  }

  @Test
  fun missingAndIncorrectReportsDoNotClearAPauseOrLeakBetweenObservers() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = BatteryOnlyContext(instrumentation.targetContext)
    val enabled = ServerPrefs.isThermalProtectionEnabled(context)
    val limit = ServerPrefs.getThermalLimit(context)
    val sensors = AndroidThermalSensors(context)
    val guard = ThermalGuard()
    val server = ServerThermalProtection(context, guard, sensors)
    instrumentation.runOnMainSync {
      var preview = ThermalReadings()
      val close = sensors.subscribe { preview = it }
      try {
        assertFalse(preview.available)
        assertNull(guard.state.value)
        ServerPrefs.setThermalProtectionEnabled(context, true)
        server.configure()
        assertEquals(ThermalPause.UNAVAILABLE, guard.state.value?.pause)
        context.send(limit * 10)
        assertEquals(ThermalPause.BATTERY, guard.state.value?.pause)
        context.send(0)
        assertEquals(0, preview.reportedTenthsC)
        assertFalse(preview.available)
        assertEquals(ThermalPause.BATTERY, guard.state.value?.pause)
        context.send(300, present = false)
        assertNull(preview.reportedTenthsC)
        assertEquals(ThermalPause.BATTERY, guard.state.value?.pause)
        close()
        context.send(300)
        assertNull(guard.state.value?.pause)
        assertTrue(checkNotNull(guard.state.value).toJson().containsKey("battery_c"))
        context.send(null)
        assertEquals(ThermalPause.UNAVAILABLE, guard.state.value?.pause)
        val oldReceiver = context.receiver
        server.stop()
        val closeAgain = sensors.subscribe { preview = it }
        try {
          oldReceiver.onReceive(context, Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, 300))
          assertFalse(preview.available)
          context.send(300)
          assertTrue(preview.available)
          assertNull(guard.state.value)
        } finally {
          closeAgain()
        }
      } finally {
        close()
        server.stop()
        ServerPrefs.setThermalProtectionEnabled(context, enabled)
      }
    }
  }
}
