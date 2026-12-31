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

package com.ollitert.llm.server.ui.modelmanager

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.isChat
import com.ollitert.llm.server.diagnostics.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ollitert.llm.server.R
import com.ollitert.llm.server.data.model.Model
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ollitert.llm.server.ui.common.ErrorAlertDialog
import com.ollitert.llm.server.ui.common.SHEET_MAX_WIDTH
import com.ollitert.llm.server.data.allowlist.ModelListError
import com.ollitert.llm.server.ui.common.UrlInputDialog
import com.ollitert.llm.server.ui.common.WarningBanner
import com.ollitert.llm.server.ui.common.openOrExplain
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "OlliteRT.ModelMgrDlg"

internal sealed interface ModelListUrlImportState {
  data object Idle : ModelListUrlImportState
  data object Loading : ModelListUrlImportState
  data object Complete : ModelListUrlImportState
  data class Failed(val error: ModelListError) : ModelListUrlImportState
}

class ModelManagerDialogState internal constructor() {
  var showImportModelSheet by mutableStateOf(false)
  var showImportUrlDialog by mutableStateOf(false)
  var showUnsupportedFileTypeDialog by mutableStateOf(false)
  var showUnsupportedWebModelDialog by mutableStateOf(false)
  internal val selectedLocalModelFileUri = mutableStateOf<Uri?>(null)
  var showImportDialog by mutableStateOf(false)
  var showSwitchModelDialog by mutableStateOf(false)
  var pendingSwitchModel by mutableStateOf<Model?>(null)
}

@Composable
fun rememberModelManagerDialogState(): ModelManagerDialogState {
  return rememberSaveable(saver = importDialogSaver) { ModelManagerDialogState() }
}

