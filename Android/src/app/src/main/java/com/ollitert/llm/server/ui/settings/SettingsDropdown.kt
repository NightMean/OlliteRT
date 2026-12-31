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

package com.ollitert.llm.server.ui.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.ui.common.MenuOption
import com.ollitert.llm.server.ui.common.OptionsMenu
import com.ollitert.llm.server.ui.modelmanager.components.ModelFeatureChip
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary

internal typealias SettingsDropdownOption<T> = MenuOption<T>

/** Shared boxed selector used throughout Settings. By default, it shows the icon and the tag of the selected option. */
@Composable
internal fun <T> SettingsDropdown(
  selectedValue: T,
  options: List<SettingsDropdownOption<T>>,
  onSelected: (T) -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  icon: ImageVector? = options.firstOrNull { it.value == selectedValue }?.icon,
  iconDescription: String? = null,
  tag: String? = options.firstOrNull { it.value == selectedValue }?.tag,
  onOpen: () -> Unit = {},
) {
  var expanded by remember(enabled) { mutableStateOf(false) }
  val selectedLabel = options.firstOrNull { it.value == selectedValue }?.label
    ?: options.firstOrNull()?.label.orEmpty()
  val arrowRotation by animateFloatAsState(
    targetValue = if (expanded) 180f else 0f,
    label = "SettingsDropdownArrowRotation",
  )

  BoxWithConstraints(modifier = modifier) {
    val shape = OutlinedTextFieldDefaults.shape
    // Not a text field, because that cuts a long name in the middle of a letter.
    Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = OutlinedTextFieldDefaults.MinHeight)
        .clip(shape)
        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .border(OutlinedTextFieldDefaults.UnfocusedBorderThickness, if (expanded) OlliteRTPrimary else MaterialTheme.colorScheme.outline, shape)
        .clickable(enabled = enabled, role = Role.DropdownList) {
          val willExpand = !expanded
          if (willExpand) onOpen()
          expanded = willExpand
        }
        .padding(start = 16.dp, end = 12.dp),
    ) {
      if (icon != null) {
        Icon(icon, contentDescription = iconDescription, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(12.dp))
      }
      Text(
        text = selectedLabel,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      Spacer(modifier = Modifier.width(8.dp))
      if (tag != null) {
        ModelFeatureChip(tag, containerColor = MaterialTheme.colorScheme.surfaceContainerHighest)
        Spacer(modifier = Modifier.width(8.dp))
      }
      Icon(
        imageVector = Icons.Outlined.ExpandMore,
        contentDescription = stringResource(if (expanded) R.string.cd_collapse else R.string.cd_expand),
        tint = if (expanded) OlliteRTPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
          .size(24.dp)
          .rotate(arrowRotation),
      )
    }
    OptionsMenu(
      expanded = expanded,
      options = options,
      selectedValue = selectedValue,
      onSelected = onSelected,
      onDismiss = { expanded = false },
      modifier = Modifier.width(maxWidth),
    )
  }
}
