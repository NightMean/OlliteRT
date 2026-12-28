/*
 * Copyright 2026 Google LLC
 * Modifications Copyright 2025-2026 @NightMean (https://github.com/NightMean)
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

package com.ollitert.llm.server.ui.benchmark

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Accelerator
import com.ollitert.llm.server.data.prefs.BooleanSwitchConfig
import com.ollitert.llm.server.data.prefs.Config
import com.ollitert.llm.server.data.prefs.ConfigKey
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.NumberSliderConfig
import com.ollitert.llm.server.data.prefs.SegmentedButtonConfig
import com.ollitert.llm.server.data.prefs.ValueType
import com.ollitert.llm.server.data.prefs.convertValueToTargetType
import com.ollitert.llm.server.data.model.llmSupportSpeculativeDecoding
import com.ollitert.llm.server.data.prefs.preferredAcceleratorOrder
import com.ollitert.llm.server.ui.common.ConfigEditorsPanel
import com.ollitert.llm.server.ui.common.NumberInputState
import com.ollitert.llm.server.runtime.npu.isNpuLabel
import com.ollitert.llm.server.ui.common.SMALL_BUTTON_CONTENT_PADDING
import com.ollitert.llm.server.ui.common.rememberNpuSetup
import com.ollitert.llm.server.ui.modelmanager.ModelManagerViewModel
import com.ollitert.llm.server.ui.modelmanager.configValuesSaver
import com.ollitert.llm.server.ui.theme.customColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BenchmarkScreen(
  initialModel: Model,
  modelManagerViewModel: ModelManagerViewModel,
  modifier: Modifier = Modifier,
  viewModel: BenchmarkViewModel = hiltViewModel(),
  onBackClicked: () -> Unit,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val enableBackButton = !uiState.running
  var showRunBenchmarkConfirmationDialog by rememberSaveable { mutableStateOf(false) }
  val downloadedLlmModelNames = remember {
    modelManagerViewModel.getAllDownloadedModels().filter { it.isLlm }.map { it.name }
  }
  var selectedModelName by rememberSaveable { mutableStateOf(initialModel.name) }
  var selectedModel by
    remember(selectedModelName) {
      mutableStateOf(modelManagerViewModel.getModelByName(name = selectedModelName)
        ?: initialModel)
    }
  LaunchedEffect(Unit) {
    // After a restart, the selected model can be missing, for example when the imported models are unreadable.
    if (selectedModel.name != selectedModelName) {
      showRunBenchmarkConfirmationDialog = false
      selectedModelName = selectedModel.name
    }
  }
  val filteredResults = remember { mutableStateListOf<BenchmarkResultInfo>() }
  val configs =
    remember(selectedModelName) {
      mutableStateListOf<Config>().apply {
        val sortedAccelerators = selectedModel.accelerators.sortedBy { preferredAcceleratorOrder(it) }
        add(
          SegmentedButtonConfig(
            key = ConfigKeys.ACCELERATOR,
            defaultValue = sortedAccelerators.firstOrNull()?.label ?: Accelerator.CPU.label,
            options = sortedAccelerators.map { it.label },
            allowMultiple = false,
          )
        )
        add(
          NumberSliderConfig(
            key = ConfigKeys.PREFILL_TOKENS,
            sliderMin = 16f,
            sliderMax = selectedModel.llmMaxToken.toFloat(),
            defaultValue = 256f,
            valueType = ValueType.INT,
          )
        )
        add(
          NumberSliderConfig(
            key = ConfigKeys.DECODE_TOKENS,
            sliderMin = 16f,
            sliderMax = 1024f,
            defaultValue = 256f,
            valueType = ValueType.INT,
          )
        )
        add(
          NumberSliderConfig(
            key = ConfigKeys.NUMBER_OF_RUNS,
            sliderMin = 1f,
            sliderMax = 10f,
            defaultValue = 3f,
            valueType = ValueType.INT,
          )
        )
        if (selectedModel.llmSupportSpeculativeDecoding) {
          val specDecConfig = BooleanSwitchConfig(
            key = ConfigKeys.ENABLE_SPECULATIVE_DECODING,
            defaultValue = false,
          )
          if (selectedModel.updatable) {
            specDecConfig.enabled = false
            specDecConfig.subtitle = selectedModel.configs
              .find { it.key == ConfigKeys.ENABLE_SPECULATIVE_DECODING }?.subtitle
          }
          add(specDecConfig)
        }
      }
    }

  val values: SnapshotStateMap<String, Any> =
    rememberSaveable(configs, saver = configValuesSaver) {
      mutableStateMapOf<String, Any>().apply {
        for (config in configs) {
          put(config.key.id, config.defaultValue)
        }
      }
    }

  val context = LocalContext.current
  // The results cover this form, but the form stays below them. A number field that keeps the
  // focus would show the keyboard and its cursor handle over the results.
  val focusManager = LocalFocusManager.current
  val numberInput = remember(values) { NumberInputState() }

  val sumOfPrefillAndDecodeTokens =
    getIntConfigValue(values = values, key = ConfigKeys.PREFILL_TOKENS) +
      getIntConfigValue(values = values, key = ConfigKeys.DECODE_TOKENS)
  val maxToken = selectedModel.llmMaxToken

  // Update filteredResults when selected model is changed.
  LaunchedEffect(selectedModelName, uiState.results) {
    filteredResults.clear()
    filteredResults.addAll(
      uiState.results.filter {
        it.benchmarkResult.llmResult?.basicInfo?.modelName == selectedModelName
      }
    )
  }

  // Prevent accidental back navigation while benchmark is running
  if (uiState.running) {
    androidx.activity.compose.BackHandler { /* consume back press while running */ }
  }

  Box(modifier = Modifier.fillMaxSize()) {
    // Benchmark configs.
    Scaffold(
      topBar = {
        CenterAlignedTopAppBar(
          // Zero out — outer Scaffold already handles system bar insets
          windowInsets = WindowInsets(0, 0, 0, 0),
          // Title icon and label.
          title = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
              Text(
                stringResource(R.string.benchmark_model),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              BenchmarkModelPicker(
                selectedModelName = selectedModelName,
                modelNames = downloadedLlmModelNames,
                titleResId = R.string.select_downloaded_model,
                onSelected = { selectedModelName = it },
              )
            }
          },
          // The back button.
          navigationIcon = {
            IconButton(onClick = onBackClicked, enabled = enableBackButton) {
              Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.cd_navigate_back_icon),
              )
            }
          },
          actions = { Spacer(modifier = Modifier.size(48.dp)) },
        )
      },
      modifier = Modifier.imePadding(),
      // Zero out insets — the outer OlliteRTApp Scaffold already consumes system bar padding.
      // Without this, the navigation bar inset is applied twice, creating a visible gap in landscape.
      contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { innerPadding ->
      Box(
        modifier = Modifier.padding(innerPadding).fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
      ) {
        Column(modifier = Modifier.padding(16.dp).fillMaxSize()) {
          // Config items.
          Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(24.dp),
          ) {
            ConfigEditorsPanel(configs = configs, values = values, numberInput = numberInput)

            // Info text on the limit of the sum of prefill and decode tokens.
            Text(
              stringResource(
                R.string.benchmark_tokens_limit_message,
                sumOfPrefillAndDecodeTokens,
                maxToken,
              ),
              style = MaterialTheme.typography.bodyMedium,
              color =
                if (sumOfPrefillAndDecodeTokens > maxToken)
                  MaterialTheme.customColors.warningTextColor
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }

          // Buttons.
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 8.dp).fillMaxWidth(),
          ) {
            // View results.
            OutlinedButton(
              enabled = filteredResults.isNotEmpty(),
              onClick = {
                focusManager.clearFocus()
                viewModel.setShowResultsViewer(showResultsViewer = true)
              },
              modifier = Modifier.weight(1f),
            ) {
              Icon(Icons.AutoMirrored.Rounded.List, contentDescription = null)
              Spacer(modifier = Modifier.width(4.dp))
              Text(stringResource(R.string.view_results))
            }
            // Run benchmark.
            Button(
              enabled = sumOfPrefillAndDecodeTokens <= maxToken,
              onClick = {
                if (!numberInput.checkRange(context)) return@Button
                focusManager.clearFocus()
                modelManagerViewModel.getModelByName(name = selectedModelName)?.let { model ->
                  showRunBenchmarkConfirmationDialog = true
                }
              },
              modifier = Modifier.weight(1f),
            ) {
              Icon(Icons.Rounded.BarChart, contentDescription = null)
              Spacer(modifier = Modifier.width(4.dp))
              Text(stringResource(R.string.benchmark))
            }
          }
        }
      }
    }

    // Results viewer.
    AnimatedVisibility(
      visible = uiState.showResultsViewer,
      enter = slideInVertically(initialOffsetY = { fullHeight -> fullHeight }) + fadeIn(),
      exit = slideOutVertically(targetOffsetY = { fullHeight -> fullHeight }) + fadeOut(),
    ) {
      BenchmarkResultsViewer(
        initialModelName = selectedModelName,
        uiState = uiState,
        onClose = { viewModel.setShowResultsViewer(showResultsViewer = false) },
        onClearBaseline = { viewModel.clearBaseline() },
        isComparisonHelpSeen = { viewModel.isComparisonHelpSeen() },
        onComparisonHelpSeen = { viewModel.markComparisonHelpSeen() },
        onExpandAll = { viewModel.expandAll() },
        onCollapseAll = { viewModel.collapseAll() },
        onResultExpandedChange = { id, expanded -> viewModel.setExpanded(id = id, expanded = expanded) },
        onBasicInfoExpandedChange = { id, expanded ->
          viewModel.setBasicInfoExpanded(id = id, expanded = expanded)
        },
        onStatsExpandedChange = { id, expanded -> viewModel.setStatsExpanded(id = id, expanded = expanded) },
        onBaselineToggle = { id -> viewModel.setBaseline(id = id) },
        onAggregationChange = { id, aggregation -> viewModel.setAggregation(id = id, aggregation = aggregation) },
        onDeleteBenchmarkResult = { id -> viewModel.deleteBenchmarkResult(id = id) },
      )
    }
  }

  val withNpuReady = rememberNpuSetup()

  // Confirmation dialog for running benchmark.
  if (showRunBenchmarkConfirmationDialog) {
    AlertDialog(
      title = { Text(stringResource(R.string.run_benchmark)) },
      text = { Text(stringResource(R.string.run_benchmark_confirmation_msg)) },
      onDismissRequest = { showRunBenchmarkConfirmationDialog = false },
      dismissButton = {
        OutlinedButton(
          onClick = { showRunBenchmarkConfirmationDialog = false },
          contentPadding = SMALL_BUTTON_CONTENT_PADDING,
        ) {
          Text(stringResource(R.string.cancel))
        }
      },
      confirmButton = {
        Button(
          onClick = {
            val accelerator = getStringConfigValue(values = values, key = ConfigKeys.ACCELERATOR)
            withNpuReady(isNpuLabel(accelerator)) {
              viewModel.runBenchmark(
                model = selectedModel,
                accelerator = accelerator,
                prefillTokens = getIntConfigValue(values = values, key = ConfigKeys.PREFILL_TOKENS),
                decodeTokens = getIntConfigValue(values = values, key = ConfigKeys.DECODE_TOKENS),
                runCount = getIntConfigValue(values = values, key = ConfigKeys.NUMBER_OF_RUNS),
                speculativeDecoding = getBoolConfigValue(values = values, key = ConfigKeys.ENABLE_SPECULATIVE_DECODING),
              )
            }
            showRunBenchmarkConfirmationDialog = false
          },
          contentPadding = SMALL_BUTTON_CONTENT_PADDING,
        ) {
          Text(stringResource(R.string.continue_button_label))
        }
      },
    )
  }

  uiState.errorMessage?.let { errorMsg ->
    AlertDialog(
      title = { Text(stringResource(R.string.benchmark_error_title)) },
      text = { Text(errorMsg) },
      onDismissRequest = { viewModel.dismissError() },
      confirmButton = {
        Button(
          onClick = { viewModel.dismissError() },
          contentPadding = SMALL_BUTTON_CONTENT_PADDING,
        ) {
          Text(stringResource(R.string.ok))
        }
      },
    )
  }

  if (uiState.serverConflictWarning) {
    AlertDialog(
      title = { Text(stringResource(R.string.benchmark_server_conflict_title)) },
      text = { Text(stringResource(R.string.benchmark_server_conflict_body)) },
      onDismissRequest = { viewModel.dismissServerConflictWarning() },
      confirmButton = {
        Button(
          onClick = { viewModel.dismissServerConflictWarning() },
          contentPadding = SMALL_BUTTON_CONTENT_PADDING,
        ) {
          Text(stringResource(R.string.ok))
        }
      },
    )
  }
}

private fun getStringConfigValue(values: Map<String, Any>, key: ConfigKey): String {
  return convertValueToTargetType(value = values.get(key.id) ?: "", valueType = ValueType.STRING)
    as? String ?: ""
}

private fun getIntConfigValue(values: Map<String, Any>, key: ConfigKey): Int {
  return convertValueToTargetType(value = values.get(key.id) ?: 0, valueType = ValueType.INT)
    as? Int ?: 0
}

private fun getBoolConfigValue(values: Map<String, Any>, key: ConfigKey): Boolean {
  return values[key.id] as? Boolean ?: false
}
