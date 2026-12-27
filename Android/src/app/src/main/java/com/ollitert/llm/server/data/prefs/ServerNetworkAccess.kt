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

package com.ollitert.llm.server.data.prefs

import java.util.Locale

/** Stable values persisted for the HTTP listener's network exposure. */
enum class ServerBindMode(val preferenceValue: String) {
  ALL_INTERFACES("all_interfaces"),
  LOOPBACK("loopback"),
  CUSTOM("custom");

  companion object {
    fun fromPreference(value: String?): ServerBindMode =
      entries.firstOrNull { it.preferenceValue == value } ?: ALL_INTERFACES
  }
}

/** Stable values persisted for application-level client IP filtering. */
enum class ClientIpPolicyMode(val preferenceValue: String) {
  ALLOW_ALL("allow_all"),
  ALLOW_ONLY("allow_only"),
  BLOCK_LISTED("block_listed");

  companion object {
    fun fromPreference(value: String?): ClientIpPolicyMode =
      entries.firstOrNull { it.preferenceValue == value } ?: ALLOW_ALL
  }
}

data class ServerBindConfig(
  val mode: ServerBindMode = ServerBindMode.ALL_INTERFACES,
  val customAddress: String = "",
)

sealed class BindAddressResult {
  data class Valid(val host: String) : BindAddressResult()
  data class Invalid(val input: String) : BindAddressResult()
}

/** Resolves a persisted bind configuration to the exact host passed to both socket bind sites. */
fun ServerBindConfig.resolveHost(): BindAddressResult = when (mode) {
  ServerBindMode.ALL_INTERFACES -> BindAddressResult.Valid("0.0.0.0")
  ServerBindMode.LOOPBACK -> BindAddressResult.Valid("127.0.0.1")
  ServerBindMode.CUSTOM -> {
    val trimmed = customAddress.trim()
    if (parseIpLiteral(trimmed) != null) BindAddressResult.Valid(trimmed)
    else BindAddressResult.Invalid(customAddress)
  }
}

/** Chooses the reachable host advertised by status, notifications, and copy actions. */
fun ServerBindConfig.advertisedHost(wifiAddress: String?, resolvedHost: String): String = when (mode) {
  ServerBindMode.ALL_INTERFACES -> wifiAddress ?: "localhost"
  ServerBindMode.LOOPBACK -> "localhost"
  ServerBindMode.CUSTOM -> resolvedHost
}

fun ServerBindConfig.isLoopbackOnly(wifiAddress: String?): Boolean =
  mode == ServerBindMode.LOOPBACK || (mode == ServerBindMode.ALL_INTERFACES && wifiAddress == null)

/** Brackets IPv6 literals when inserting a host into an HTTP URL. */
fun formatHostForUrl(host: String): String =
  if (':' in host && !(host.startsWith('[') && host.endsWith(']'))) "[$host]" else host

data class ClientIpPolicyConfig(
  val mode: ClientIpPolicyMode = ClientIpPolicyMode.ALLOW_ALL,
  val rulesText: String = "",
)

sealed class ClientIpPolicyCompileResult {
  data class Success(
    val policy: ClientIpAccessPolicy,
    val normalizedRulesText: String,
  ) : ClientIpPolicyCompileResult()

  data class InvalidRule(
    val position: Int,
    val input: String,
  ) : ClientIpPolicyCompileResult()

  data object EmptyRules : ClientIpPolicyCompileResult()
}

/**
 * Immutable, precompiled access policy used on Ktor request threads.
 *
 * Rules accept exact IPv4/IPv6 literals and CIDR networks. Hostnames are intentionally rejected:
 * access decisions must not depend on DNS or perform network I/O during request admission.
 */
