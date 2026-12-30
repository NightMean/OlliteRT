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

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.ModelLoadPhase
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.service.thermal.ThermalPause
import com.ollitert.llm.server.service.thermal.ThermalSnapshot
import com.ollitert.llm.server.ui.theme.OlliteRTGreen400
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import com.ollitert.llm.server.ui.theme.OlliteRTWarningText

internal enum class StatusPillState(@StringRes val label: Int) {
  STOPPED(R.string.status_pill_stopped),
  STARTING(R.string.status_pill_starting),
  RETRYING_CPU(R.string.status_pill_retrying_cpu),
  RUNNING(R.string.status_pill_running),
  PROCESSING(R.string.status_pill_processing),
  COOLING(R.string.status_pill_cooling),
  PAUSED(R.string.status_pill_paused),
  ERROR(R.string.status_pill_error),
}

internal fun statusPillState(
  status: ServerStatus,
  isInferring: Boolean,
  phase: ModelLoadPhase,
  thermal: ThermalSnapshot?,
): StatusPillState = when (status) {
  ServerStatus.STOPPED -> StatusPillState.STOPPED
  ServerStatus.ERROR -> StatusPillState.ERROR
  ServerStatus.LOADING -> if (phase == ModelLoadPhase.RETRYING_CPU) StatusPillState.RETRYING_CPU
    else StatusPillState.STARTING
  // Cancellation can leave isInferring true briefly after the server stops accepting work.
  ServerStatus.RUNNING -> when (thermal?.pause) {
    ThermalPause.ANDROID -> StatusPillState.COOLING
    ThermalPause.BATTERY -> if (thermal.batteryTenthsC == null) StatusPillState.PAUSED else StatusPillState.COOLING
    ThermalPause.UNAVAILABLE -> StatusPillState.PAUSED
    null -> if (isInferring) StatusPillState.PROCESSING else StatusPillState.RUNNING
  }
}

@Composable
internal fun StatusPill(state: StatusPillState, modifier: Modifier = Modifier) {
  val dotColor = when (state) {
    StatusPillState.PROCESSING -> OlliteRTPrimary
    StatusPillState.RETRYING_CPU, StatusPillState.COOLING, StatusPillState.PAUSED -> OlliteRTWarningText
    StatusPillState.STARTING -> MaterialTheme.colorScheme.onSurfaceVariant
    StatusPillState.RUNNING -> OlliteRTGreen400
    StatusPillState.STOPPED, StatusPillState.ERROR -> MaterialTheme.colorScheme.error
  }

  val animatedDotColor by animateColorAsState(
    targetValue = dotColor,
    animationSpec = tween(300),
    label = "dotColor",
  )

  Row(
    modifier = modifier
      .clip(RoundedCornerShape(50))
      .background(MaterialTheme.colorScheme.surfaceContainerHigh)
      .padding(horizontal = 12.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    if (state == StatusPillState.STARTING || state == StatusPillState.RETRYING_CPU) {
      CircularProgressIndicator(
        modifier = Modifier.size(12.dp),
        color = animatedDotColor,
        strokeWidth = 2.dp,
      )
    } else {
      Box(
        modifier = Modifier
          .size(8.dp)
          .clip(RoundedCornerShape(50))
          .background(animatedDotColor)
      )
    }
    Spacer(modifier = Modifier.width(6.dp))
    AnimatedContent(
      targetState = stringResource(state.label),
      transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(200)) },
      label = "statusLabel",
    ) { targetLabel ->
      Text(
        text = targetLabel,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurface,
        fontWeight = FontWeight.SemiBold,
      )
    }
  }
}
