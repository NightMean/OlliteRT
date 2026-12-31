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

import android.content.Context
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.common.copyToClipboard
import com.ollitert.llm.server.common.getWifiIpAddress
import com.ollitert.llm.server.data.prefs.ServerBindMode
import com.ollitert.llm.server.data.prefs.formatHostForUrl
import com.ollitert.llm.server.ui.settings.SettingsViewModel
import com.ollitert.llm.server.ui.theme.OlliteRTPrimary
import com.ollitert.llm.server.ui.theme.OlliteRTWarningText

@Composable
internal fun HomeAssistantCard(vm: SettingsViewModel, context: Context) {
  var haIntegrationEnabled by remember { mutableStateOf(vm.isHaIntegrationEnabled()) }
  var showUnprotectedWarning by remember { mutableStateOf(false) }

  if (showUnprotectedWarning) {
    AlertDialog(
      onDismissRequest = { showUnprotectedWarning = false },
      icon = { Icon(Icons.Outlined.Warning, contentDescription = null, tint = OlliteRTWarningText) },
      title = { Text(stringResource(R.string.dialog_ha_unprotected_title)) },
      text = { Text(stringResource(R.string.dialog_ha_unprotected_body)) },
      confirmButton = {
        Button(onClick = {
          showUnprotectedWarning = false
          haIntegrationEnabled = true
          vm.setHaIntegrationEnabled(true)
        }) { Text(stringResource(R.string.button_enable_anyway)) }
      },
      dismissButton = {
        Button(
          onClick = { showUnprotectedWarning = false },
          colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
          ),
        ) { Text(stringResource(R.string.cancel)) }
      },
    )
  }

  SettingsCard(
    iconRes = R.drawable.ic_home_assistant,
    title = stringResource(R.string.settings_card_home_assistant),
    searchQuery = vm.searchQuery,
  ) {
    ToggleSettingRow(
      label = stringResource(R.string.settings_ha_rest_api),
      description = stringResource(R.string.settings_ha_rest_api_desc),
      checked = haIntegrationEnabled,
      onCheckedChange = { enabled ->
        if (enabled && vm.bearerTokenEntry.saved.isBlank()) {
          showUnprotectedWarning = true
        } else {
          haIntegrationEnabled = enabled
          vm.setHaIntegrationEnabled(enabled)
        }
      },
      searchQuery = vm.searchQuery,
    )

    if (haIntegrationEnabled) {
      SettingDivider()

      val currentPort = vm.portText.toIntOrNull() ?: vm.portEntry.saved
      val wifiIp = remember { getWifiIpAddress(context) }
      val bindMode = ServerBindMode.fromPreference(vm.serverBindModeEntry.current)
      val currentIp = when (bindMode) {
        ServerBindMode.ALL_INTERFACES -> wifiIp ?: "<YOUR_DEVICE_IP>"
        ServerBindMode.LOOPBACK -> "localhost"
        ServerBindMode.CUSTOM -> vm.customBindAddressEntry.current.ifBlank { "<YOUR_DEVICE_IP>" }
      }
      val isLoopbackOnly = bindMode == ServerBindMode.LOOPBACK
      val currentToken = if (vm.bearerEnabledEntry.current) vm.bearerTokenEntry.current else ""
      val baseUrl = "http://${formatHostForUrl(currentIp)}:$currentPort"

      val authYaml = if (currentToken.isNotBlank()) "    headers:\n      Authorization: \"Bearer $currentToken\"\n" else ""

      val haConfig = buildString {
        appendLine("# OlliteRT — Home Assistant REST Integration")
        appendLine("# Add this to your configuration.yaml")
        appendLine("# Docs: GET /health?metrics=true and GET /v1/server/config for sensors")
        appendLine("#       POST /v1/server/* for commands and configuration updates")
        appendLine()

        appendLine("rest:")
        appendLine("  - resource: \"$baseUrl/health?metrics=true\"")
        appendLine("    scan_interval: 30")
        if (currentToken.isNotBlank()) {
          append(authYaml)
        }
        appendLine("    sensor:")
        appendLine("      - name: \"OlliteRT Status\"")
        appendLine("        value_template: \"{{ value_json.status }}\"")
        appendLine("      - name: \"OlliteRT Model\"")
        appendLine("        value_template: \"{{ value_json.model | default('none') }}\"")
        appendLine("      - name: \"OlliteRT Embedding Model\"")
        appendLine("        value_template: \"{{ value_json.embedding_model | default('none') }}\"")
        appendLine("      - name: \"OlliteRT Embedding Model Status\"")
        appendLine("        value_template: \"{{ value_json.embedding_model_status | default('none') }}\"")
        appendLine("      - name: \"OlliteRT STT Model\"")
        appendLine("        value_template: \"{{ value_json.speech_to_text_model | default('none') }}\"")
        appendLine("      - name: \"OlliteRT STT Model Status\"")
        appendLine("        value_template: \"{{ value_json.speech_to_text_model_status | default('none') }}\"")
        appendLine("      - name: \"OlliteRT TTS Model\"")
        appendLine("        value_template: \"{{ value_json.text_to_speech_model | default('none') }}\"")
        appendLine("      - name: \"OlliteRT TTS Model Status\"")
        appendLine("        value_template: \"{{ value_json.text_to_speech_model_status | default('none') }}\"")
        appendLine("      - name: \"OlliteRT Uptime\"")
        appendLine("        value_template: \"{{ value_json.uptime_seconds | default(0) }}\"")
        appendLine("        unit_of_measurement: \"s\"")
        appendLine("      - name: \"OlliteRT Thinking\"")
        appendLine("        value_template: \"{{ value_json.thinking_enabled | default(false) }}\"")
        appendLine("      - name: \"OlliteRT Accelerator\"")
        appendLine("        value_template: \"{{ value_json.accelerator | default('unknown') }}\"")
        appendLine("      - name: \"OlliteRT Idle\"")
        appendLine("        value_template: \"{{ value_json.is_idle_unloaded | default(false) }}\"")
        appendLine("      - name: \"OlliteRT Thermal Protection\"")
        appendLine("        value_template: \"{{ 'off' if value_json.thermal is not defined else ('ready' if value_json.thermal.accepting else 'paused') }}\"")
        appendLine("      - name: \"OlliteRT Requests\"")
        appendLine("        value_template: \"{{ value_json.metrics.requests_total | default(0) }}\"")
        appendLine("      - name: \"OlliteRT Embedding Requests\"")
        appendLine("        value_template: \"{{ value_json.metrics.requests_embedding | default(0) }}\"")
        appendLine("      - name: \"OlliteRT STT Requests\"")
        appendLine("        value_template: \"{{ value_json.metrics.requests_speech_to_text | default(0) }}\"")
        appendLine("      - name: \"OlliteRT TTS Requests\"")
        appendLine("        value_template: \"{{ value_json.metrics.requests_text_to_speech | default(0) }}\"")
        appendLine("      - name: \"OlliteRT Errors\"")
        appendLine("        value_template: \"{{ value_json.metrics.errors_total | default(0) }}\"")
        appendLine("      - name: \"OlliteRT TTFB\"")
        appendLine("        value_template: \"{{ value_json.metrics.ttfb_avg_ms | default(0) }}\"")
        appendLine("        unit_of_measurement: \"ms\"")
        appendLine("      - name: \"OlliteRT Decode Speed\"")
        appendLine("        value_template: \"{{ value_json.metrics.decode_tokens_per_second | default(0) | round(1) }}\"")
        appendLine("        unit_of_measurement: \"t/s\"")
        appendLine("      - name: \"OlliteRT Context Usage\"")
        appendLine("        value_template: \"{{ value_json.metrics.context_utilization_percent | default(0) | round(1) }}\"")
        appendLine("        unit_of_measurement: \"%\"")
        appendLine()

        appendLine("  - resource: \"$baseUrl/v1/server/config\"")
        appendLine("    scan_interval: 30")
        if (currentToken.isNotBlank()) {
          append(authYaml)
        }
        appendLine("    sensor:")
        appendLine("      - name: \"OlliteRT Configured Seed\"")
        appendLine("        value_template: \"{{ value_json.default_seed if value_json.default_seed is number else 'random' }}\"")
        appendLine("      - name: \"OlliteRT Configured Accelerator\"")
        appendLine("        value_template: \"{{ value_json.accelerator | default('unknown') }}\"")
        appendLine()

        appendLine("rest_command:")

        appendLine("  ollitert_stop:")
        appendLine("    url: \"$baseUrl/v1/server/stop\"")
        appendLine("    method: POST")
        if (currentToken.isNotBlank()) append(authYaml)
        appendLine("    content_type: \"application/json\"")

        appendLine("  ollitert_reload:")
        appendLine("    url: \"$baseUrl/v1/server/reload\"")
        appendLine("    method: POST")
        if (currentToken.isNotBlank()) append(authYaml)
        appendLine("    content_type: \"application/json\"")

        appendLine("  ollitert_thinking:")
        appendLine("    url: \"$baseUrl/v1/server/thinking\"")
        appendLine("    method: POST")
        if (currentToken.isNotBlank()) append(authYaml)
        appendLine("    content_type: \"application/json\"")
        appendLine("    payload: '{\"enabled\": {{ enabled }}}'")

        appendLine("  ollitert_config:")
        appendLine("    url: \"$baseUrl/v1/server/config\"")
        appendLine("    method: POST")
        if (currentToken.isNotBlank()) append(authYaml)
        appendLine("    content_type: \"application/json\"")
        appendLine("    payload: '{{ payload }}'")
      }

      if (isLoopbackOnly) {
        Text(
          text = stringResource(R.string.settings_ha_loopback_warning),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.error,
        )
        Spacer(modifier = Modifier.height(8.dp))
      }

      Text(
        text = stringResource(R.string.settings_ha_config_preview, currentIp, currentPort, if (currentToken.isNotBlank()) stringResource(R.string.settings_ha_config_preview_token_suffix) else ""),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      Spacer(modifier = Modifier.height(12.dp))

      Button(
        onClick = {
          copyToClipboard(context, "OlliteRT HA Config", haConfig, formatSuffix = "YAML")
        },
        modifier = Modifier
          .fillMaxWidth()
          .height(48.dp),
        enabled = !isLoopbackOnly,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(containerColor = OlliteRTPrimary),
      ) {
        Icon(
          imageVector = Icons.Outlined.ContentCopy,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = stringResource(R.string.settings_ha_copy_config),
          style = MaterialTheme.typography.labelLarge,
          fontWeight = FontWeight.Bold,
        )
      }
    }
  }
}
