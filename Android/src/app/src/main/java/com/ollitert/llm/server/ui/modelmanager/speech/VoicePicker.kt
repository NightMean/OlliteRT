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

package com.ollitert.llm.server.ui.modelmanager.speech

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.copyToClipboard
import com.ollitert.llm.server.data.model.Voice
import com.ollitert.llm.server.data.model.defaultVoiceOf
import com.ollitert.llm.server.data.model.isFemale
import com.ollitert.llm.server.data.model.name
import com.ollitert.llm.server.ui.common.MenuOption
import com.ollitert.llm.server.ui.common.PlainTooltipIconButton
import com.ollitert.llm.server.ui.common.languageNames
import com.ollitert.llm.server.ui.modelmanager.ParameterButtonBox
import com.ollitert.llm.server.ui.modelmanager.ParameterDropdownBox
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import kotlinx.coroutines.delay

private const val COPIED_MARK_MS = 1_400L

/** Chooses a language and one of its voices. Without known [voices], the model uses its own voice. */
@Composable
internal fun VoicePicker(
  voices: List<Voice>,
  selectedId: String,
  onSelected: (id: String) -> Unit,
  previewControls: VoicePreviewControls,
) {
  var isListOpen by rememberSaveable { mutableStateOf(false) }
  val byLanguage = remember(voices) { voices.groupBy { it.language } }
  val selected = voices.firstOrNull { it.id == selectedId }
  val language = selected?.language
  val names = languageNames(byLanguage.keys.filter { it.isNotEmpty() })
  val otherLanguage = stringResource(R.string.speech_settings_language_other)
  fun nameOf(tag: String) = names[tag] ?: otherLanguage
  val languages = names.keys.toList() + byLanguage.keys.filter { it.isEmpty() }

  Column {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
      ParameterDropdownBox(
        label = stringResource(R.string.speech_settings_label_language),
        text = language?.takeIf { names.isNotEmpty() }?.let(::nameOf),
        options = languages.map { MenuOption(it, nameOf(it)) },
        selected = language,
        onSelected = { tag -> if (tag != language) onSelected(defaultVoiceOf(byLanguage[tag].orEmpty())) },
        modifier = Modifier.weight(1f),
      )
      ParameterButtonBox(
        label = stringResource(R.string.speech_settings_label_voice),
        text = selected?.let { voiceLabel(it) },
        enabled = selected != null,
        onClick = { isListOpen = !isListOpen },
        modifier = Modifier.weight(1f),
        isOpen = isListOpen,
      )
    }
    AnimatedVisibility(visible = isListOpen && selected != null) {
      // A new language starts at the top of its list.
      key(language) {
        VoiceList(byLanguage[language].orEmpty(), selectedId, onSelected, previewControls, Modifier.padding(top = 8.dp))
      }
    }
  }
}

@Composable
private fun VoiceList(
  voices: List<Voice>,
  selectedId: String,
  onSelected: (id: String) -> Unit,
  previewControls: VoicePreviewControls,
  modifier: Modifier = Modifier,
) {
  val listState = rememberLazyListState(voices.indexOfFirst { it.id == selectedId }.coerceAtLeast(0))
  LazyColumn(
    state = listState,
    modifier = modifier
      .fillMaxWidth()
      .selectableGroup()
      .heightIn(max = 246.dp)
      .clip(RoundedCornerShape(16.dp))
      .background(MaterialTheme.colorScheme.surfaceContainerHigh),
  ) {
    itemsIndexed(voices, key = { _, voice -> voice.id }) { index, voice ->
      if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.surfaceContainerHighest)
      VoiceRow(voice, isSelected = voice.id == selectedId, onSelected = { onSelected(voice.id) }, previewControls)
    }
  }
}

@Composable
private fun VoiceRow(voice: Voice, isSelected: Boolean, onSelected: () -> Unit, previewControls: VoicePreviewControls) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .selectable(selected = isSelected, role = Role.RadioButton, onClick = onSelected)
      .heightIn(min = 52.dp)
      .padding(start = 14.dp, end = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    RadioButton(selected = isSelected, onClick = null)
    Column(Modifier.weight(1f).padding(start = 12.dp)) {
      Text(voiceLabel(voice), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
      Text(voice.id, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    CopyVoiceIdButton(voice.id)
    PlayVoiceButton(voice, previewControls)
  }
}

@Composable
private fun PlayVoiceButton(voice: Voice, controls: VoicePreviewControls) {
  val isActive = controls.preview.voiceId == voice.id
  val isWaiting = isActive && !controls.preview.isPlaying
  val label = if (isActive) stringResource(R.string.cd_stop_voice) else stringResource(R.string.cd_play_voice, voice.name)
  if (isWaiting) IconButton(onClick = controls.stop) {
    CircularProgressIndicator(
      modifier = Modifier.size(20.dp).semantics { contentDescription = label },
      color = OlliteRTPrimary,
      strokeWidth = 2.dp,
    )
  } else PlainTooltipIconButton(
    icon = if (isActive) Icons.Outlined.StopCircle else Icons.Outlined.PlayCircle,
    tooltip = label,
    onClick = { if (isActive) controls.stop() else controls.play(voice) },
    tint = OlliteRTPrimary,
    iconSize = 26.dp,
  )
}

/** Clients need the ID in their own settings. */
@Composable
private fun CopyVoiceIdButton(id: String) {
  val context = LocalContext.current
  var isCopied by remember { mutableStateOf(false) }
  if (isCopied) {
    LaunchedEffect(Unit) {
      delay(COPIED_MARK_MS)
      isCopied = false
    }
  }
  PlainTooltipIconButton(
    icon = if (isCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
    tooltip = stringResource(R.string.cd_copy_voice_id, id),
    onClick = {
      copyToClipboard(context, "OlliteRT Voice ID", id)
      isCopied = true
    },
    tint = if (isCopied) OlliteRTPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
    iconSize = 18.dp,
  )
}

@Composable
internal fun voiceLabel(voice: Voice): String = when (voice.isFemale) {
  true -> stringResource(R.string.voice_name_female, voice.name)
  false -> stringResource(R.string.voice_name_male, voice.name)
  null -> voice.name
}
