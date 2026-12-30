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

import android.os.PowerManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.prefs.THERMAL_RESUME_MARGIN_C
import com.ollitert.llm.server.service.thermal.ThermalReadings
import com.ollitert.llm.server.ui.theme.OlliteRTWarningYellow

@Composable
internal fun ThermalSettings(vm: SettingsViewModel, enabled: Boolean) {
  ThermalReadingsPreview(vm.thermalReadings, vm.getToggleEntry(THERMAL_PROTECTION.key)?.saved == true)
  if (enabled) {
    SettingDivider()
    val entry = vm.batteryLimitEntry
    Row(
      modifier = Modifier.alpha(vm.settingAlpha(BATTERY_LIMIT.key)),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(Modifier.weight(1f)) {
        SettingLabel(stringResource(BATTERY_LIMIT.labelRes), vm.searchQuery)
        Text(
          stringResource(R.string.settings_battery_resume, entry.current - THERMAL_RESUME_MARGIN_C),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Spacer(Modifier.width(12.dp))
      SettingsDropdown(
        enabled = vm.isSettingEnabled(BATTERY_LIMIT.key),
        selectedValue = entry.current,
        options = (BATTERY_LIMIT.min..BATTERY_LIMIT.max).map {
          SettingsDropdownOption(it, stringResource(R.string.temperature_celsius, it))
        },
        onSelected = { entry.update(it) },
        modifier = Modifier.width(116.dp),
      )
    }
  }
}

@Composable
private fun ThermalReadingsPreview(readings: ThermalReadings, savedProtection: Boolean) {
  val status = when (readings.androidStatus) {
    PowerManager.THERMAL_STATUS_NONE -> R.string.settings_thermal_normal
    PowerManager.THERMAL_STATUS_LIGHT -> R.string.settings_thermal_light
    PowerManager.THERMAL_STATUS_MODERATE -> R.string.settings_thermal_moderate
    PowerManager.THERMAL_STATUS_SEVERE -> R.string.settings_thermal_severe
    PowerManager.THERMAL_STATUS_CRITICAL -> R.string.settings_thermal_critical
    PowerManager.THERMAL_STATUS_EMERGENCY -> R.string.settings_thermal_emergency
    PowerManager.THERMAL_STATUS_SHUTDOWN -> R.string.settings_thermal_shutdown
    else -> R.string.settings_thermal_unavailable
  }
  val battery = readings.reportedTenthsC
  Spacer(Modifier.height(8.dp))
  ThermalReadingRow(
    stringResource(R.string.settings_battery_temperature),
    if (battery == null) stringResource(R.string.settings_thermal_unavailable)
    else stringResource(R.string.settings_battery_reading, battery / 10.0),
  )
  ThermalReadingRow(stringResource(R.string.settings_thermal_status), stringResource(status))

  val warning = when {
    battery == 0 -> R.string.settings_thermal_zero
    readings.unusual -> R.string.settings_thermal_unusual
    readings.unchanged -> R.string.settings_thermal_unchanged
    else -> null
  }
  val coverage = when {
    !readings.available -> if (savedProtection) R.string.settings_thermal_waiting else R.string.settings_thermal_no_readings
    readings.batteryTenthsC == null -> R.string.settings_thermal_android_only
    readings.androidStatus == null -> R.string.settings_thermal_battery_only
    else -> null
  }
  for (message in listOfNotNull(warning, coverage)) {
    Spacer(Modifier.height(4.dp))
    Text(
      text = stringResource(message),
      style = MaterialTheme.typography.bodySmall,
      color = OlliteRTWarningYellow,
    )
  }
}

@Composable
private fun ThermalReadingRow(label: String, value: String) {
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(
      text = label,
      modifier = Modifier.weight(1f),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.width(8.dp))
    Text(text = value, style = MaterialTheme.typography.labelLarge)
  }
}
