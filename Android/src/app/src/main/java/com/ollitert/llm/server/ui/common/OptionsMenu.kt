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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.ui.modelmanager.components.ModelFeatureChip
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary

internal data class MenuOption<T>(
  val value: T,
  val label: String,
  val dividerAfter: Boolean = false,
  val tag: String? = null,
  val icon: ImageVector? = null,
)

/** The open list of a dropdown. It marks the selected option. */
@Composable
internal fun <T> OptionsMenu(
  expanded: Boolean,
  options: List<MenuOption<T>>,
  selectedValue: T?,
  onSelected: (T) -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
) {
  DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, modifier = modifier) {
    options.forEachIndexed { index, option ->
      val selected = option.value == selectedValue
      DropdownMenuItem(
        text = {
          Text(
            text = option.label,
            color = if (selected) OlliteRTPrimary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        },
        leadingIcon = option.icon?.let { { Icon(it, contentDescription = null, modifier = Modifier.size(20.dp)) } },
        trailingIcon = if (selected || option.tag != null) {
          {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              if (option.tag != null) {
                ModelFeatureChip(option.tag, containerColor = MaterialTheme.colorScheme.surfaceContainerHighest)
              }
              if (selected) {
                Icon(
                  imageVector = Icons.Outlined.Check,
                  contentDescription = null,
                  tint = OlliteRTPrimary,
                  modifier = Modifier.size(20.dp),
                )
              }
            }
          }
        } else {
          null
        },
        onClick = {
          onSelected(option.value)
          onDismiss()
        },
        modifier = Modifier.background(
          if (selected) OlliteRTPrimary.copy(alpha = 0.12f) else Color.Transparent,
        ),
      )
      if (option.dividerAfter && index < options.lastIndex) HorizontalDivider()
    }
  }
}
