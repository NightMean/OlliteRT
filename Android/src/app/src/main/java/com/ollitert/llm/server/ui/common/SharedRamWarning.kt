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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.SharedRam
import com.ollitert.llm.server.common.SharedRamRequest
import com.ollitert.llm.server.common.readSharedRam
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.ServerPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class SharedRamQuestion(val ram: SharedRam, val request: SharedRamRequest, val action: (wasAsked: Boolean) -> Unit)

/** Runs an action that loads a model next to other ones. It asks first if the phone probably has too little free RAM for all. */
@Composable
internal fun rememberSharedRamCheck(): (SharedRamRequest, action: (wasAsked: Boolean) -> Unit) -> Unit {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var question by remember { mutableStateOf<SharedRamQuestion?>(null) }
  question?.let { shown ->
    KeepInList()
    SharedRamWarningAlert(
      ram = shown.ram,
      added = shown.request.added,
      kept = shown.request.kept,
      canStopAsking = true,
      onProceeded = { dontAskAgain ->
        question = null
        if (dontAskAgain) ServerPrefs.allowLowRam(context, shown.request.added.name)
        shown.action(true)
      },
      onDismissed = { question = null },
    )
  }
  return remember(context, scope) {
    { request, action ->
      scope.launch {
        val ram = withContext(Dispatchers.IO) {
          if (ServerPrefs.isLowRamAllowed(context, request.added.name)) null else readSharedRam(context, request)
        }
        if (ram == null || ram.isEnough) action(false) else question = SharedRamQuestion(ram, request, action)
      }
    }
  }
}

@Composable
internal fun SharedRamWarningAlert(
  ram: SharedRam,
  added: Model,
  kept: List<Model>,
  canStopAsking: Boolean,
  onProceeded: (dontAskAgain: Boolean) -> Unit,
  onDismissed: () -> Unit,
) {
  RamWarningAlert(
    title = stringResource(if (kept.size > 1) R.string.shared_ram_warning_title_all else R.string.shared_ram_warning_title),
    text = stringResource(R.string.shared_ram_warning_text, added.shownName, namesInText(kept.map { it.shownName })),
    rows = listOf(
      stringResource(R.string.shared_ram_warning_available) to ramInGb(ram.available, roundUp = false),
      stringResource(if (kept.size > 1) R.string.shared_ram_warning_needed_all else R.string.shared_ram_warning_needed) to ramInGb(ram.needed, roundUp = true),
    ),
    canStopAsking = canStopAsking,
    onProceeded = onProceeded,
    onDismissed = onDismissed,
  )
}

private val Model.shownName get() = displayName.ifEmpty { name }