/** Keeps an open import dialog when Android recreates the activity, for example for a new font size. */
private val importDialogSaver = listSaver<ModelManagerDialogState, Any?>(
  save = { state ->
    listOf(
      state.selectedLocalModelFileUri.value?.takeIf { state.showImportDialog },
      state.showImportModelSheet,
      state.showImportUrlDialog,
    )
  },
  restore = { (uri, showSheet, showUrlDialog) ->
    ModelManagerDialogState().apply {
      selectedLocalModelFileUri.value = uri as Uri?
      showImportDialog = uri != null
      showImportModelSheet = showSheet as Boolean
      showImportUrlDialog = showUrlDialog as Boolean
    }
  },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelManagerDialogs(
  state: ModelManagerDialogState,
  viewModel: ModelManagerViewModel,
  importedModelNames: Set<String>,
  allowlistModelNames: Set<String>,
  modelNamesKnown: Boolean,
  importedModelsUnreadable: Boolean,
  snackbarHostState: SnackbarHostState,
  running: RunningModels,
  shownName: (String) -> String,
  onSwitchModel: (Model) -> Unit,
  onReplaceSecondaryModel: (Model) -> Unit,
  onExploreHuggingFace: () -> Unit,
  onExploreModelScope: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

  val filePickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.StartActivityForResult()
  ) { result ->
    if (result.resultCode == Activity.RESULT_OK) {
      result.data?.data?.let { uri ->
        val fileName = getFileName(context = context, uri = uri)
        Log.d(TAG, "Selected file: $fileName")
        if (fileName != null && !fileName.endsWith(".litertlm")) {
          state.showUnsupportedFileTypeDialog = true
        } else if (fileName != null && fileName.lowercase().contains("-web")) {
          state.showUnsupportedWebModelDialog = true
        } else {
          state.selectedLocalModelFileUri.value = uri
          state.showImportDialog = true
        }
      } ?: run { Log.d(TAG, "No file selected or URI is null.") }
    } else {
      Log.d(TAG, "File picking cancelled.")
    }
  }

  val importModelListSuccessText = stringResource(R.string.import_model_list_success)
  val modelListPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.StartActivityForResult()
  ) { result ->
    if (result.resultCode == Activity.RESULT_OK) {
      result.data?.data?.let { uri ->
        viewModel.importModelList(uri) { error ->
          if (error != null) {
            Toast.makeText(context, error, Toast.LENGTH_LONG).show()
          } else {
            Toast.makeText(context, importModelListSuccessText, Toast.LENGTH_SHORT).show()
          }
        }
      }
    }
  }

  // Import model bottom sheet
  if (state.showImportModelSheet) {
    ModalBottomSheet(
      onDismissRequest = { state.showImportModelSheet = false },
      sheetState = sheetState,
      sheetMaxWidth = SHEET_MAX_WIDTH,
    ) {
      Text(
        stringResource(R.string.label_import_model),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(vertical = 4.dp, horizontal = 16.dp),
      )
      Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        BottomSheetActionRow(
          iconRes = R.drawable.hugging_face_logo,
          labelRes = R.string.hf_explore_title,
          contentDescriptionRes = R.string.hf_explore_title,
          onClick = {
            state.showImportModelSheet = false
            onExploreHuggingFace()
          },
        )
        BottomSheetActionRow(
          iconRes = R.drawable.modelscope_logo,
          labelRes = R.string.modelscope_explore_title,
          contentDescriptionRes = R.string.modelscope_explore_title,
          onClick = {
            state.showImportModelSheet = false
            onExploreModelScope()
          },
        )
        BottomSheetActionRow(
          icon = Icons.AutoMirrored.Outlined.NoteAdd,
          labelRes = R.string.label_import_from_local_file,
          contentDescriptionRes = R.string.cd_import_model_from_local_file_button,
          onClick = {
            scope.launch {
              delay(200)
              state.showImportModelSheet = false
              val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
              }
              context.openOrExplain(R.string.error_no_file_picker) { filePickerLauncher.launch(intent) }
            }
          },
        )
        BottomSheetActionRow(
          icon = Icons.Outlined.Dns,
          labelRes = R.string.label_import_from_model_list,
          contentDescriptionRes = R.string.cd_import_model_list_button,
          onClick = {
            scope.launch {
              delay(200)
              state.showImportModelSheet = false
              val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
              }
              context.openOrExplain(R.string.error_no_file_picker) { modelListPickerLauncher.launch(intent) }
            }
          },
        )
        BottomSheetActionRow(
          icon = Icons.Outlined.Link,
          labelRes = R.string.label_import_from_url,
          contentDescriptionRes = R.string.cd_import_model_list_url_button,
          onClick = {
            state.showImportModelSheet = false
            state.showImportUrlDialog = true
          },
        )
      }
    }
  }

  // Import model list from URL dialog
  val urlImport by viewModel.modelListUrlImport.collectAsStateWithLifecycle()
  if (urlImport == ModelListUrlImportState.Complete) {
    LaunchedEffect(Unit) {
      state.showImportUrlDialog = false
      Toast.makeText(context, importModelListSuccessText, Toast.LENGTH_SHORT).show()
      viewModel.dismissModelListUrlImport()
    }
  }
  if (state.showImportUrlDialog) {
    ImportModelListUrlDialog(
      isLoading = urlImport == ModelListUrlImportState.Loading,
      error = (urlImport as? ModelListUrlImportState.Failed)?.error,
      onDismiss = {
        if (urlImport != ModelListUrlImportState.Loading) {
          state.showImportUrlDialog = false
          viewModel.dismissModelListUrlImport()
        }
      },
      onImport = viewModel::importModelListFromUrl,
    )
  }

  // Import dialog
  if (state.showImportDialog) {
    state.selectedLocalModelFileUri.value?.let { uri ->
      ModelImportDialog(
        uri = uri,
        onDismiss = { state.showImportDialog = false },
        onDone = { info ->
          state.showImportDialog = false
          viewModel.importLocalModel(uri, info)
        },
        existingImportedModelNames = importedModelNames,
        allowlistModelNames = allowlistModelNames,
        modelNamesKnown = modelNamesKnown,
        importedModelsUnreadable = importedModelsUnreadable,
      )
    }
  }

  val importState by viewModel.localModelImport.collectAsStateWithLifecycle()
  val modelImportedText = stringResource(R.string.toast_model_imported)
  when (importState) {
    LocalModelImportState.Idle -> Unit
    LocalModelImportState.Complete -> LaunchedEffect(Unit) {
      scope.launch { snackbarHostState.showSnackbar(modelImportedText) }
      viewModel.dismissLocalModelImport()
    }
    is LocalModelImportState.Copying, is LocalModelImportState.Failed ->
      ModelImportingDialog(importState, onDismiss = viewModel::dismissLocalModelImport)
  }

  // Alert dialog for unsupported file type
  if (state.showUnsupportedFileTypeDialog) {
    ErrorAlertDialog(
      title = stringResource(R.string.dialog_unsupported_file_type_title),
      text = stringResource(R.string.dialog_unsupported_file_type_body),
      onDismiss = { state.showUnsupportedFileTypeDialog = false },
    )
  }

  // Alert dialog for unsupported web model
  if (state.showUnsupportedWebModelDialog) {
    ErrorAlertDialog(
      title = stringResource(R.string.dialog_unsupported_web_model_title),
      text = stringResource(R.string.dialog_unsupported_web_model_body),
      onDismiss = { state.showUnsupportedWebModelDialog = false },
    )
  }

  // Confirmation dialog when switching models while server is running
  val switchModel = state.pendingSwitchModel
  if (state.showSwitchModelDialog && switchModel != null) {
    val replacedSecond = (modelCardState(switchModel, running) as? ModelCardState.ReplaceSecond)?.stops
    AlertDialog(
      onDismissRequest = {
        state.showSwitchModelDialog = false
        state.pendingSwitchModel = null
      },
      title = { Text(stringResource(R.string.dialog_switch_model_title)) },
      text = {
        val currentName = (replacedSecond ?: running.mainName)?.let(shownName) ?: stringResource(R.string.label_current_model)
        val nextName = switchModel.displayName.ifEmpty { switchModel.name }
        // Format the localized sentence first so the names can be inserted as literal text.
        val currentNameMarker = '\u0001'
        val nextNameMarker = '\u0002'
        val message = stringResource(R.string.dialog_switch_model_body, currentNameMarker, nextNameMarker)
        val codeStyle = SpanStyle(
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.onSurface,
          background = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        Column(
          modifier = Modifier.verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
          Text(buildAnnotatedString {
            for (character in message) {
              when (character) {
                currentNameMarker -> withStyle(codeStyle) { append(currentName) }
                nextNameMarker -> withStyle(codeStyle) { append(nextName) }
                else -> append(character)
              }
            }
          })
          if (replacedSecond == null) {
            if (!switchModel.isChat && running.mainType == ModelType.CHAT) Text(stringResource(R.string.dialog_switch_model_no_chat))
            Text(stringResource(R.string.dialog_switch_model_restart))
          }
          WarningBanner(
            message = stringResource(R.string.dialog_switch_model_memory_warning),
            compact = false,
            title = stringResource(R.string.dialog_switch_model_memory_warning_title),
          )
        }
      },
      confirmButton = {
        Button(onClick = {
          state.showSwitchModelDialog = false
          state.pendingSwitchModel = null
          if (replacedSecond != null) onReplaceSecondaryModel(switchModel) else onSwitchModel(switchModel)
        }) {
          Text(stringResource(R.string.button_switch))
        }
      },
      dismissButton = {
        Button(
          onClick = {
            state.showSwitchModelDialog = false
            state.pendingSwitchModel = null
          },
          colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
          ),
        ) {
          Text(stringResource(R.string.cancel))
        }
      },
    )
  }
}

