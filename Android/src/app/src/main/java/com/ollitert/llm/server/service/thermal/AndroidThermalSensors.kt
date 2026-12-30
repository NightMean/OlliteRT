/*
 * Copyright 2026 OlliteRT contributors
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
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.MainThread
import com.ollitert.llm.server.diagnostics.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OlliteRT.Thermal"

/** Settings and the server share one registration. Only the server controls inference. */
@Singleton
class AndroidThermalSensors @Inject constructor(@param:ApplicationContext private val context: Context) {
  private val observers = mutableListOf<(ThermalReadings) -> Unit>()
  private var registration: Registration? = null
  internal var current = ThermalReadings()
    private set

  @MainThread
  internal fun subscribe(observer: (ThermalReadings) -> Unit): () -> Unit {
    val listener = { readings: ThermalReadings -> observer(readings) }
    observers.add(listener)
    val sensors = registration ?: Registration().also { registration = it }
    // Reopening Settings or starting the server can recover a failed boot subscription.
    // start() leaves healthy listeners alone and refreshes only missing registrations.
    sensors.start()
    sensors.publish()
    return {
      if (observers.remove(listener) && observers.isEmpty()) {
        val old = registration
        registration = null
        old?.unregister()
        current = ThermalReadings()
      }
    }
  }

  // Ignore queued callbacks from a previous registration after the last observer leaves.
  private inner class Registration : BroadcastReceiver(), PowerManager.OnThermalStatusChangedListener {
    private val handler = Handler(Looper.getMainLooper())
    private val battery = BatteryHistory()
    private var power: PowerManager? = null
    private var batteryRegistered = false
    private var statusRegistered = false
    private var status: Int? = null

    // A service may still be starting during boot. Retry failed subscriptions only.
    private var retry = 0
    private val reconnect = Runnable {
      if (registration === this) {
        start()
        publish()
      }
    }

    fun start() {
      handler.removeCallbacks(reconnect)
      if (!batteryRegistered) try {
        val sticky = context.registerReceiver(this, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        batteryRegistered = true
        readBattery(sticky)
      } catch (e: RuntimeException) {
        Log.w(TAG, "Battery temperature updates unavailable", e)
      }
      if (!statusRegistered) try {
        power = context.getSystemService(PowerManager::class.java)
        power?.let {
          it.addThermalStatusListener(context.mainExecutor, this)
          statusRegistered = true
          status = it.currentThermalStatus
        }
      } catch (e: RuntimeException) {
        Log.w(TAG, "Android thermal status unavailable", e)
      }
      if ((!statusRegistered || !batteryRegistered) && retry < 4) {
        handler.postDelayed(reconnect, 1000L shl retry++)
      }
    }

    override fun onReceive(context: Context, intent: Intent) {
      readBattery(intent)
      publish()
    }

    private fun readBattery(intent: Intent?) {
      val value = intent?.takeIf { it.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true) }
        ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        ?.takeUnless { it == Int.MIN_VALUE }
      battery.record(value, SystemClock.elapsedRealtime())
    }

    override fun onThermalStatusChanged(newStatus: Int) {
      status = newStatus
      publish()
    }

    fun publish() {
      if (registration !== this) return
      current = ThermalReadings(battery.value, status, battery.unchanged)
      observers.toList().forEach { it(current) }
    }

    fun unregister() {
      handler.removeCallbacks(reconnect)
      if (batteryRegistered) try {
        context.unregisterReceiver(this)
      } catch (e: RuntimeException) {
        Log.w(TAG, "Could not remove battery receiver", e)
      }
      if (statusRegistered) try {
        power?.removeThermalStatusListener(this)
      } catch (e: RuntimeException) {
        Log.w(TAG, "Could not remove thermal listener", e)
      }
    }
  }
}
