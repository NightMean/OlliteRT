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

package com.ollitert.llm.server.service.routes

import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import com.ollitert.llm.server.service.http.KtorServer
import io.ktor.server.application.call
import io.ktor.server.routing.Routing
import io.ktor.server.routing.post

/**
 * Text and chat inference route definitions (OpenAI completions/chat/responses and Anthropic messages).
 */
internal fun Routing.chatRoutes(server: KtorServer) {
  with(server) {
    post("/generate") {
      if (!requireInferenceRequest(call)) return@post
      withRequestLogging(call, admitModelRequest = true, inferenceRequest = true) { body, captureBody, captureResponse, logId, _, prefs ->
        endpointHandlers.handleGenerate(body, captureBody, captureResponse, logId, prefs)
      }
    }

    post("/v1/completions") {
      if (!requireInferenceRequest(call)) return@post
      withRequestLogging(call, admitModelRequest = true, inferenceRequest = true) { body, captureBody, captureResponse, logId, _, prefs ->
        endpointHandlers.handleCompletions(body, captureBody, captureResponse, logId, prefs)
      }
    }

    post("/v1/chat/completions") {
      if (!requireInferenceRequest(call)) return@post
      withRequestLogging(call, admitModelRequest = true, inferenceRequest = true) { body, captureBody, captureResponse, logId, _, prefs ->
        endpointHandlers.handleChatCompletion(body, captureBody, captureResponse, logId, prefs)
      }
    }

    post("/v1/responses") {
      if (!requireInferenceRequest(call)) return@post
      withRequestLogging(call, admitModelRequest = true, inferenceRequest = true) { body, captureBody, captureResponse, logId, _, prefs ->
        endpointHandlers.handleResponses(body, captureBody, captureResponse, logId, prefs)
      }
    }

    post("/v1/messages") {
      if (!requireInferenceRequest(call, anthropic = true)) return@post
      withRequestLogging(call, admitModelRequest = true, inferenceRequest = true, anthropicRequest = true) { body, captureBody, captureResponse, logId, _, prefs ->
        anthropicEndpointHandlers.handleMessages(body, captureBody, captureResponse, logId, prefs)
      }
    }

    post("/v1/messages/count_tokens") {
      if (!requireInferenceRequest(call, anthropic = true)) return@post
      withRequestLogging(call, inferenceRequest = true, anthropicRequest = true) { body, captureBody, captureResponse, logId, _, prefs ->
        anthropicEndpointHandlers.handleCountTokens(body, captureBody, captureResponse, logId, prefs)
      }
    }
  }
}
