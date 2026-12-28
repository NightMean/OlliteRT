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
import com.ollitert.llm.server.service.http.PayloadBuilders
import com.ollitert.llm.server.service.http.httpAnthropicError
import com.ollitert.llm.server.service.http.httpNotFound
import com.ollitert.llm.server.service.http.httpOkJson
import io.ktor.server.application.call
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get

/**
 * Model listing and model detail route definitions.
 */
internal fun Routing.modelRoutes(server: KtorServer) {
  with(server) {
    get("/v1/models") { handleModelsList(call) }
    get("/debug/models") { handleModelsList(call) }

    get("/v1/models/{id...}") {
      if (!requireAuth(call)) return@get
      withGetLogging(call) {
        val modelId = call.pathParameters.getAll("id").orEmpty().joinToString("/")
        // Both protocols share this path, as for the model list.
        val isAnthropic = call.request.headers["anthropic-version"] != null
        val body = if (isAnthropic) {
          PayloadBuilders.anthropicModelDetail(defaultModel, modelId, keepAliveUnloadedModelName)
        } else {
          PayloadBuilders.modelDetail(defaultModel, modelId, json, keepAliveUnloadedModelName)
        }
        when {
          body != null -> httpOkJson(body)
          isAnthropic -> httpAnthropicError(404, "not_found_error", "model: $modelId")
            .copy(loggableError = "model: ${BridgeUtils.safeClientLabel(modelId)}")
          else -> httpNotFound("model_not_found")
        }
      }
    }
  }
}
