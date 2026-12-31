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

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.ui.common.MenuOption
import com.ollitert.llm.server.ui.common.OptionsMenu

/** A dropdown that looks like the other fields of the import form. A single option is locked. */
@Composable
internal fun <T : Any> FormDropdown(
  label: String,
  options: List<MenuOption<T>>,
  selected: T?,
  onSelected: (T) -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  val canChoose = options.size > 1
  var expanded by remember { mutableStateOf(false) }
  val shape = RoundedCornerShape(4.dp)
  Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(label, style = MaterialTheme.typography.titleSmall)
    BoxWithConstraints {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .alpha(if (canChoose) 1f else DISABLED_ALPHA)
          .border(
            width = if (expanded) 2.dp else 1.dp,
            color = if (expanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            shape = shape,
          )
          .clip(shape)
          .clickable(enabled = enabled && canChoose, role = Role.DropdownList) { expanded = true }
          .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          options.firstOrNull { it.value == selected }?.label ?: selected?.toString()
            ?: stringResource(R.string.inference_settings_hint_set_by_model),
          style = MaterialTheme.typography.bodyLarge,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Icon(
          if (canChoose) Icons.Outlined.ExpandMore else Icons.Outlined.Lock,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(if (canChoose) 20.dp else 16.dp),
        )
      }
      OptionsMenu(
        expanded = expanded,
        options = options,
        selectedValue = selected,
        onSelected = onSelected,
        onDismiss = { expanded = false },
        modifier = Modifier.width(maxWidth),
      )
    }
    if (!canChoose && selected != null) {
      Text(
        stringResource(R.string.inference_settings_hint_set_by_model),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
