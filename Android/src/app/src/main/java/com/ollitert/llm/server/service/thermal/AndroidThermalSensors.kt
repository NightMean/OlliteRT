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
import com.ollitert.llm.server.R
import androidx.annotation.MainThread
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.data.prefs.getThermalLimit
import com.ollitert.llm.server.data.prefs.isThermalProtectionEnabled
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.diagnostics.Log

private const val TAG = "OlliteRT.Thermal"

/** Owned by ServerService. Both callbacks and settings changes run on the main thread. */
internal class AndroidThermalSensors(private val context: Context, private val guard: ThermalGuard) {
  private val handler = Handler(Looper.getMainLooper())
  private var registration: Registration? = null

  @MainThread
  fun configure() {
    if (!ServerPrefs.isThermalProtectionEnabled(context)) {
      if (registration != null) {
        val paused = guard.state.value?.pause != null
        stop()
        if (paused) logChange(false, R.string.thermal_disabled, "disabled")
        Log.note(TAG, "Thermal protection disabled")
      }
      return
    }
    val limit = ServerPrefs.getThermalLimit(context)
    val sensors = registration ?: Registration().also { registration = it }
    sensors.start()
    Log.note(TAG, "Thermal protection enabled, battery limit $limit C")
    sensors.publish(limit)
  }

  @MainThread
  fun stop() {
    val old = registration
    registration = null
    old?.unregister()
    guard.update(null)
  }

  private fun logChange(paused: Boolean, reason: Int, details: String) {
    RequestLogStore.addEvent(
      if (paused) "Thermal protection paused inference" else "Thermal protection resumed inference",
      level = if (paused) LogLevel.WARNING else LogLevel.INFO,
      category = EventCategory.SERVER,
      body = context.getString(reason),
      safeDetails = details,
    )
  }

  // A broadcast or a binder callback can already be queued when the setting is switched off.
  private inner class Registration : BroadcastReceiver(), PowerManager.OnThermalStatusChangedListener {
    private var power: PowerManager? = null
    private var batteryRegistered = false
    private var statusRegistered = false
    private var battery: Int? = null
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
        battery = sticky?.temperature()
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
      battery = intent.temperature()
      publish()
    }

    private fun Intent.temperature() = getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
      .takeUnless { it == Int.MIN_VALUE }

    override fun onThermalStatusChanged(newStatus: Int) {
      status = newStatus
      publish()
    }

    fun publish(limit: Int? = null) {
      if (registration !== this) return
      val previous = guard.state.value
      val next = evaluateThermalState(previous, limit ?: previous?.limitC ?: return, battery, status)
      guard.update(next)
      if ((previous?.pause != null) == (next.pause != null)) return
      val reason = when (next.pause) {
        ThermalPause.ANDROID -> R.string.thermal_android_paused
        ThermalPause.BATTERY -> R.string.thermal_limit_reached
        ThermalPause.UNAVAILABLE -> R.string.thermal_missing
        null -> R.string.thermal_recovered
      }
      logChange(
        next.pause != null, reason,
        "reason=${next.pause ?: "ready"} battery_c=${battery?.div(10.0)} limit_c=${next.limitC} android_status=$status",
      )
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
