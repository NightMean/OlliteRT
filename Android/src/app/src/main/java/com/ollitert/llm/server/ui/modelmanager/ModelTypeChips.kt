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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.proto.ModelKind

// Functional roles offered in the type selectors, in display order.
internal val MODEL_TYPE_OPTIONS = listOf("chat", "embedding", "asr", "tts")

/** Chip labels: ASR/TTS are acronyms — keep them all-caps to match the model-card badges. */
internal fun typeChipLabel(opt: String): String = when (opt) {
  "asr" -> "ASR"
  "tts" -> "TTS"
  else -> opt.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}

internal fun modelKindFromString(type: String): ModelKind = when (type) {
  "embedding" -> ModelKind.MODEL_KIND_EMBEDDING
  "asr" -> ModelKind.MODEL_KIND_ASR
  "tts" -> ModelKind.MODEL_KIND_TTS
  else -> ModelKind.MODEL_KIND_CHAT
}

/** Proto kind → selector string. UNSPECIFIED (legacy imports) reads as chat. */
internal fun stringFromModelKind(kind: ModelKind): String = when (kind) {
  ModelKind.MODEL_KIND_EMBEDDING -> "embedding"
  ModelKind.MODEL_KIND_ASR -> "asr"
  ModelKind.MODEL_KIND_TTS -> "tts"
  else -> "chat"
}

/**
 * "Model type" selector: label + two rows of two chips (four in one row crowd the
 * dialog edge). Shared by the import dialog and the edit-imported-model dialog so a
 * wrong pick at import can be corrected later without re-importing the file.
 */
@Composable
internal fun ModelTypeChipRow(
  selected: String,
  onSelected: (String) -> Unit,
  enabled: Boolean = true,
) {
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(
      "Model type",
      style = MaterialTheme.typography.labelLarge,
    )
    MODEL_TYPE_OPTIONS.chunked(2).forEach { rowOptions ->
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        rowOptions.forEach { opt ->
          FilterChip(
            selected = selected == opt,
            onClick = { onSelected(opt) },
            enabled = enabled,
            label = { Text(typeChipLabel(opt)) },
          )
        }
      }
    }
  }
}