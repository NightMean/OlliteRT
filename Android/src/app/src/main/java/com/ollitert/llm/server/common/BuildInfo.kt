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

import android.content.res.AssetManager
import com.ollitert.llm.server.diagnostics.Log

private const val TAG = "OlliteRT.BuildInfo"
private const val GIT_HASH_ASSET = "git_hash.txt"

/**
 * Build details that change with every commit. They come from an asset and not from BuildConfig,
 * because a changed BuildConfig makes Gradle compile, test, and lint the whole app again.
 */
object BuildInfo {
  @Volatile
  var gitHash: String = "unknown"
    private set

  fun load(assets: AssetManager) {
    try {
      gitHash = assets.open(GIT_HASH_ASSET).bufferedReader().use { it.readText() }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read the git hash of this build", e)
    }
  }
}