class ClientIpAccessPolicy private constructor(
  val mode: ClientIpPolicyMode,
  private val rules: List<IpNetwork>,
) {
  val ruleCount: Int get() = rules.size

  fun allows(remoteAddress: String): Boolean {
    if (mode == ClientIpPolicyMode.ALLOW_ALL) return true
    // A link-local IPv6 address comes with its interface, such as fe80::1%wlan0.
    val addressBytes = parseIpLiteral(remoteAddress.substringBefore('%')) ?: return false
    val matches = rules.any { it.matches(addressBytes) }
    return when (mode) {
      ClientIpPolicyMode.ALLOW_ALL -> true
      ClientIpPolicyMode.ALLOW_ONLY -> matches
      ClientIpPolicyMode.BLOCK_LISTED -> !matches
    }
  }

  companion object {
    val ALLOW_ALL = ClientIpAccessPolicy(ClientIpPolicyMode.ALLOW_ALL, emptyList())

    fun compile(config: ClientIpPolicyConfig): ClientIpPolicyCompileResult {
      if (config.mode == ClientIpPolicyMode.ALLOW_ALL) {
        return ClientIpPolicyCompileResult.Success(ALLOW_ALL, config.rulesText.trim())
      }

      val tokens = config.rulesText
        .split(Regex("[,\\r\\n]+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
      if (tokens.isEmpty()) return ClientIpPolicyCompileResult.EmptyRules

      val uniqueRules = LinkedHashMap<String, Pair<IpNetwork, String>>()
      tokens.forEachIndexed { index, token ->
        val parsed = parseNetwork(token)
          ?: return ClientIpPolicyCompileResult.InvalidRule(index + 1, token)
        uniqueRules.putIfAbsent(parsed.canonicalKey, parsed to token)
      }

      return ClientIpPolicyCompileResult.Success(
        policy = ClientIpAccessPolicy(config.mode, uniqueRules.values.map { it.first }),
        normalizedRulesText = uniqueRules.values.joinToString("\n") { it.second },
      )
    }
  }
}

private class IpNetwork(
  private val networkBytes: ByteArray,
  private val prefixLength: Int,
) {
  val canonicalKey: String = buildString {
    networkBytes.forEach { append("%02x".format(Locale.US, it.toInt() and 0xff)) }
    append('/').append(prefixLength)
  }

  fun matches(addressBytes: ByteArray): Boolean {
    val normalizedAddress = when {
      addressBytes.size == networkBytes.size -> addressBytes
      addressBytes.size == 16 && networkBytes.size == 4 -> extractIpv4FromMapped(addressBytes) ?: return false
      addressBytes.size == 4 && networkBytes.size == 16 -> {
        // Only match IPv4 peers against IPv6 rules that explicitly target ::ffff:0:0/96.
        // Broad IPv6 prefixes such as ::/64 or ::/0 must not match IPv4 peers.
        if (prefixLength < 96 || extractIpv4FromMapped(networkBytes) == null) return false
        toIpv4MappedIpv6(addressBytes)
      }
      else -> return false
    }
    val fullBytes = prefixLength / 8
    for (index in 0 until fullBytes) {
      if (normalizedAddress[index] != networkBytes[index]) return false
    }
    val remainingBits = prefixLength % 8
    if (remainingBits == 0) return true
    val mask = (0xff shl (8 - remainingBits)) and 0xff
    return (normalizedAddress[fullBytes].toInt() and mask) ==
      (networkBytes[fullBytes].toInt() and mask)
  }
}

private fun extractIpv4FromMapped(ipv6: ByteArray): ByteArray? {
  if (ipv6.size != 16) return null
  for (i in 0 until 10) if (ipv6[i] != 0.toByte()) return null
  if (ipv6[10] != 0xff.toByte() || ipv6[11] != 0xff.toByte()) return null
  return ipv6.copyOfRange(12, 16)
}

private fun toIpv4MappedIpv6(ipv4: ByteArray): ByteArray = ByteArray(16).also { out ->
  out[10] = 0xff.toByte()
  out[11] = 0xff.toByte()
  System.arraycopy(ipv4, 0, out, 12, 4)
}

private fun parseNetwork(input: String): IpNetwork? {
  val slashIndex = input.indexOf('/')
  if (slashIndex != input.lastIndexOf('/')) return null
  val addressText = if (slashIndex >= 0) input.substring(0, slashIndex).trim() else input
  val addressBytes = parseIpLiteral(addressText) ?: return null
  val maxPrefix = addressBytes.size * 8
  val prefixLength = if (slashIndex >= 0) {
    input.substring(slashIndex + 1).trim().toIntOrNull()?.takeIf { it in 0..maxPrefix }
      ?: return null
  } else {
    maxPrefix
  }

  val networkBytes = addressBytes.copyOf()
  val fullBytes = prefixLength / 8
  val remainingBits = prefixLength % 8
  if (remainingBits != 0) {
    val mask = (0xff shl (8 - remainingBits)) and 0xff
    networkBytes[fullBytes] = (networkBytes[fullBytes].toInt() and mask).toByte()
  }
  for (index in (fullBytes + if (remainingBits == 0) 0 else 1) until networkBytes.size) {
    networkBytes[index] = 0
  }
  return IpNetwork(networkBytes, prefixLength)
}

/**
 * Parses numeric IPv4/IPv6 literals purely in memory without ever calling `InetAddress.getByName`,
 * guaranteeing that malformed inputs (such as `1.2.3.4:80` or `cafe.dead:1`) cannot trigger a
 * blocking OS DNS lookup.
 */
internal fun parseIpLiteral(input: String): ByteArray? {
  val value = input.trim()
  if (value.isEmpty() || '%' in value) return null
  return if (':' !in value) parseIpv4Literal(value) else parseIpv6Literal(value)
}

private fun parseIpv4Literal(value: String): ByteArray? {
  val octets = value.split('.')
  if (octets.size != 4) return null
  return ByteArray(4) { index ->
    val octet = octets[index]
    if (octet.isEmpty() || octet.length > 3 || (octet.length > 1 && octet[0] == '0')) return null
    if (octet.any { it !in '0'..'9' }) return null
    val numeric = octet.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
    numeric.toByte()
  }
}

private fun parseIpv6Literal(value: String): ByteArray? {
  if (":::" in value) return null
  val halves = value.split("::")
  if (halves.size > 2) return null

  val groups: IntArray = if (halves.size == 1) {
    val parsed = parseIpv6Segment(halves[0], allowTrailingIpv4 = true) ?: return null
    if (parsed.size != 8) return null
    parsed.toIntArray()
  } else {
    val left = parseIpv6Segment(halves[0], allowTrailingIpv4 = false) ?: return null
    val right = parseIpv6Segment(halves[1], allowTrailingIpv4 = true) ?: return null
    // "::" must compress at least one 16-bit zero group.
    if (left.size + right.size >= 8) return null
    IntArray(8).also { out ->
      for (i in left.indices) out[i] = left[i]
      val rightStart = 8 - right.size
      for (i in right.indices) out[rightStart + i] = right[i]
    }
  }

  return ByteArray(16).also { out ->
    for (i in 0 until 8) {
      out[i * 2] = ((groups[i] ushr 8) and 0xff).toByte()
      out[i * 2 + 1] = (groups[i] and 0xff).toByte()
    }
  }
}

private fun parseIpv6Segment(segment: String, allowTrailingIpv4: Boolean): List<Int>? {
  if (segment.isEmpty()) return emptyList()
  val tokens = segment.split(':')
  val result = ArrayList<Int>(tokens.size + 1)
  for (i in tokens.indices) {
    val token = tokens[i]
    if (token.isEmpty()) return null
    if ('.' in token) {
      // Embedded IPv4 is only legal as the final element of the entire IPv6 address.
      if (!allowTrailingIpv4 || i != tokens.lastIndex) return null
      val ipv4 = parseIpv4Literal(token) ?: return null
      result.add(((ipv4[0].toInt() and 0xff) shl 8) or (ipv4[1].toInt() and 0xff))
      result.add(((ipv4[2].toInt() and 0xff) shl 8) or (ipv4[3].toInt() and 0xff))
    } else {
      if (token.length > 4 || token.any { !isHexDigit(it) }) return null
      result.add(token.toInt(16))
    }
  }
  return result
}

private fun isHexDigit(ch: Char): Boolean =
  ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
