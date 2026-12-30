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

package com.ollitert.llm.server.ui.navigation

import kotlinx.serialization.Serializable

/**
 * Compile-time type-safe navigation routes for the OlliteRT app.
 */
sealed interface OlliteRTRoute {

  @Serializable
  data object GettingStarted : OlliteRTRoute

  @Serializable
  data object Models : OlliteRTRoute

  @Serializable
  data object Status : OlliteRTRoute

  @Serializable
  data object Logs : OlliteRTRoute

  @Serializable
  data object Settings : OlliteRTRoute

  /** Reopens the existing Settings draft without discarding the subpage under it. */
  @Serializable
  data object SettingsShortcut : OlliteRTRoute

  @Serializable
  data class Benchmark(val modelName: String) : OlliteRTRoute

  @Serializable
  data object Repositories : OlliteRTRoute

  @Serializable
  data object ProviderTokens : OlliteRTRoute

  @Serializable
  data object HuggingFaceExplore : OlliteRTRoute

  @Serializable
  data object ModelScopeExplore : OlliteRTRoute

  @Serializable
  data class RepositoryDetail(val repoId: String) : OlliteRTRoute
}
