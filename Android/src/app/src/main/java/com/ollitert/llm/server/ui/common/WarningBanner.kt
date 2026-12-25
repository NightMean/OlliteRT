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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.ui.theme.OlliteRTWarningContainer
import com.ollitert.llm.server.ui.theme.OlliteRTWarningText

@Composable
internal fun WarningBanner(
  message: String,
  modifier: Modifier = Modifier,
  compact: Boolean = true,
  title: String? = null,
  onClick: (() -> Unit)? = null,
) = WarningBanner(AnnotatedString(message), modifier, compact, title, onClick)

/** For a message with a link or bold text. */
@Composable
internal fun WarningBanner(
  message: AnnotatedString,
  modifier: Modifier = Modifier,
  compact: Boolean = true,
  title: String? = null,
  onClick: (() -> Unit)? = null,
) {
  val clickModifier = if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)
  val horizontalPadding = if (compact) 14.dp else 16.dp
  val verticalPadding = if (compact) 10.dp else 16.dp
  Row(
    modifier = modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(12.dp))
      .background(OlliteRTWarningContainer)
      .then(clickModifier)
      .padding(horizontal = horizontalPadding, vertical = verticalPadding),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    if (compact) {
      Icon(
        imageVector = Icons.Outlined.Warning,
        contentDescription = null,
        tint = OlliteRTWarningText,
        modifier = Modifier.size(18.dp),
      )
    }
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      if (title != null) {
        Text(
          text = title,
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.SemiBold,
          color = OlliteRTWarningText,
          modifier = Modifier.semantics { heading() },
        )
      }
      Text(
        text = message,
        style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
        color = OlliteRTWarningText,
      )
    }
  }
}
