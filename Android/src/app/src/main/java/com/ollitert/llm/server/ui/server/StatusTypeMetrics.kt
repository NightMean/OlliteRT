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

package com.ollitert.llm.server.ui.server

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.EmbeddingMetrics
import com.ollitert.llm.server.common.SpeechMetrics
import com.ollitert.llm.server.common.formatAudioLength
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.ui.common.icon
import com.ollitert.llm.server.ui.common.labelResId

/** The requests to a model that cannot chat, with the values that make sense for its type. */
@Immutable
internal data class TypeMetrics(
  val requests: Long,
  @param:StringRes val amountLabel: Int,
  val amount: String,
  val lastMs: Long,
  val avgMs: Long,
)

internal fun EmbeddingMetrics.forStatus() =
  TypeMetrics(requests, R.string.status_metric_tokens_in, tokensIn.toString(), lastMs, avgMs)

internal fun SpeechMetrics.forStatus(type: ModelType) = TypeMetrics(
  requests,
  if (type == ModelType.SPEECH_TO_TEXT) R.string.status_metric_audio_in else R.string.status_metric_audio_out,
  formatAudioLength(audioMs),
  lastMs,
  avgMs,
)

/** The number of requests is always visible, and a tap shows the other values. */
@Composable
internal fun TypeMetricsRow(type: ModelType, metrics: TypeMetrics) {
  var expanded by rememberSaveable { mutableStateOf(false) }
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(24.dp))
      .background(MaterialTheme.colorScheme.surfaceContainerLow),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clickable(
          onClickLabel = stringResource(if (expanded) R.string.logs_body_collapse_cd else R.string.logs_body_expand_cd),
        ) { expanded = !expanded }
        .heightIn(min = 60.dp)
        .padding(horizontal = 16.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Icon(
        imageVector = type.icon,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(22.dp),
      )
      Text(
        text = stringResource(type.labelResId),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.weight(1f),
      )
      Text(
        text = pluralStringResource(R.plurals.logs_group_requests, metrics.requests.toInt(), metrics.requests.toInt()),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Icon(
        imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp),
      )
    }
    AnimatedVisibility(visible = expanded) {
      Column(
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        MetricRow(
          R.string.status_metric_requests to metrics.requests.toString(),
          metrics.amountLabel to metrics.amount,
          isNested = true,
        )
        TypeDurations(metrics, isNested = true)
      }
    }
  }
}

@Composable
internal fun TypeDurations(metrics: TypeMetrics, isNested: Boolean = false) {
  // A short text can take less than one millisecond.
  @Composable
  fun duration(ms: Long) = stringResource(if (metrics.requests > 0) R.string.status_value_ms else R.string.status_value_no_data, ms)
  MetricRow(
    R.string.status_metric_last_request to duration(metrics.lastMs),
    R.string.status_metric_avg_request to duration(metrics.avgMs),
    isNested = isNested,
  )
}
