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

import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.SPEECH_PATH
import com.ollitert.llm.server.data.model.VOICES_PATH
import com.ollitert.llm.server.service.http.KtorServer
import io.ktor.server.application.call
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/** The endpoints that speak a text. For the other direction, see [audioRoutes]. */
internal fun Routing.speechRoutes(server: KtorServer) {
  with(server) {
    post(SPEECH_PATH) {
      if (!requireInferenceRequest(call)) return@post
      withRequestLogging(call, nonChatType = ModelType.TEXT_TO_SPEECH) { body, captureBody, captureResponse, logId, _, _ ->
        textToSpeechHandler.handle(body, captureBody, captureResponse, logId)
      }
    }
    get(VOICES_PATH) {
      if (!requireAuth(call)) return@get
      withGetLogging(call) { logId -> textToSpeechHandler.listVoices(logId) }
    }
  }
}
