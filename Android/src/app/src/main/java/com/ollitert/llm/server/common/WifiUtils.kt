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

package com.ollitert.llm.server.common

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import com.ollitert.llm.server.diagnostics.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException

private const val TAG = "OlliteRT.WifiUtils"

/** Wi-Fi first, then Ethernet and the phone's own hotspot. Mobile data is not a local network. */
private val LOCAL_INTERFACE_PREFIXES = listOf("wlan", "eth", "swlan", "ap")

/** Checks whether the device currently has an active Wi-Fi connection. */
fun isWifiConnected(context: Context): Boolean {
  val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    ?: return false
  val network = cm.activeNetwork ?: return false
  val caps = cm.getNetworkCapabilities(network) ?: return false
  return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
}

/**
 * Returns the device's IPv4 address in the local network (Wi-Fi, Ethernet or hotspot), or `null`.
 *
 * Tries the WifiManager first, then falls back to enumerating network interfaces
 * (works better on newer Android versions where WifiInfo is deprecated).
 */
fun getWifiIpAddress(context: Context): String? {
  // Approach 1: WifiManager (works on most devices)
  val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
  if (wifiManager != null) {
    @Suppress("DEPRECATION")
    val ip = wifiManager.connectionInfo.ipAddress
    if (ip != 0) {
      return formatIpAddress(ip)
    }
  }

  // Approach 2: Enumerate network interfaces
  try {
    val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }
    for (prefix in LOCAL_INTERFACE_PREFIXES) {
      for (iface in interfaces) {
        if (!iface.name.startsWith(prefix)) continue
        for (addr in iface.inetAddresses) {
          if (addr is Inet4Address && !addr.isLoopbackAddress) return addr.hostAddress
        }
      }
    }
  } catch (e: SocketException) {
    // Expected when no WiFi (mobile-data only, airplane mode); fall through to null IP.
    Log.d(TAG, "NetworkInterface enumeration failed; will fall through to null IP", e)
  }

  return null
}

private fun formatIpAddress(ip: Int): String {
  return "${ip and 0xFF}.${ip shr 8 and 0xFF}.${ip shr 16 and 0xFF}.${ip shr 24 and 0xFF}"
}
