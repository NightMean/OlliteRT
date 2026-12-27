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
package com.ollitert.llm.server.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.LocalPinnableContainer

/**
 * Keeps the surrounding item of a lazy list composed while this is part of the composition.
 *
 * Call it together with a dialog that an item shows. A lazy list drops items outside the visible
 * area, for example after a rotation, and an open dialog of that item would close with it.
 */
@Composable
internal fun KeepInList() {
  val container = LocalPinnableContainer.current
  DisposableEffect(container) {
    val pin = container?.pin()
    onDispose { pin?.release() }
  }
}
