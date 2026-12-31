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

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelCapability
import com.ollitert.llm.server.data.model.NON_CHAT_CAPABILITIES
import com.ollitert.llm.server.ui.common.highlightSearchMatches
import com.ollitert.llm.server.ui.common.npuLabelResId
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary

/**
 * Displays capability chips (Text, Vision, Audio, Thinking) for a model.
 * Chat models show "Text"; other chips appear based on model flags.
 * Horizontally scrollable so chips that don't fit scroll off-screen.
 */
@Composable
fun CapabilityChips(
  capabilities: Set<ModelCapability>,
  modifier: Modifier = Modifier,
  searchQuery: String = "",
) {
  Row(
    modifier = modifier.horizontalScroll(rememberScrollState()),
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    if (NON_CHAT_CAPABILITIES.none { it in capabilities }) {
      ModelFeatureChip(label = stringResource(R.string.capability_text), searchQuery = searchQuery)
    }
    for (cap in ModelCapability.entries) {
      if (cap in capabilities) {
        val label = when (cap) {
          ModelCapability.EMBEDDING -> R.string.capability_embedding
          ModelCapability.SPEECH_TO_TEXT -> R.string.capability_speech_to_text
          ModelCapability.TEXT_TO_SPEECH -> R.string.capability_text_to_speech
          ModelCapability.VISION -> R.string.capability_vision
          ModelCapability.AUDIO -> R.string.capability_audio
          ModelCapability.THINKING -> R.string.capability_thinking
          ModelCapability.TOOLS -> R.string.capability_tools
          ModelCapability.NPU -> npuLabelResId
          ModelCapability.SPECULATIVE_DECODING -> R.string.capability_speculative_decoding
        }
        ModelFeatureChip(label = stringResource(label), searchQuery = searchQuery)
      }
    }
  }
}

@Composable
fun ModelFeatureChip(
  label: String,
  modifier: Modifier = Modifier,
  searchQuery: String = "",
  containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
  textColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
  textStyle: TextStyle = MaterialTheme.typography.labelSmall,
  maxLines: Int = 1,
) {
  Row(
    modifier = modifier
      .clip(RoundedCornerShape(6.dp))
      .background(containerColor)
      .padding(horizontal = 8.dp, vertical = 3.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = highlightSearchMatches(label, searchQuery, OlliteRTPrimary),
      style = textStyle,
      color = textColor,
      maxLines = maxLines,
    )
  }
}
