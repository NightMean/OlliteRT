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

package com.ollitert.llm.server.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.ollitert.llm.server.diagnostics.Log

/**
 * Reports changes of the local network, so that the shown server address stays correct. After a
 * restart of the phone the server often starts before Wi-Fi, and a router can assign a new address.
 * Android does not report the phone's own hotspot here.
 */
internal class ServerAddressMonitor(context: Context, private val onNetworkChanged: () -> Unit) {
  private val connectivityManager =
    context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

  private val callback = object : ConnectivityManager.NetworkCallback() {
    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = onNetworkChanged()
    override fun onLost(network: Network) = onNetworkChanged()
  }

  private var isRegistered = false

  fun start() {
    val manager = connectivityManager ?: return
    val localNetworks = NetworkRequest.Builder()
      .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
      .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
      .build()
    try {
      manager.registerNetworkCallback(localNetworks, callback)
      isRegistered = true
    } catch (e: RuntimeException) {
      Log.w(TAG, "Network changes are not available", e)
    }
  }

  fun stop() {
    if (!isRegistered) return
    isRegistered = false
    try {
      connectivityManager?.unregisterNetworkCallback(callback)
    } catch (e: IllegalArgumentException) {
      Log.w(TAG, "Network callback was not registered", e)
    }
  }

  private companion object {
    const val TAG = "OlliteRT.Address"
  }
}
