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
package com.ollitert.llm.server.service

import android.content.Context
import android.content.Intent
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.data.prefs.ClientIpAccessPolicy
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.runtime.ModelClosedException
import com.ollitert.llm.server.runtime.speech.SpeechAudio
import com.ollitert.llm.server.runtime.speech.TextToSpeechInstance
import com.ollitert.llm.server.service.inference.ModelAccess
import com.ollitert.llm.server.service.inference.acquireModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Intent-launching entry points for [ServerService], split out of the companion
 * object to keep the service class focused on lifecycle orchestration.
 * These are extension functions on ServerService.Companion so every existing
 * `ServerService.start(...)`-style call site keeps compiling unchanged.
 */
fun ServerService.Companion.start(context: Context, port: Int = DEFAULT_PORT, modelName: String? = null, source: String? = null): Boolean {
      val intent = Intent(context, ServerService::class.java).apply {
        putExtra(EXTRA_PORT, port)
        if (modelName != null) putExtra(EXTRA_MODEL_NAME, modelName)
        if (source != null) putExtra(EXTRA_START_SOURCE, source)
      }
      return try {
        context.startForegroundService(intent)
        true
      } catch (e: Exception) {
        Log.e(TAG, "Failed to start service", e)
        false
      }
    }

fun ServerService.Companion.stop(context: Context) {
      Log.note(TAG, "Stop requested in the app")
      try {
        context.stopService(Intent(context, ServerService::class.java))
      } catch (e: Exception) {
        Log.w(TAG, "Failed to stop service", e)
      }
    }

fun ServerService.Companion.queueReloadAfterLoad(port: Int, modelName: String, configValues: Map<String, Any>?) {
      pendingReloadAfterLoad.set(ServerService.Companion.PendingReload(port, modelName, configValues))
    }

fun ServerService.Companion.reload(context: Context, port: Int = DEFAULT_PORT, modelName: String? = null, configValues: Map<String, Any>? = null, secondaryModel: Pair<String, ModelType>? = null): Boolean {
      // The request ID is the ownership key. Each delivered intent can consume only
      // its own overrides, even if several reloads are queued before onStartCommand.
      val overrideRequestId =
        configValues?.let { reloadConfigOverrideRegistry.register(modelName, it) }
      val intent = Intent(context, ServerService::class.java).apply {
        action = ACTION_RELOAD
        putExtra(EXTRA_PORT, port)
        if (modelName != null) putExtra(EXTRA_MODEL_NAME, modelName)
        secondaryModel?.let { (name, type) ->
          putExtra(EXTRA_SECONDARY_MODEL_NAME, name)
          putExtra(EXTRA_SECONDARY_MODEL_TYPE, type.name)
        }
        if (overrideRequestId != null) putExtra(EXTRA_CONFIG_OVERRIDE_REQUEST_ID, overrideRequestId)
      }
      return try {
        context.startForegroundService(intent)
        true
      } catch (e: Exception) {
        reloadConfigOverrideRegistry.discard(overrideRequestId)
        Log.e(TAG, "Failed to reload service", e)
        false
      }
    }

/** Loads a model next to the main model, or loads it again. Returns false if no main model runs. */
fun ServerService.Companion.loadSecondaryModel(modelName: String, type: ModelType): Boolean {
      val slot = activeInstance?.secondaryModels?.get(type) ?: return false
      when (ServerMetrics.status.value) {
        ServerStatus.RUNNING -> slot.load(modelName)
        ServerStatus.LOADING -> {
          slot.loadAfterMainModel(modelName)
          // The load of the main model can end between the check and the line above. Then nothing
          // else changes the waiting model.
          when (ServerMetrics.status.value) {
            ServerStatus.RUNNING -> slot.loadWaitingModel()
            ServerStatus.LOADING -> Unit
            ServerStatus.STOPPED, ServerStatus.ERROR -> {
              slot.unload()
              return false
            }
          }
        }
        ServerStatus.STOPPED, ServerStatus.ERROR -> return false
      }
      return true
    }

fun ServerService.Companion.unloadSecondaryModel(type: ModelType) {
      activeInstance?.secondaryModels?.get(type)?.unload()
    }

/** For settings of a secondary model that need no new load. */
fun ServerService.Companion.updateSecondaryModelConfigValues(modelName: String, type: ModelType, configValues: Map<String, Any>) {
      activeInstance?.secondaryModels?.get(type)?.updateConfigValues(modelName, configValues)
    }

/**
 * Speaks for a screen of the app, so without a request in the Logs. Loads the model again if it is idle.
 * Throws an error if the server cannot use the model now.
 */
internal suspend fun ServerService.Companion.speak(
  modelName: String, text: String, voiceId: String, speed: Float, timeoutMs: Long,
): SpeechAudio = withContext(Dispatchers.IO) {
      val service = activeInstance ?: throw ModelClosedException()
      when (val access = acquireModel(service.modelLifecycle, service.secondaryModels, ModelType.TEXT_TO_SPEECH, modelName)) {
        is ModelAccess.Refused -> throw IllegalStateException(access.error.message)
        is ModelAccess.Ready -> access.use {
          val instance = it.model.instance as? TextToSpeechInstance ?: throw ModelClosedException()
          instance.speak(text, voiceId, speed, timeoutMs)
        }
      }
    }

fun ServerService.Companion.resetKeepAliveTimer(context: Context) {
      try {
        context.startService(
          Intent(context, ServerService::class.java).apply { action = ACTION_RESET_KEEP_ALIVE }
        )
      } catch (e: Exception) {
        Log.w(TAG, "Failed to reset keep-alive timer — service may not be running", e)
      }
    }

fun ServerService.Companion.refreshRunningNotification(context: Context) {
      if (ServerMetrics.status.value != ServerStatus.RUNNING) return
      try {
        context.startService(
          Intent(context, ServerService::class.java).apply { action = ACTION_REFRESH_RUNNING_NOTIFICATION }
        )
      } catch (e: Exception) {
        Log.w(TAG, "Failed to refresh running notification", e)
      }
    }

fun ServerService.Companion.updateClientIpAccessPolicy(policy: ClientIpAccessPolicy) {
      activeInstance?.server?.updateClientIpAccessPolicy(policy)
    }