@Composable
private fun BottomSheetActionRow(
  icon: ImageVector? = null,
  @DrawableRes iconRes: Int? = null,
  @StringRes labelRes: Int,
  @StringRes contentDescriptionRes: Int,
  onClick: () -> Unit,
) {
  val cd = stringResource(contentDescriptionRes)
  Box(
    modifier = Modifier
      .clickable(onClick = onClick)
      .semantics {
        role = Role.Button
        contentDescription = cd
      },
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
    ) {
      if (iconRes != null) {
        Image(painterResource(iconRes), contentDescription = null, modifier = Modifier.size(24.dp))
      } else if (icon != null) {
        Icon(icon, contentDescription = null)
      }
      Text(stringResource(labelRes), modifier = Modifier.clearAndSetSemantics {})
    }
  }
}

private fun getFileName(context: Context, uri: Uri): String? {
  if (uri.scheme == "content") {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
      if (cursor.moveToFirst()) {
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (nameIndex != -1) {
          return cursor.getString(nameIndex)
        }
      }
    }
  } else if (uri.scheme == "file") {
    return uri.lastPathSegment
  }
  return null
}

@Composable
private fun ImportModelListUrlDialog(
  isLoading: Boolean,
  error: ModelListError?,
  onDismiss: () -> Unit,
  onImport: (String) -> Unit,
) {
  UrlInputDialog(
    title = stringResource(R.string.import_model_list_url_title),
    label = stringResource(R.string.import_model_list_url_label),
    confirmText = stringResource(R.string.button_import),
    loadingText = stringResource(R.string.import_model_list_url_loading),
    isLoading = isLoading,
    error = error?.message,
    canRetry = error?.canRetry != false,
    onDismiss = onDismiss,
    onConfirm = onImport,
  )
}
