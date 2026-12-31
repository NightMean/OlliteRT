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

import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.type
import com.ollitert.llm.server.service.http.NonChatRequestRunner
import com.ollitert.llm.server.service.inference.ModelAccess
import com.ollitert.llm.server.service.speech.SpeechToTextHandler
import com.ollitert.llm.server.service.speech.TextToSpeechHandler
import com.ollitert.llm.server.service.thermal.ThermalGuard

import android.content.Context
import com.google.ai.edge.litertlm.Contents
import com.ollitert.llm.server.data.prefs.ClientIpAccessPolicy
import com.ollitert.llm.server.service.http.AnthropicEndpointHandlers
import com.ollitert.llm.server.service.http.EmbeddingsHandler
import com.ollitert.llm.server.service.http.EndpointHandlers
import com.ollitert.llm.server.service.http.KtorServer
import com.ollitert.llm.server.service.inference.AudioTranscriptionHandler
import com.ollitert.llm.server.service.inference.InferenceRunner
import com.ollitert.llm.server.service.inference.ModelLifecycle
import kotlinx.serialization.json.Json
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class ServerPipeline(
  val executor: ExecutorService,
  val runner: InferenceRunner,
  val server: KtorServer,
)

/**
 * Factory creating and wiring the HTTP server, inference runner, and protocol endpoint handlers.
 */
object ServerServicePipelineFactory {

  internal fun createPipeline(
    thermalGuard: ThermalGuard,
    context: Context,
    port: Int,
    bindHost: String,
    clientIpAccessPolicy: ClientIpAccessPolicy,
    modelLifecycle: ModelLifecycle,
    json: Json,
    inferenceLock: Any,
    nextRequestId: () -> String,
    logEvent: (String) -> Unit,
    emitDebugStackTrace: (Throwable, String, String?) -> Unit,
    buildSystemInstruction: (String) -> Contents?,
    acquireModel: (type: ModelType, requestedModel: String?) -> ModelAccess,
    currentSpeaker: () -> Model?,
  ): ServerPipeline {
    val executor = Executors.newSingleThreadExecutor()
    val runner = InferenceRunner(
      thermalGuard = thermalGuard,
      context = context,
      executor = executor,
      inferenceLock = inferenceLock,
      logEvent = logEvent,
      emitDebugStackTrace = emitDebugStackTrace,
      buildSystemInstruction = buildSystemInstruction,
    )
    val handlers = EndpointHandlers(
      context = context,
      json = json,
      inferenceRunner = runner,
      modelLifecycle = modelLifecycle,
      logEvent = logEvent,
      nextRequestId = nextRequestId,
    )
    val audioTranscriptionHandler = AudioTranscriptionHandler(
      context = context,
      inferenceRunner = runner,
      modelLifecycle = modelLifecycle,
      logEvent = logEvent,
      nextRequestId = nextRequestId,
    )
    val anthropicEndpointHandlers = AnthropicEndpointHandlers(
      json = json,
      endpointHandlers = handlers,
      nextRequestId = nextRequestId,
    )
    val nonChatRunner = NonChatRequestRunner(
      context = context,
      thermalGuard = thermalGuard,
      acquireModel = acquireModel,
      nextRequestId = nextRequestId,
      logEvent = logEvent,
    )
    val server = KtorServer(
      thermalGuard = thermalGuard,
      port = port,
      bindHost = bindHost,
      initialClientIpAccessPolicy = clientIpAccessPolicy,
      serviceContext = context,
      endpointHandlers = handlers,
      modelLifecycle = modelLifecycle,
      json = json,
      nextRequestId = nextRequestId,
      emitDebugStackTrace = emitDebugStackTrace,
      audioTranscriptionHandler = audioTranscriptionHandler,
      anthropicEndpointHandlers = anthropicEndpointHandlers,
      embeddingsHandler = EmbeddingsHandler(json, nonChatRunner),
      textToSpeechHandler = TextToSpeechHandler(json, nonChatRunner, currentSpeaker),
      speechToTextHandler = SpeechToTextHandler(nonChatRunner),
    )
    return ServerPipeline(executor = executor, runner = runner, server = server)
  }
}
