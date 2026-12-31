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

package com.ollitert.llm.server.ui.modelmanager.components

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ollitert.llm.server.ui.modelmanager.RunningModels
import com.ollitert.llm.server.R
import com.ollitert.llm.server.ui.modelmanager.EditModelDefaultsDialog
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.allowlist.DiscoveredModelEntry
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.data.allowlist.isDiscoveredSource
import com.ollitert.llm.server.data.model.EventCategory
import com.ollitert.llm.server.service.ServerService
import com.ollitert.llm.server.data.repository.RequestLogStore
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.ollitert.llm.server.ui.modelmanager.ModelManagerViewModel
import com.ollitert.llm.server.ui.modelmanager.EmbeddingSettingsSheet
import com.ollitert.llm.server.ui.modelmanager.InferenceSettingsSheet
import com.ollitert.llm.server.ui.modelmanager.speech.SpeechToTextSettingsSheet
import com.ollitert.llm.server.ui.modelmanager.speech.TextToSpeechSettingsSheet
import com.ollitert.llm.server.ui.modelmanager.speech.rememberVoicePreviewControls
import com.ollitert.llm.server.ui.modelmanager.checkLocalModelFile
import com.ollitert.llm.server.data.allowlist.ModelFileTarget
import com.ollitert.llm.server.data.allowlist.correctedBy
import com.ollitert.llm.server.data.allowlist.defaults
import com.ollitert.llm.server.data.allowlist.withDefaults
import com.ollitert.llm.server.data.prefs.ConfigKeys
import com.ollitert.llm.server.data.prefs.thinkingBudgetTokens
import java.io.File
import com.ollitert.llm.server.runtime.npu.usesNpu
import com.ollitert.llm.server.service.loadSecondaryModel
import com.ollitert.llm.server.service.updateSecondaryModelConfigValues
import com.ollitert.llm.server.service.queueReloadAfterLoad
import com.ollitert.llm.server.ui.common.rememberNpuSetup
import com.ollitert.llm.server.service.reload

/**
 * Inference settings of one model, including the defaults dialog of imported and discovered models.
 *
 * @param onAdd loads a model next to the main model, to hear its voices
 * @param onSwitch loads a model instead of the main model, to hear its voices
 */
