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
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.ui.common.KeepInList
import com.ollitert.llm.server.ui.common.MemoryWarningAlert
import com.ollitert.llm.server.ui.common.isMemoryLow
import com.ollitert.llm.server.ui.common.isMemoryWarningSuppressed
import com.ollitert.llm.server.ui.common.rememberSharedRamCheck
import com.ollitert.llm.server.ui.common.suppressMemoryWarning
import com.ollitert.llm.server.ui.modelmanager.Neighbors

/**
 * Asks before a model starts that probably needs more RAM than the phone has.
 *
 * `neighbors` are the models that run together with it, or null if it runs alone or does not start yet.
 */
@Composable
internal fun rememberStartRamCheck(
  model: Model,
  findModel: (name: String) -> Model?,
): (neighbors: Neighbors?, start: () -> Unit) -> Unit {
  val context = LocalContext.current
  val withEnoughSharedRam = rememberSharedRamCheck()
  var question by remember { mutableStateOf<(() -> Unit)?>(null) }
  question?.let { start ->
    KeepInList()
    MemoryWarningAlert(
      model = model,
      onProceeded = { dontAskAgain ->
        question = null
        if (dontAskAgain) suppressMemoryWarning(context, model.name)
        start()
      },
      onDismissed = { question = null },
    )
  }
  return { neighbors, start ->
    val checkPhoneRam = {
      if (isMemoryLow(context, model) && !isMemoryWarningSuppressed(context, model.name)) question = start else start()
    }
    val kept = neighbors?.kept.orEmpty().mapNotNull(findModel)
    if (kept.isEmpty()) checkPhoneRam()
    // One question about RAM is enough.
    else withEnoughSharedRam(SharedRamRequest(added = model, kept = kept, freed = neighbors?.freed?.let(findModel))) { wasAsked ->
      if (wasAsked) start() else checkPhoneRam()
    }
  }
}
