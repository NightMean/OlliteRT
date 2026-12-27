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

import com.ollitert.llm.server.data.model.Model
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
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

/**
 * Returns the [urls] that [requireOwnNetworkForHttp] refuses. A host name that cannot be looked up,
 * for example without a connection, does not count as refused: the download checks it again.
 */
internal suspend fun findPublicHttpUrls(
  urls: Collection<String>,
  dispatcher: CoroutineDispatcher = Dispatchers.IO,
): Set<String> = withContext(dispatcher) {
  urls.filter { it.isHttp() }
    .mapNotNull { url -> try { URL(url) to url } catch (_: IOException) { null } }
    .groupBy({ (parsed, _) -> parsed.host }, { (_, url) -> url })
    // One lookup can take seconds, so the lookups must not wait for each other.
    .map { (_, urlsOfHost) -> async { if (isPublicHttp(URL(urlsOfHost.first()))) urlsOfHost else emptyList() } }
    .awaitAll().flatten().toSet()
}

private fun isPublicHttp(url: URL): Boolean =
  try {
    requireOwnNetworkForHttp(url)
    false
  } catch (_: PublicHttpException) {
    true
  } catch (_: IOException) {
    false
  }

private fun String.isHttp() = startsWith("http://", ignoreCase = true)

internal fun Model.downloadUrls(): List<String> =
  listOf(url) + extraDataFiles.map { it.url }

/** True when the app would refuse this download. Can look up a host name, so not for the main thread. */
internal fun Model.isDownloadRefused(): Boolean =
  downloadUrls().any { link -> link.isHttp() && try { isPublicHttp(URL(link)) } catch (_: IOException) { false } }

internal suspend fun List<Model>.markRefusedDownloads(): List<Model> {
  val refused = findPublicHttpUrls(flatMap { it.downloadUrls() })
  return if (refused.isEmpty()) this else map { model ->
    model.copy(downloadRefused = model.downloadUrls().any { it in refused })
  }
}

/** True when the app would refuse the download of every usable model in this list. */
internal suspend fun ModelAllowlist.hasOnlyRefusedDownloads(): Boolean {
  val resolvedModels = models.mapNotNull { it.withUsableAccelerator()?.toModel() }
  if (resolvedModels.isEmpty()) return false
  if (resolvedModels.any { model -> model.downloadUrls().none { it.isHttp() } }) return false
  val refused = findPublicHttpUrls(resolvedModels.flatMap { it.downloadUrls() })
  return resolvedModels.all { model -> model.downloadUrls().any { it in refused } }
}

internal fun InetAddress.isInOwnNetwork(): Boolean =
  isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress || when (this) {
    // 100.64.0.0/10: the addresses of Tailscale and similar private networks.
    is Inet4Address -> address[0].toInt() == 100 && (address[1].toInt() and 0xC0) == 0x40
    // fc00::/7: the private range of IPv6, which Java does not count as site local.
    is Inet6Address -> (address[0].toInt() and 0xFE) == 0xFC
    else -> false
  }
