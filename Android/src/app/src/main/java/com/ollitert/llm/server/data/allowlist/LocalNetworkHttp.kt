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

package com.ollitert.llm.server.data.allowlist

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL

internal class PublicHttpException : IOException("http:// is allowed only in the own network")

/**
 * Lets http:// through only for addresses in the user's own network, so that people can host model
 * lists and files at home. The network security config cannot describe address ranges, so it allows
 * http:// everywhere and this check must run before every connection to an address from a model list,
 * also after a redirect. It looks up the host name, so do not call it on the main thread.
 */
internal fun requireOwnNetworkForHttp(url: URL) {
  if (!url.protocol.equals("http", ignoreCase = true)) return
  // Any of the addresses can be used for the connection, so all of them must be in the own network.
  if (!InetAddress.getAllByName(url.host).all { it.isInOwnNetwork() }) throw PublicHttpException()
}

internal fun InetAddress.isInOwnNetwork(): Boolean =
  isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress || when (this) {
    // 100.64.0.0/10: the addresses of Tailscale and similar private networks.
    is Inet4Address -> address[0].toInt() == 100 && (address[1].toInt() and 0xC0) == 0x40
    // fc00::/7: the private range of IPv6, which Java does not count as site local.
    is Inet6Address -> (address[0].toInt() and 0xFE) == 0xFC
    else -> false
  }
