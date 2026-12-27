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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.ui.common.KeepInList
import com.ollitert.llm.server.ui.common.PlainTooltipIconButton
import com.ollitert.llm.server.ui.theme.customColors

private const val UNAVAILABLE_ALPHA = 0.4f

/** One downloadable file of a model in the variant picker. */
@Composable
internal fun VariantRow(
  title: String,
  details: List<String>,
  selected: Boolean,
  enabled: Boolean,
  onSelect: () -> Unit,
  modifier: Modifier = Modifier,
  note: String? = null,
  fixedContextTokens: Int? = null,
  dimmed: Boolean = false,
  actions: @Composable RowScope.() -> Unit = {},
) {
  val alpha = if (dimmed) UNAVAILABLE_ALPHA else 1f
  Surface(
    shape = RoundedCornerShape(24.dp),
    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = alpha),
    modifier = modifier.fillMaxWidth()
      .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
  ) {
    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
      RadioButton(selected = selected, onClick = null, enabled = enabled)
      Column(Modifier.weight(1f).padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha))
        Text(
          details.joinToString(" · "),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
        )
        if (fixedContextTokens != null) FixedContextNote(fixedContextTokens, Modifier.alpha(alpha))
        if (note != null) Text(note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      actions()
    }
  }
}

/** Warns that the context size of a file cannot be changed, before the user downloads it. */
@Composable
internal fun FixedContextNote(tokens: Int, modifier: Modifier = Modifier) {
  Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
    Icon(
      Icons.Outlined.Lock,
      contentDescription = null,
      tint = MaterialTheme.customColors.warningTextColor,
      modifier = Modifier.size(14.dp),
    )
    Text(
      stringResource(R.string.variant_fixed_context, tokens),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.customColors.warningTextColor,
    )
  }
}

@Immutable
internal data class VariantInfo(val title: String, val paragraphs: List<AnnotatedString>)

/** Explains one variant, so that its row can stay short. */
@Composable
internal fun VariantInfoButton(label: String, info: VariantInfo, modifier: Modifier = Modifier) {
  var showInfo by rememberSaveable { mutableStateOf(false) }
  PlainTooltipIconButton(
    icon = Icons.Outlined.Info,
    tooltip = stringResource(R.string.variant_info_tooltip, label),
    onClick = { showInfo = true },
    modifier = modifier,
    iconSize = 20.dp,
  )
  if (showInfo) {
    KeepInList()
    AlertDialog(
      onDismissRequest = { showInfo = false },
      title = { Text(info.title) },
      text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          info.paragraphs.forEach { Text(it) }
        }
      },
      confirmButton = { TextButton(onClick = { showInfo = false }) { Text(stringResource(R.string.ok)) } },
    )
  }
}

@Composable
internal fun UnsupportedVariantsToggle(count: Int, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
  TextButton(onClick = onToggle, modifier = modifier) {
    Text(
      pluralStringResource(if (expanded) R.plurals.variants_hide_unsupported else R.plurals.variants_show_unsupported, count, count),
      // Keeps the arrow visible when large text fills the row.
      modifier = Modifier.weight(1f, fill = false),
    )
    Icon(
      if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
      contentDescription = null,
      modifier = Modifier.padding(start = 4.dp).size(18.dp),
    )
  }
}
