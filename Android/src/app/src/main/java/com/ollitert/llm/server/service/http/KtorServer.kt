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

package com.ollitert.llm.server.service.http

import com.ollitert.llm.server.data.prefs.isHaIntegrationEnabled
import com.ollitert.llm.server.data.prefs.setThermalLimitedSensorsAllowed
import com.ollitert.llm.server.service.thermal.toJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import com.ollitert.llm.server.service.thermal.ThermalGuard
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.ServerNetworkMonitor
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import android.content.Context
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.data.prefs.ClientIpAccessPolicy
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.prefs.ServerPrefs
import com.ollitert.llm.server.service.routes.audioRoutes
import com.ollitert.llm.server.service.routes.chatRoutes
import com.ollitert.llm.server.service.routes.managementRoutes
import com.ollitert.llm.server.service.routes.modelRoutes
import com.ollitert.llm.server.service.routes.serverControlRoutes
import io.ktor.http.HttpStatusCode
import io.ktor.server.http.content.HttpStatusCodeContent
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.uri
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "OlliteRT.Server"

private const val REOPEN_STOP_TIMEOUT_MS = 500L
private const val ANSWER_FLUSH_MS = 100L

class KtorServer(
  private val port: Int,
  private val bindHost: String,
  initialClientIpAccessPolicy: ClientIpAccessPolicy,
  internal val serviceContext: Context,
  internal val endpointHandlers: EndpointHandlers,
  internal val modelLifecycle: ModelLifecycle,
  internal val json: Json,
  private val nextRequestId: () -> String,
  private val emitDebugStackTrace: (Throwable, String, String?) -> Unit,
  internal val audioTranscriptionHandler: AudioTranscriptionHandler,
  internal val anthropicEndpointHandlers: AnthropicEndpointHandlers,
) {

  private val logIdCounter = AtomicLong(0)
  internal val requestBodyAdmission = RequestBodyAdmission()
  private val controlBodyAdmission = RequestBodyAdmission(MAX_IN_FLIGHT_CONTROL_REQUESTS)
  private val clientIpAccessPolicy = AtomicReference(initialClientIpAccessPolicy)
  private val serverControlHandler = ServerControlHandler(serviceContext, modelLifecycle)

  internal fun nextLogId() = "log-${System.currentTimeMillis()}-${logIdCounter.incrementAndGet()}"

  private val engineLock = Any()
  private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
  private var isStopped = false

  internal val defaultModel: Model? get() = modelLifecycle.defaultModel
  internal val keepAliveUnloadedModelName: String? get() = modelLifecycle.keepAliveUnloadedModelName

  internal val faviconBytes: ByteArray? by lazy {
    try {
      serviceContext.assets.open("favicon.png").use { it.readBytes() }
    } catch (e: Exception) {
      Log.d(TAG, "Failed to load favicon.png from assets", e)
      null
    }
  }

  fun start() = synchronized(engineLock) { startEngine() }

  /**
   * Opens the port again if the system closed the listener. The model stays loaded.
   * Ktor does not report a failed bind to the caller, so the port is checked again directly
   * before the start. Returns true when the port was opened again.
   */
  fun reopenIfClosed(): Boolean = synchronized(engineLock) {
    if (isStopped || !ServerNetworkMonitor.isListenerClosed(bindHost, port)) return false
    engine?.stop(gracePeriodMillis = 0, timeoutMillis = REOPEN_STOP_TIMEOUT_MS)
    engine = null
    if (!ServerNetworkMonitor.isListenerClosed(bindHost, port)) return false
    startEngine()
    true
  }

  private fun startEngine() {
    engine = embeddedServer(CIO, port = port, host = bindHost) {
      configureClientIpAccess(
        policy = clientIpAccessPolicy,
        nextLogId = ::nextLogId,
        modelNameProvider = { defaultModel?.name ?: keepAliveUnloadedModelName },
      )
      configureCors(serviceContext)
      install(ContentNegotiation) { json(json) }
      // Enforce the 50 MB body ceiling at the transport layer across all routes (chat, control,
      // audio) so receiveText() and multipart reads stay bounded even when headers lie.
      install(RequestBodyLimit) {
        bodyLimit { MAX_FILE_SIZE_BYTES }
      }
      install(StatusPages) {
        exception<PayloadTooLargeException> { call, _ ->
          call.refuse(errorForPath(call, httpPayloadTooLarge("Request body exceeds the 50MB limit")))
        }
        status(HttpStatusCode.MethodNotAllowed) { call, _ ->
          withGetLogging(call) { errorForPath(call, httpMethodNotAllowed()) }
        }
        status(HttpStatusCode.Forbidden) { _ ->
          // The refusals of this app have a body and their own line in the log.
          if (content is HttpStatusCodeContent) call.logCorsRefusal()
        }
        status(HttpStatusCode.NotFound) { _ ->
          // A handler that found its route but not the item has already written its answer.
          if (content !is HttpStatusCodeContent) return@status
          val uri = call.request.uri
          val unsupportedMsg = RouteResolver.getUnsupportedEndpointMessage(uri)
          val response = if (unsupportedMsg != null) httpJsonError(404, unsupportedMsg)
          else httpNotFound()
          withGetLogging(call) { errorForPath(call, response) }
        }
      }
      install(HttpRequestLifecycle) {
        cancelCallOnClose = true
      }
      routing {
        managementRoutes(this@KtorServer)
        modelRoutes(this@KtorServer)
        chatRoutes(this@KtorServer)
        audioRoutes(this@KtorServer)
        serverControlRoutes(this@KtorServer)
      }
    }
    engine?.start(wait = false)
  }

  /** Blocks the caller for up to [drainMillis] plus [timeoutMillis], see [RequestBodyAdmission.drain]. */
  fun stop(drainMillis: Long, timeoutMillis: Long) {
    val current = synchronized(engineLock) {
      isStopped = true
      engine.also { engine = null }
    }
    if (current == null) return
    if (!runBlocking { requestBodyAdmission.drain(drainMillis) }) Log.w(TAG, "Stopping with an unfinished request")
    // Ktor writes to the socket in another coroutine, so the last answer needs a moment to leave.
    current.stop(gracePeriodMillis = ANSWER_FLUSH_MS, timeoutMillis = timeoutMillis)
  }

  /** Atomically applies a validated policy without restarting Ktor or unloading the model. */
  fun updateClientIpAccessPolicy(policy: ClientIpAccessPolicy) {
    clientIpAccessPolicy.set(policy)
  }

  // Anthropic SDKs do not accept the OpenAI error format.
  private fun errorForPath(call: ApplicationCall, error: HttpResponse.Json): HttpResponse.Json =
    if (RouteResolver.isAnthropicApiPath(call.request.uri)) toAnthropicError(json, error) else error

  internal suspend fun requireAuth(call: ApplicationCall): Boolean =
    requireAuth(call, serviceContext)

  internal suspend fun requireInferenceRequest(call: ApplicationCall, json: Boolean = true, anthropic: Boolean = false): Boolean =
    requireInferenceRequest(call, serviceContext, json, anthropic)

  internal suspend fun requireServerControl(call: ApplicationCall, requireJson: Boolean = false): Boolean {
    if (!ServerPrefs.isHaIntegrationEnabled(serviceContext)) {
      withGetLogging(call) { httpNotFound() }
      return false
    }
    return requireServerControl(call, serviceContext, requireJson)
  }

  internal fun finalizeLogEntry(
    logId: String,
    startMs: Long,
    response: HttpResponse,
    requestBodySnapshot: String?,
    responseBodySnapshot: String?,
  ) {
    finalizeLogEntry(
      logId = logId,
      startMs = startMs,
      response = response,
      requestBodySnapshot = requestBodySnapshot,
      responseBodySnapshot = responseBodySnapshot,
      defaultModelName = defaultModel?.name,
    )
  }

  internal suspend fun withGetLogging(
    call: ApplicationCall,
    handler: suspend () -> HttpResponse,
  ) {
    withGetLogging(
      call = call,
      serviceContext = serviceContext,
      defaultModel = defaultModel,
      keepAliveUnloadedModelName = keepAliveUnloadedModelName,
      nextLogId = ::nextLogId,
      emitDebugStackTrace = emitDebugStackTrace,
      handler = handler,
    )
  }

  internal suspend fun withRequestLogging(
    call: ApplicationCall,
    admitModelRequest: Boolean = false,
    inferenceRequest: Boolean = false,
    anthropicRequest: Boolean = false,
    handler: suspend (
      body: String,
      captureBody: (String) -> Unit,
      captureResponse: (String) -> Unit,
      logId: String,
      sseExtraHeaders: Map<String, String>,
      prefs: RequestPrefsSnapshot,
    ) -> HttpResponse,
  ) {
    val thermalRefusal = if (inferenceRequest) ThermalGuard.refusal() else null
    if (thermalRefusal != null) {
      val message = "Thermal protection: $thermalRefusal. Retry later."
      val retry = mapOf("Retry-After" to "30")
      val response = if (anthropicRequest) {
        httpAnthropicError(503, "overloaded_error", message).copy(extraHeaders = retry)
      } else httpServiceUnavailable(message).copy(extraHeaders = retry)
      withGetLogging(call) { response }
      return
    }
    val permit = if (inferenceRequest) {
      requestBodyAdmission.tryAcquire()
    } else {
      controlBodyAdmission.acquire(CONTROL_REQUEST_WAIT_MS)
    }
    val admission = permit ?: run {
      val message = "Too many in-flight requests. Retry later."
      val busy = httpServiceUnavailable(message)
      val response = if (anthropicRequest) toAnthropicError(json, busy) else busy
      withGetLogging(call) { response }
      return
    }
    try {
      withRequestLogging(
        call = call,
        serviceContext = serviceContext,
        defaultModel = defaultModel,
        keepAliveUnloadedModelName = keepAliveUnloadedModelName,
        nextLogId = ::nextLogId,
        emitDebugStackTrace = emitDebugStackTrace,
        modelLifecycle = modelLifecycle,
        admitModelRequest = admitModelRequest,
        anthropicRequest = anthropicRequest,
        handler = handler,
      )
    } finally {
      admission.close()
    }
  }

  // ── Server control delegates ──────────────────────────────────────────────

  internal fun handleServerStop(): HttpResponse = serverControlHandler.handleServerStop()

  /** Reports thermal protection; a body may only change whether limited-sensor operation is allowed. */
  internal fun handleServerThermal(body: String?): HttpResponse {
    if (body != null) {
      val allowed = try {
        (Json.parseToJsonElement(body) as? JsonObject)?.get("allow_limited_sensors")
          ?.let { it as? JsonPrimitive }?.takeUnless { it.isString }?.booleanOrNull
      } catch (_: Exception) {
        null
      } ?: return httpBadRequest("expected {\"allow_limited_sensors\": true|false}")
      ServerPrefs.setThermalLimitedSensorsAllowed(serviceContext, allowed)
    }
    val snapshot = ThermalGuard.snapshot() ?: return httpNotFound("thermal_protection_disabled")
    return httpOkJson(snapshot.toJson().toString())
  }

  internal fun handleServerReload(): HttpResponse =
    serverControlHandler.handleServerReload(defaultModel, keepAliveUnloadedModelName)

  internal fun handleServerThinking(body: String): HttpResponse =
    serverControlHandler.handleServerThinking(body, defaultModel, keepAliveUnloadedModelName)

  internal fun handleServerConfig(body: String): HttpResponse =
    serverControlHandler.handleServerConfig(body, defaultModel, keepAliveUnloadedModelName)

  // ── Shared route handlers ─────────────────────────────────────────────────

  internal suspend fun handleServerInfo(call: ApplicationCall) {
    withGetLogging(call) {
      val body = PayloadBuilders.serverInfo(
        defaultModel, keepAliveUnloadedModelName, modelLifecycle.modelCatalogMerger,
      )
      httpOkJson(body)
    }
  }

  internal suspend fun handleModelsList(call: ApplicationCall) {
    if (!requireAuth(call)) return
    withGetLogging(call) {
      // GET /v1/models serves both protocols on one path. Anthropic SDKs always
      // send anthropic-version and reject the OpenAI envelope, so classify on
      // that header; OpenAI clients never send it.
      val body = if (call.request.headers["anthropic-version"] != null) {
        PayloadBuilders.anthropicModelsList(defaultModel, keepAliveUnloadedModelName)
      } else {
        PayloadBuilders.modelsList(defaultModel, keepAliveUnloadedModelName, json)
      }
      httpOkJson(body)
    }
  }

  internal suspend fun handleHealth(call: ApplicationCall) {
    val includeMetrics =
      call.request.queryParameters["metrics"]?.equals("true", ignoreCase = true) == true
    val response = httpOkJson(
      PayloadBuilders.health(defaultModel, keepAliveUnloadedModelName, includeMetrics),
    )
    val prefs = ServerPrefs.captureRequestSnapshot(serviceContext)
    if (prefs.hideHealthLogs) {
      call.respondHttpResponse(response)
    } else {
      withGetLogging(call) { response }
    }
  }
}
