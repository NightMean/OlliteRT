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

/**
 * Semantic version parser with pre-release suffix awareness.
 * Handles version strings like "1.2.0", "1.2.0-beta.3", "1.2.0-dev.5".
 *
 * Comparison rules:
 * - Major.minor.patch compared numerically
 * - Stable (no pre-release) is higher than any pre-release of the same version
 * - Pre-release suffixes compared part by part ("beta" < "beta.1" < "beta.9" < "beta.10" < "dev")
 */
data class SemVer(
  val major: Int,
  val minor: Int,
  val patch: Int,
  val preRelease: String? = null,
) : Comparable<SemVer> {

  override fun compareTo(other: SemVer): Int {
    if (major != other.major) return major.compareTo(other.major)
    if (minor != other.minor) return minor.compareTo(other.minor)
    if (patch != other.patch) return patch.compareTo(other.patch)
    // Stable (no preRelease) is higher than any pre-release of the same version
    if (preRelease == null && other.preRelease != null) return 1
    if (preRelease != null && other.preRelease == null) return -1
    return comparePreRelease(preRelease.orEmpty(), other.preRelease.orEmpty())
  }

  /** Compares the parts between the dots. Numbers compare as numbers, so beta.10 > beta.9. */
  private fun comparePreRelease(a: String, b: String): Int {
    val aParts = a.split(".")
    val bParts = b.split(".")
    for ((x, y) in aParts.zip(bParts)) {
      val xNumber = x.toLongOrNull()
      val yNumber = y.toLongOrNull()
      val order = when {
        xNumber != null && yNumber != null -> xNumber.compareTo(yNumber)
        // Numbers are lower than words.
        xNumber != null -> -1
        yNumber != null -> 1
        else -> x.compareTo(y)
      }
      if (order != 0) return order
    }
    return aParts.size.compareTo(bParts.size)
  }

  override fun toString(): String = buildString {
    append("$major.$minor.$patch")
    if (preRelease != null) append("-$preRelease")
  }

  companion object {
    /**
     * Parse a version string like "v1.2.0", "1.2.0-beta.3", "1.2.0-dev".
     * Returns null for non-semver strings (malformed tags, empty strings, etc.).
     */
    fun parse(tag: String): SemVer? {
      val s = tag.removePrefix("v")
      val preRelease: String?
      val core: String
      if ("-" in s) {
        val split = s.split("-", limit = 2)
        core = split[0]
        preRelease = split.getOrNull(1)
      } else {
        core = s
        preRelease = null
      }
      val versionParts = core.split(".").mapNotNull { it.toIntOrNull() }
      if (versionParts.size < 3) return null
      return SemVer(versionParts[0], versionParts[1], versionParts[2], preRelease)
    }

    /** Returns true if [remoteTag] represents a newer version than [currentVersion]. */
    fun isNewer(currentVersion: String, remoteTag: String): Boolean {
      val current = parse(currentVersion) ?: return false
      val remote = parse(remoteTag) ?: return false
      return remote > current
    }
  }
}
