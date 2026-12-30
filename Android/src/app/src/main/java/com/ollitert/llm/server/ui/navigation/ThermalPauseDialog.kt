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

package com.ollitert.llm.server.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.service.thermal.ThermalPause
import com.ollitert.llm.server.service.thermal.ThermalSnapshot

@Composable
internal fun ThermalPauseDialog(thermal: ThermalSnapshot, onDismiss: () -> Unit) {
  val battery = thermal.batteryTenthsC
  val explanation = when (thermal.pause) {
    ThermalPause.ANDROID -> if (thermal.batteryHot) R.string.thermal_pause_both else R.string.thermal_pause_android
    ThermalPause.BATTERY -> if (battery == null) R.string.thermal_pause_missing_battery else R.string.thermal_pause_battery
    ThermalPause.UNAVAILABLE -> R.string.thermal_pause_missing
    null -> return
  }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.settings_thermal_protection)) },
    text = {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        ThermalDetail(
          R.string.settings_battery_temperature,
          if (battery == null) stringResource(R.string.settings_thermal_unavailable)
          else stringResource(R.string.settings_battery_reading, battery / 10.0),
        )
        // Android throttling alone has no battery temperature threshold for recovery.
        if (thermal.batteryHot) {
          ThermalDetail(R.string.thermal_limit_label, stringResource(R.string.temperature_celsius, thermal.limitC))
          ThermalDetail(R.string.thermal_resume_label, stringResource(R.string.temperature_celsius, thermal.resumeBelowC))
        }
        Text(stringResource(explanation))
        Text(
          text = stringResource(
            R.string.thermal_change_settings,
            stringResource(R.string.topbar_settings),
            stringResource(R.string.settings_card_model_behaviour),
          ),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
    },
  )
}

@Composable
private fun ThermalDetail(@StringRes label: Int, value: String) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Text(stringResource(label), modifier = Modifier.weight(1f))
    Text(value, style = MaterialTheme.typography.titleSmall)
  }
}
