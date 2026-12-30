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

package com.ollitert.llm.server.ui.modelmanager.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.ollitert.llm.server.common.SharedRamRequest
import com.ollitert.llm.server.common.activeName
import com.ollitert.llm.server.common.estimateModelRam
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.isEmbedding
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.ui.common.MemoryWarningAlert
import com.ollitert.llm.server.ui.common.isMemoryLow
import com.ollitert.llm.server.ui.common.rememberSharedRamCheck
import com.ollitert.llm.server.ui.common.showMemoryWarningAgain
import com.ollitert.llm.server.ui.common.suppressMemoryWarning
import com.ollitert.llm.server.ui.modelmanager.RunningModels

private class SettingsRamQuestion(val changed: Model, val apply: () -> Unit)

/**
 * Asks before new settings are saved for a running embedding model, if the model then probably needs
 * more RAM than the phone has. The model loads again at once, so no start button can ask.
 */
@Composable
internal fun rememberSettingsRamCheck(
  model: Model,
  running: RunningModels,
  findModel: (name: String) -> Model?,
): (newConfigValues: Map<String, Any>, apply: () -> Unit) -> Unit {
  val context = LocalContext.current
  val withEnoughSharedRam = rememberSharedRamCheck()
  var question by remember { mutableStateOf<SettingsRamQuestion?>(null) }
  question?.let { shown ->
    MemoryWarningAlert(
      model = shown.changed,
      onProceeded = { dontAskAgain ->
        question = null
        if (dontAskAgain) suppressMemoryWarning(context, model.name)
        shown.apply()
      },
      onDismissed = { question = null },
    )
  }
  return check@{ newConfigValues, apply ->
    // A copy, because the estimate also needs the old settings.
    val changed = model.copy(configValues = newConfigValues, instance = null)
    if (!model.isEmbedding || estimateModelRam(changed) <= estimateModelRam(model)) return@check apply()
    // "Don't ask again" was the answer for settings that need less RAM.
    ServerPrefs.askAgainAboutLowRam(context, model.name)
    showMemoryWarningAgain(context, model.name)
    val main = running.mainName?.let(findModel)
    when {
      running.second.activeName == model.name && main != null ->
        withEnoughSharedRam(SharedRamRequest(added = changed, kept = main, freed = model)) { apply() }
      running.uses(model) && isMemoryLow(context, changed) -> question = SettingsRamQuestion(changed, apply)
      else -> apply()
    }
  }
}