@Composable
internal fun ModelSettings(
  model: Model,
  modelManagerViewModel: ModelManagerViewModel,
  running: RunningModels,
  onAdd: (Model) -> Unit,
  onSwitch: (Model) -> Unit,
  onDismiss: () -> Unit,
) {
  val context = LocalContext.current
  val modelManagerUiState by modelManagerViewModel.uiState.collectAsStateWithLifecycle()
  val isDiscovered = isDiscoveredSource(model.sourceRepositoryId)
  var showEditDefaults by rememberSaveable { mutableStateOf(false) }
  var target by remember(model.name) { mutableStateOf<ModelFileTarget?>(null) }

  // Edit imported model defaults dialog
  if (showEditDefaults && model.imported) {
    var existingInfo by remember { mutableStateOf<com.ollitert.llm.server.proto.ImportedModel?>(null) }
    LaunchedEffect(model.name) {
      target = checkLocalModelFile { File(model.getPath(context)).inputStream() }
      existingInfo = modelManagerViewModel.protoDataStoreRepository.readImportedModels()
        .firstOrNull { it.fileName == model.storageFileName }
    }
    val loadedInfo = existingInfo
    if (loadedInfo != null) {
      val fileName = loadedInfo.fileName
      val fileStem = fileName.substringBeforeLast('.', fileName).ifEmpty { fileName }
      val extension = fileName.removePrefix(fileStem)
      val initialName = loadedInfo.displayName.ifEmpty { fileStem }
      EditModelDefaultsDialog(
        initialName = initialName,
        fileExtension = extension,
        initialDefaults = loadedInfo.defaults.correctedBy(target),
        target = target,
        isCurrentlyActive = running.uses(model),
        onDismiss = { showEditDefaults = false },
        validateName = { name ->
          val newFileName = name + extension
          when {
            newFileName == fileName && name == initialName -> null
            newFileName != fileName && modelManagerUiState.models.any { it.imported && it.storageFileName == newFileName } ->
              R.string.error_model_name_taken_imported
            modelManagerUiState.models.any { !it.imported && (it.name == newFileName || it.name == name) } ->
              R.string.error_model_name_taken_allowlist
            else -> null
          }
        },
        onSave = { name, defaults, onResult ->
          val newFileName = name + extension
          modelManagerViewModel.renameImportedModel(fileName, newFileName, name) { renamed ->
            onResult(if (renamed) null else R.string.error_model_rename_failed)
            if (renamed) {
              val expected = loadedInfo.toBuilder().setFileName(newFileName).setDisplayName(name).build()
              modelManagerViewModel.updateImportedModelDefaults(expected, expected.withDefaults(defaults))
              showEditDefaults = false
              onDismiss()
            }
          }
        },
      )
    }
  }

  if (showEditDefaults && isDiscovered) {
    var entry by remember { mutableStateOf<DiscoveredModelEntry?>(null) }
    LaunchedEffect(model.name) {
      target = checkLocalModelFile { File(model.getPath(context)).inputStream() }
      entry = modelManagerViewModel.readDiscoveredModelDefaults(model)
      if (entry == null) showEditDefaults = false
    }
    val loadedEntry = entry
    if (loadedEntry != null) {
      EditModelDefaultsDialog(
        initialName = loadedEntry.allowed.displayName.orEmpty().ifEmpty { loadedEntry.allowed.name },
        fileExtension = "." + loadedEntry.allowed.modelFile.substringAfterLast('.'),
        initialDefaults = loadedEntry.record.toDefaults().correctedBy(target),
        target = target,
        isCurrentlyActive = running.uses(model),
        onDismiss = { showEditDefaults = false },
        onSave = { name, defaults, onResult ->
          modelManagerViewModel.updateDiscoveredModelDefaults(loadedEntry, name, defaults) { saved ->
            onResult(if (saved) null else R.string.error_model_settings_update_failed)
            if (saved) {
              showEditDefaults = false
              onDismiss()
            }
          }
        },
      )
    }
  }

  val withNpuReady = rememberNpuSetup()
  val withEnoughRam = rememberSettingsRamCheck(model, running, modelManagerViewModel::getModelByName)
  // The server can stop or change its model while the licence is open, so read its state again after that.
  val currentlyRunning by rememberUpdatedState(running)

  // Inference Settings bottom sheet
  val settingsSavedReloadPendingText = stringResource(R.string.toast_settings_saved_reload_pending)
  val settingsSavedReloadingText = stringResource(R.string.toast_settings_saved_reloading)
  val settingsSavedText = stringResource(R.string.toast_settings_saved)
  val settingsResetText = stringResource(R.string.toast_model_settings_reset)
  val configDisplayLabels = model.configs.associate { it.key.id to stringResource(it.key.labelResId) }
  val initialSystemPrompt = modelManagerViewModel.getSystemPrompt(model.prefsKey)
  val onEditDefaults = if (model.imported || isDiscovered) {
    { showEditDefaults = true }
  } else null
  fun apply(newConfigValues: Map<String, Any>, systemPrompt: String, isReset: Boolean) {
    // Treat the model as "active" if it's running, loading, or in error state —
    // in all cases the server has this model loaded (or is loading it) and needs a reload.
    fun isServerActive() = currentlyRunning.isMain(model) && currentlyRunning.status != ServerStatus.STOPPED
    fun isActiveSecond() = currentlyRunning.isSecondary(model)
    // Ask before anything changes. A reload that needs the licence would stop a working server.
    withNpuReady((isServerActive() || isActiveSecond()) && usesNpu(newConfigValues)) {
      val isSecond = isActiveSecond()
      val isServerActiveForModel = isServerActive() || isSecond
      // Persist system prompt for this model
      val oldSystemPrompt = modelManagerViewModel.getSystemPrompt(model.prefsKey)
      modelManagerViewModel.setSystemPrompt(model.prefsKey, systemPrompt)
      val promptsChanged = systemPrompt != oldSystemPrompt

      // Detect changed configs and whether reinitialization is needed.
      // Normalize both sides to the config's target type before comparing,
      // so that e.g. String "4096" vs Int 4096 are not flagged as phantom changes.
      var needReinitialization = false
      val changes = mutableListOf<String>()
      for (config in model.configs) {
        val key = config.key.id
        val oldValue = model.configValues[key]?.let {
          com.ollitert.llm.server.data.prefs.convertValueToTargetType(it, config.valueType)
        }
        val newValue = newConfigValues[key]?.let {
          com.ollitert.llm.server.data.prefs.convertValueToTargetType(it, config.valueType)
        }
        if (oldValue != newValue) {
          changes.add("${configDisplayLabels[config.key.id] ?: config.key.label}: $oldValue → $newValue")
          if (config.needReinitialization) {
            needReinitialization = true
          }
        }
      }
      // The thinking budget is not one of the model's configs, so the loop above does not see it.
      val oldThinkingBudget = model.configValues.thinkingBudgetTokens()
      val newThinkingBudget = newConfigValues.thinkingBudgetTokens()
      val thinkingBudgetChanged = oldThinkingBudget != newThinkingBudget
      if (thinkingBudgetChanged) {
        changes.add("${ConfigKeys.THINKING_BUDGET.label}: ${oldThinkingBudget ?: "unset"} → ${newThinkingBudget ?: "unset"}")
      }
      // System prompt changes are picked up automatically via buildSystemInstruction()
      // which reads from prefs on every resetConversation() call. No model reload needed.
      if (promptsChanged) {
        changes.add("system_prompt: changed")
      }

      val prevConfigValues = model.configValues
      model.configValues = newConfigValues.toMap()
      // Persist inference config so it survives app restarts
      modelManagerViewModel.setInferenceConfig(model.prefsKey, newConfigValues)
      modelManagerViewModel.updateConfigValuesUpdateTrigger()

      // Log config changes and trigger model reload if needed.
      if (changes.isNotEmpty() && isServerActiveForModel) {
        val changesSummary = changes.joinToString(", ")
        val isLoading = currentlyRunning.status == ServerStatus.LOADING
        // Build structured JSON body for the log card.
        // Schema: {"type":"inference_settings","changes":[{"param":"TopK","old":"14","new":"15"},...],
        //          "prompt_diffs":{"system_prompt":{"old":"...","new":"..."},...},
        //          "status":"reloading model"}
        val eventBody = buildJsonObject {
          put("type", "inference_settings")
          put("changes", buildJsonArray {
            for (config in model.configs) {
              val key = config.key.id
              val oldValue = prevConfigValues[key]?.let {
                com.ollitert.llm.server.data.prefs.convertValueToTargetType(it, config.valueType)
              }
              val newValue = newConfigValues[key]?.let {
                com.ollitert.llm.server.data.prefs.convertValueToTargetType(it, config.valueType)
              }
              if (oldValue != newValue) {
                add(buildJsonObject {
                  put("param", config.key.label)
                  put("old", oldValue?.toString() ?: "")
                  put("new", newValue?.toString() ?: "")
                })
              }
            }
            if (thinkingBudgetChanged) {
              add(buildJsonObject {
                put("param", ConfigKeys.THINKING_BUDGET.label)
                put("old", oldThinkingBudget?.toString() ?: "unset")
                put("new", newThinkingBudget?.toString() ?: "unset")
              })
            }
          })
          val promptDiffs = buildJsonObject {
            if (systemPrompt != oldSystemPrompt) {
              put("system_prompt", buildJsonObject {
                put("old", oldSystemPrompt)
                put("new", systemPrompt)
              })
            }
          }
          if (promptDiffs.isNotEmpty()) put("prompt_diffs", promptDiffs)
          val status = when {
            needReinitialization && isLoading -> "reload queued after loading"
            needReinitialization -> "reloading model"
            else -> null
          }
          if (status != null) put("status", status)
        }
        RequestLogStore.addEvent(
          "Inference settings changed: $changesSummary" +
            if (needReinitialization && isLoading) " — reload queued after loading"
            else if (needReinitialization) " — reloading model"
            else "",
          modelName = model.name,
          category = EventCategory.MODEL,
          body = eventBody.toString(),
        )
        if (needReinitialization) {
          val port = modelManagerViewModel.getPort()
          if (isSecond) {
            ServerService.loadSecondaryModel(model.name, model.type)
            Toast.makeText(context, if (isLoading) settingsSavedReloadPendingText else settingsSavedReloadingText, Toast.LENGTH_SHORT).show()
          } else if (isLoading) {
            ServerService.queueReloadAfterLoad(port, model.name, newConfigValues)
            Toast.makeText(context, settingsSavedReloadPendingText, Toast.LENGTH_SHORT).show()
          } else {
            ServerService.reload(context, port, model.name, configValues = newConfigValues)
            Toast.makeText(context, settingsSavedReloadingText, Toast.LENGTH_SHORT).show()
          }
        } else {
          // Push config changes to the running service model without reloading
          if (isSecond) ServerService.updateSecondaryModelConfigValues(model.name, model.type, newConfigValues)
          else ServerService.updateConfigValues(newConfigValues)
          Toast.makeText(context, settingsSavedText, Toast.LENGTH_SHORT).show()
        }
      } else {
        val msg = if (isReset) settingsResetText else settingsSavedText
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
      }

      onDismiss()
    }
  }
  // Only a chat model has a prompt.
  fun applyValues(newConfigValues: Map<String, Any>, isReset: Boolean) = apply(newConfigValues, initialSystemPrompt, isReset)
  when (model.type) {
    ModelType.EMBEDDING -> EmbeddingSettingsSheet(
      model = model,
      onDismiss = onDismiss,
      onApply = { newConfigValues, isReset -> withEnoughRam(newConfigValues) { applyValues(newConfigValues, isReset) } },
      onEditDefaults = onEditDefaults,
    )
    ModelType.SPEECH_TO_TEXT -> SpeechToTextSettingsSheet(model, onDismiss, ::applyValues, onEditDefaults)
    ModelType.TEXT_TO_SPEECH -> TextToSpeechSettingsSheet(
      model = model,
      previewControls = { speed ->
        rememberVoicePreviewControls(model, speed, running, modelManagerViewModel::getModelByName, onAdd, onSwitch)
      },
      onDismiss = onDismiss,
      onApply = ::applyValues,
      onEditDefaults = onEditDefaults,
    )
    ModelType.CHAT -> InferenceSettingsSheet(
      model = model,
      customPromptsEnabled = modelManagerViewModel.isCustomPromptsEnabled(),
      initialSystemPrompt = initialSystemPrompt,
      onDismiss = onDismiss,
      onEditDefaults = onEditDefaults,
      onApply = ::apply,
    )
  }
}
