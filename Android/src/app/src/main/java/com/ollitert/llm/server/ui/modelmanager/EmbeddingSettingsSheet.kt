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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.maxTokensInt
import com.ollitert.llm.server.data.prefs.vectorSizeInt
import com.ollitert.llm.server.runtime.GpuAvailability
import com.ollitert.llm.server.ui.common.GpuUnavailableDialog
import com.ollitert.llm.server.ui.common.WarningBanner
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary

/** The settings of an embedding model. It writes no text, so it has no sampling settings and no prompt. */
@Composable
internal fun EmbeddingSettingsSheet(
  model: Model,
  onDismiss: () -> Unit,
  onApply: (configValues: Map<String, Any>, isReset: Boolean) -> Unit,
  onEditDefaults: (() -> Unit)?,
) {
  val configValues = model.configValues
  val sizes = model.embeddingSizes
  val accelerators = model.accelerators.ifEmpty { listOf(Accelerator.CPU) }
  val gpuAccessible = GpuAvailability.isOpenClAccessible
  // 0 stands for a size that the file does not show. The model then uses its own size.
  val savedVectorSize = configValues.vectorSizeInt() ?: sizes.defaultVectorSize ?: 0
  var maxTokens by rememberSaveable { mutableIntStateOf(configValues.maxTokensInt() ?: sizes.defaultMaxTokens ?: 0) }
  var vectorSize by rememberSaveable { mutableIntStateOf(savedVectorSize) }
  var accelerator by rememberSaveable { mutableStateOf(usableAccelerator(configValues, accelerators, gpuAccessible)) }
  var showGpuInfo by remember { mutableStateOf(false) }
  var showReset by remember { mutableStateOf(false) }

  if (showGpuInfo) GpuUnavailableDialog(onDismiss = { showGpuInfo = false })
  if (showReset) {
    ResetSettingsDialog(
      onDismiss = { showReset = false },
      onConfirm = {
        showReset = false
        onApply(configValues + model.configs.associate { it.key.id to it.defaultValue }, true)
      },
    )
  }

  SettingsSheet(onDismiss, onEditDefaults, onReset = { showReset = true }) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Bottom,
    ) {
      ParameterDropdownBox(
        label = stringResource(R.string.inference_settings_label_max_tokens),
        value = maxTokens,
        options = sizes.maxTokens,
        onSelected = { maxTokens = it },
        modifier = Modifier.weight(1f),
      )
      ParameterDropdownBox(
        label = stringResource(R.string.inference_settings_label_vector_size),
        value = vectorSize,
        options = sizes.vectorSizes,
        onSelected = { vectorSize = it },
        modifier = Modifier.weight(1f),
      )
    }
    if (vectorSize != savedVectorSize) WarningBanner(stringResource(R.string.embedding_vector_size_changed))
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(16.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .padding(horizontal = 16.dp, vertical = 14.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(Icons.Outlined.Info, contentDescription = null, tint = OlliteRTPrimary, modifier = Modifier.size(24.dp))
      Text(
        stringResource(R.string.embedding_settings_explanation),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    AcceleratorSelectionCard(
      availableAccelerators = accelerators,
      selectedAccelerator = accelerator,
      gpuAccessible = gpuAccessible,
      onSelect = { accelerator = it },
      onShowGpuInfo = { showGpuInfo = true },
    )
    val canChangeTokens = sizes.maxTokens.size > 1
    val canChangeAccelerator = accelerators.size > 1
    if (canChangeTokens || canChangeAccelerator) {
      ReloadNote(
        stringResource(
          when {
            !canChangeAccelerator -> R.string.embedding_reload_max_tokens
            !canChangeTokens -> R.string.embedding_reload_accelerator
            else -> R.string.embedding_reload_both
          },
        ),
      )
    }
    SaveSettingsButton(
      onClick = {
        onApply(
          configValues + mapOf(
            ConfigKeys.MAX_TOKENS.id to maxTokens,
            ConfigKeys.VECTOR_SIZE.id to vectorSize,
            ConfigKeys.ACCELERATOR.id to accelerator.label,
          ),
          false,
        )
      },
    )
  }
}
