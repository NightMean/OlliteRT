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
package com.ollitert.llm.server.ui.modelmanager

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.res.stringResource
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.allowlist.ModelDefaults
import com.ollitert.llm.server.data.allowlist.speechToTextConfigOf
import com.ollitert.llm.server.data.allowlist.textToSpeechConfigOf
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.EmbeddingSizes
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.defaultVoiceOf
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.configSpeed
import com.ollitert.llm.server.data.prefs.configVoice
import com.ollitert.llm.server.data.prefs.createTextToSpeechConfigs
import com.ollitert.llm.server.ui.common.ConfigEditorsPanel
import com.ollitert.llm.server.ui.common.MenuOption
import com.ollitert.llm.server.ui.common.NumberInputState

private val speedConfig =
  createTextToSpeechConfigs(voices = emptyList(), voice = null, speed = null, accelerators = listOf(Accelerator.CPU))
    .filter { it.key == ConfigKeys.SPEED }

/** The default voice and speed of a text-to-speech model. Without known voices, only the speed. */
@Composable
internal fun TextToSpeechDefaultsFields(
  voices: List<Voice>,
  values: SnapshotStateMap<String, Any>,
  numberInput: NumberInputState,
  enabled: Boolean = true,
) {
  if (voices.isNotEmpty()) {
    FormDropdown(
      label = stringResource(R.string.config_label_voice),
      options = voices.map { MenuOption(it.id, it.id) },
      selected = defaultVoiceOf(voices, values.configVoice()),
      onSelected = { values[ConfigKeys.VOICE.id] = it },
      modifier = Modifier.fillMaxWidth(),
      enabled = enabled,
    )
  }
  ConfigEditorsPanel(speedConfig, values, numberInput)
}

/** What the user entered in the import form or in the form for the defaults. Null if it is not valid. */
internal fun modelDefaultsFrom(
  type: ModelType,
  values: Map<String, Any>,
  embeddingForm: EmbeddingForm,
  embeddingSizes: EmbeddingSizes,
  voices: List<Voice>,
): ModelDefaults? {
  val accelerators = acceleratorLabelsFrom(values)
  return when (type) {
    ModelType.CHAT -> ModelDefaults.Chat(chatConfigFrom(values))
    ModelType.EMBEDDING -> embeddingForm.toConfig(embeddingSizes, accelerators)?.let { ModelDefaults.Embedding(it) }
    ModelType.SPEECH_TO_TEXT -> ModelDefaults.SpeechToText(speechToTextConfigOf(accelerators))
    ModelType.TEXT_TO_SPEECH ->
      ModelDefaults.TextToSpeech(textToSpeechConfigOf(voices, accelerators, values.configVoice(), values.configSpeed()))
  }
}
