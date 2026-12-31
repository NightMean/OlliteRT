/*
 * Copyright 2025 Google LLC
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

package com.ollitert.llm.server

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import com.ollitert.llm.server.common.ServerLifecycleState
import com.ollitert.llm.server.common.ErrorSuggestions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.common.activeName
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.service.ServerService
import com.ollitert.llm.server.ui.modelmanager.ModelManagerViewModel
import com.ollitert.llm.server.ui.navigation.OlliteRTBottomNavBar
import com.ollitert.llm.server.ui.navigation.OlliteRTNavHost
import com.ollitert.llm.server.ui.navigation.OlliteRTTab
import com.ollitert.llm.server.ui.navigation.OlliteRTTopBar
import com.ollitert.llm.server.ui.navigation.openThermalSettings
import com.ollitert.llm.server.ui.server.ServerViewModel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import androidx.navigation.NavDestination.Companion.hasRoute
import com.ollitert.llm.server.ui.navigation.OlliteRTRoute

/** Root composable for the OlliteRT app. */
@Composable
fun OlliteRTApp(
  modelManagerViewModel: ModelManagerViewModel,
  serverViewModel: ServerViewModel,
  modelUpdateDialogName: String? = null,
  onDismissModelUpdateDialog: () -> Unit = {},
  showModelsRequested: Boolean = false,
  onModelsShown: () -> Unit = {},
  navController: NavHostController = rememberNavController(),
) {
  val backStackEntry by navController.currentBackStackEntryAsState()
  val currentDestination = backStackEntry?.destination

  // Onboarding flag loads asynchronously from DataStore — wait for it before
  // choosing the start destination so first-run users never skip onboarding.
  val onboardingCompleted by modelManagerViewModel.onboardingCompleted.collectAsStateWithLifecycle()
  val startDestination: OlliteRTRoute = if (onboardingCompleted == true) {
    OlliteRTRoute.Models
  } else {
    OlliteRTRoute.GettingStarted
  }

  // Auto-load default model on app launch (if configured and server isn't already running).
  // Reads status snapshot once — no ongoing collection that would recompose the root.
  // Guarded by a ViewModel flag: LaunchedEffect re-runs would restart a server the
  // user deliberately stopped (e.g. after rotation).
  val context = LocalContext.current
  LaunchedEffect(Unit) {
    if (serverViewModel.hasAttemptedLaunchAutoStart) return@LaunchedEffect
    serverViewModel.markLaunchAutoStartAttempted()
    val onboarded = modelManagerViewModel.onboardingCompleted.filterNotNull().first()
    if (onboarded) {
      val defaultModel = ServerPrefs.getDefaultModelName(context)
      if (!defaultModel.isNullOrBlank() && serverViewModel.status.value == ServerStatus.STOPPED) {
        serverViewModel.startServer(modelName = defaultModel, source = ServerService.SOURCE_LAUNCH)
      }
    }
  }

  // Flag still loading from disk — render nothing for the first frames instead of
  // guessing wrong and trapping users in (or skipping past) onboarding.
  if (onboardingCompleted == null) return

  // ── Server error dialog ──────────────────────────────────────────────────
  // Collected here because the dialog must overlay all screens. These flows only
  // emit on status transitions (rare), not per-token, so recomposition cost is minimal.
  val serverStatus by serverViewModel.status.collectAsStateWithLifecycle()
  val isInferring by serverViewModel.isInferring.collectAsStateWithLifecycle()
  val modelLoadPhase by serverViewModel.modelLoadPhase.collectAsStateWithLifecycle()
  val lifecycleState by serverViewModel.lifecycleState.collectAsStateWithLifecycle()
  val activeError = lifecycleState as? ServerLifecycleState.Error
  var showErrorDialog by remember { mutableStateOf(false) }
  var errorDialogMessage by remember { mutableStateOf("") }
  // A dismissal survives recreation during the same uninterrupted error, but
  // recovery clears it so a later identical failure is reported again.
  var dismissedErrorSignature by rememberSaveable { mutableStateOf<String?>(null) }
  val errorDialogDecision = ServerErrorDialogPolicy.reconcile(
    status = lifecycleState.status,
    message = activeError?.message,
    occurrenceId = activeError?.occurrenceId.orEmpty(),
    dismissedSignature = dismissedErrorSignature,
  )

  LaunchedEffect(errorDialogDecision.activeSignature) {
    dismissedErrorSignature = errorDialogDecision.dismissedSignature
    if (errorDialogDecision.shouldShow) {
      errorDialogMessage = activeError?.message.orEmpty()
      showErrorDialog = true
    } else if (errorDialogDecision.activeSignature == null) {
      showErrorDialog = false
    }
  }

  fun dismissErrorDialog() {
    showErrorDialog = false
    dismissedErrorSignature = errorDialogDecision.activeSignature
  }

  if (showErrorDialog) {
    // Match Status-screen error rendering: classify the message and attach the
    // actionable recovery suggestion — this dialog is often the first (and only)
    // surface a "check occasionally" user sees after an unattended failure.
    val errorSuggestion = remember(errorDialogMessage) {
      val kind = ErrorSuggestions.classifyFromString(errorDialogMessage)
      ErrorSuggestions.suggest(kind, context)
    }
    AlertDialog(
      onDismissRequest = { dismissErrorDialog() },
      shape = RoundedCornerShape(32.dp),
      containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
      title = {
        Text(
          text = stringResource(R.string.dialog_server_error_title),
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold,
          color = MaterialTheme.colorScheme.error,
        )
      },
      text = {
        Column {
          Text(
            text = errorDialogMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          if (errorSuggestion != null) {
            Text(
              text = errorSuggestion,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(top = 8.dp),
            )
          }
        }
      },
      dismissButton = {
        TextButton(onClick = {
          dismissErrorDialog()
          navController.navigate(OlliteRTTab.Logs.route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
          }
        }) {
          Text(stringResource(R.string.view_logs))
        }
      },
      confirmButton = {
        Button(
          onClick = { dismissErrorDialog() },
          shape = RoundedCornerShape(50),
          colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
          ),
        ) {
          Text(stringResource(R.string.ok))
        }
      },
    )
  }

  // ── Model Update Dialog ────────────────────────────────────────────────
  // Shown when the user taps a model update notification. Uses the same
  // overlay approach as the server error dialog above.
  if (modelUpdateDialogName != null) {
    val uiState by modelManagerViewModel.uiState.collectAsStateWithLifecycle()
    val model = uiState.models.find { it.name == modelUpdateDialogName }
    val activeModelName by serverViewModel.activeModelName.collectAsStateWithLifecycle()
    val secondaryModel by serverViewModel.secondaryModel.collectAsStateWithLifecycle()

    if (model != null && !model.downloadRefused) {
      val isServerRunningWithModel = secondaryModel.activeName == model.name ||
        (serverStatus == ServerStatus.RUNNING && activeModelName == model.name)
      val displayName = model.displayName.ifEmpty { model.name }

      AlertDialog(
        onDismissRequest = { onDismissModelUpdateDialog() },
        shape = RoundedCornerShape(32.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        title = {
          Text(
            text = stringResource(R.string.model_update_dialog_title, displayName),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
          )
        },
        text = {
          Column {
            if (isServerRunningWithModel) {
              Text(
                text = stringResource(R.string.model_update_dialog_server_running),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp),
              )
            }
            Text(
              text = stringResource(R.string.model_update_dialog_body_empty),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
          }
        },
        confirmButton = {
          Row {
            TextButton(onClick = {
              val latestVersion = model.latestModelFile?.commitHash ?: model.version
              ServerPrefs.addIgnoredModelUpdate(
                context,
                "${model.name}:$latestVersion",
              )
              onDismissModelUpdateDialog()
            }) {
              Text(stringResource(R.string.model_update_dialog_ignore))
            }
            if (!isServerRunningWithModel) {
              TextButton(onClick = { onDismissModelUpdateDialog() }) {
                Text(stringResource(R.string.model_update_dialog_later))
              }
              Button(
                onClick = {
                  if (modelManagerViewModel.downloadModel(model)) onDismissModelUpdateDialog()
                },
                shape = RoundedCornerShape(50),
              ) {
                Text(stringResource(R.string.update))
              }
            } else {
              Button(
                onClick = { onDismissModelUpdateDialog() },
                shape = RoundedCornerShape(50),
              ) {
                Text(stringResource(R.string.ok))
              }
            }
          }
        },
      )
    } else if (uiState.models.isNotEmpty()) {
      AlertDialog(
        onDismissRequest = { onDismissModelUpdateDialog() },
        shape = RoundedCornerShape(32.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        title = {
          Text(
            text = if (model != null) model.displayName.ifEmpty { model.name }
              else stringResource(R.string.model_update_dialog_title, modelUpdateDialogName),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
          )
        },
        text = {
          Text(
            text = stringResource(
              if (model != null) R.string.model_update_http_refused else R.string.model_update_dialog_not_found,
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
        },
        confirmButton = {
          Button(
            onClick = { onDismissModelUpdateDialog() },
            shape = RoundedCornerShape(50),
          ) {
            Text(stringResource(R.string.ok))
          }
        },
      )
    }
  }

  // Top bar trailing content (e.g. save button on Settings, info on Repositories).
  // Reset on destination change so outgoing screen's onDispose doesn't race with incoming screen's setup.
  var topBarTrailingContent: (@Composable () -> Unit)? by remember { mutableStateOf(null) }
  LaunchedEffect(currentDestination) { topBarTrailingContent = null }

  // Determine which screens show the bottom nav and top bar using type-safe routes
  val isModels = currentDestination?.hasRoute<OlliteRTRoute.Models>() == true
  val isStatus = currentDestination?.hasRoute<OlliteRTRoute.Status>() == true
  val isLogs = currentDestination?.hasRoute<OlliteRTRoute.Logs>() == true
  val isGettingStarted = currentDestination?.hasRoute<OlliteRTRoute.GettingStarted>() == true
  val isBenchmark = currentDestination?.hasRoute<OlliteRTRoute.Benchmark>() == true
  val isHuggingFaceExplore = currentDestination?.hasRoute<OlliteRTRoute.HuggingFaceExplore>() == true ||
    currentDestination?.hasRoute<OlliteRTRoute.ModelScopeExplore>() == true

  val showNav = isModels || isStatus || isLogs
  val showTopBar = currentDestination != null && !isGettingStarted && !isBenchmark && !isHuggingFaceExplore

  // Shared tab navigation lambda
  val onTabSelected: (OlliteRTTab) -> Unit = { tab ->
    navController.navigate(tab.route) {
      popUpTo(navController.graph.findStartDestination().id) {
        saveState = true
      }
      launchSingleTop = true
      restoreState = true
    }
  }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.surface,
    topBar = {
      if (showTopBar) {
        val thermal by serverViewModel.thermalState.collectAsStateWithLifecycle()
        OlliteRTTopBar(
          serverStatus = serverStatus,
          thermal = thermal,
          isInferring = isInferring,
          modelLoadPhase = modelLoadPhase,
          onSettingsClick = {
            navController.navigate(OlliteRTRoute.Settings) {
              launchSingleTop = true
            }
          },
          onThermalSettingsClick = { navController.openThermalSettings() },
          onBackClick = if (!showNav) {
            {
              // Dispatch back press so BackHandler in child screens can intercept
              // (e.g. SettingsScreen unsaved changes guard, repo hasChanges guard)
              val dispatcher = navController.context as? androidx.activity.OnBackPressedDispatcherOwner
              dispatcher?.onBackPressedDispatcher?.onBackPressed()
                ?: navController.navigateUp()
            }
          } else {
            null
          },
          trailingContent = if (!showNav) topBarTrailingContent else null,
        )
      }
    },
    bottomBar = {
      if (showNav) {
        // Only collect the storage trigger — not the full uiState — to avoid
        // recomposing the entire bottom bar on every model download progress update.
        val storageTrigger by remember {
          modelManagerViewModel.uiState.map { it.storageUpdateTrigger }
        }.collectAsStateWithLifecycle(initialValue = 0L)
        OlliteRTBottomNavBar(
          currentDestination = currentDestination,
          onTabSelected = onTabSelected,
          storageUpdateTrigger = storageTrigger,
        )
      }
    },
  ) { innerPadding ->
    OlliteRTNavHost(
        navController = navController,
        modelManagerViewModel = modelManagerViewModel,
        serverViewModel = serverViewModel,
        startDestination = startDestination,
        modifier = if (isHuggingFaceExplore) Modifier.padding(innerPadding).consumeWindowInsets(innerPadding)
          else Modifier.padding(innerPadding),
        onSetTopBarTrailingContent = { topBarTrailingContent = it },
        showModelsRequested = showModelsRequested,
        onModelsShown = onModelsShown,
      )
  }
}
