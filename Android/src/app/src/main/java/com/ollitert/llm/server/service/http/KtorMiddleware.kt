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

import com.ollitert.llm.server.common.ServerMetrics
import com.ollitert.llm.server.common.ServerStatus
import com.ollitert.llm.server.data.model.ModelType
import com.ollitert.llm.server.data.model.TRANSCRIPTIONS_PATH
import com.ollitert.llm.server.data.model.hasOwnModel
import com.ollitert.llm.server.data.model.modelNameAtStart
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import com.ollitert.llm.server.data.prefs.isResolveClientHostnames
import android.content.Context
import android.os.SystemClock
import com.ollitert.llm.server.diagnostics.Log
import com.ollitert.llm.server.diagnostics.describeError
import com.ollitert.llm.server.common.ErrorCategory
import com.ollitert.llm.server.data.prefs.CORS_PREFLIGHT_MAX_AGE_SECONDS
import com.ollitert.llm.server.data.prefs.ClientIpAccessPolicy
import com.ollitert.llm.server.data.model.isEmbeddingRequest
import com.ollitert.llm.server.data.model.LogLevel
import com.ollitert.llm.server.data.model.Model
import com.ollitert.llm.server.data.model.RequestLogEntry
import com.ollitert.llm.server.data.repository.RequestLogStore
import com.ollitert.llm.server.data.prefs.RequestPrefsSnapshot
import com.ollitert.llm.server.data.prefs.ServerPrefs
import io.ktor.http.ContentType
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.parseHeaderValue
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json

private const val TAG = "OlliteRT.Middleware"

internal val INFERENCE_PATHS = setOf(
  "/generate", "/v1/completions", "/v1/chat/completions", "/v1/responses", TRANSCRIPTIONS_PATH,
  "/v1/messages", "/v1/messages/count_tokens",
)

/** Tells the disconnect watcher that the stream ended normally. */
private class StreamFinishedException : kotlinx.coroutines.CancellationException("Stream finished")

/**
 * Converts an [HttpResponse] sealed class into the appropriate Ktor response.
 * This bridges the handler layer (which returns [HttpResponse]) with Ktor's response API.
 */
suspend fun ApplicationCall.respondHttpResponse(resp: HttpResponse) {
  when (resp) {
    is HttpResponse.Json -> {
      for ((key, value) in resp.extraHeaders) {
        response.headers.append(key, value)
      }
      respondText(
        resp.body,
        ContentType.Application.Json.withCharset(Charsets.UTF_8),
        HttpStatusCode.fromValue(resp.statusCode),
      )
    }

    is HttpResponse.Binary -> {
      respondBytes(
        resp.bytes,
        ContentType.parse(resp.contentType),
        HttpStatusCode.fromValue(resp.statusCode),
      )
    }

    is HttpResponse.PlainText -> {
      respondText(
        resp.body,
        ContentType.parse(resp.contentType),
        HttpStatusCode.fromValue(resp.statusCode),
      )
    }

    is HttpResponse.Sse -> {
      respondTextWriter(contentType = ContentType.Text.EventStream) {
        val writer = KtorSseWriterImpl(this@respondTextWriter)
        // Ktor cancels the call when the client disconnects. The writer itself must not be
        // cancelled, because it still has to settle the generation and the log entry.
        val disconnectWatcher = kotlinx.coroutines.CoroutineScope(currentCoroutineContext()).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
          try {
            kotlinx.coroutines.awaitCancellation()
          } catch (e: kotlinx.coroutines.CancellationException) {
            if (e !is StreamFinishedException) writer.clientDisconnected()
            throw e
          }
        }
        try {
          kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { resp.writer(writer) }
        } finally {
          disconnectWatcher.cancel(StreamFinishedException())
        }
      }
    }
  }
}

/**
 * Checks bearer token authorization. Returns `true` if authorized or auth is disabled.
 */
suspend fun requireAuth(call: ApplicationCall, serviceContext: Context): Boolean {
  return requireAuthToken(call, ServerPrefs.getBearerToken(serviceContext))
}

private suspend fun requireAuthToken(call: ApplicationCall, expected: String): Boolean {
  if (expected.isBlank()) return true
  val header = call.request.headers["Authorization"] ?: ""
  if (BridgeUtils.isBearerAuthorized(expected, header)) return true
  val apiKey = call.request.headers["x-api-key"] ?: ""
  if (BridgeUtils.isApiKeyAuthorized(expected, apiKey)) return true
  // /v1/messages* must fail with the Anthropic envelope — Anthropic SDKs reject
  // the OpenAI error shape (see RouteResolver.isAnthropicApiPath).
  call.refuse(
    if (RouteResolver.isAnthropicApiPath(call.request.uri)) {
      httpAnthropicError(401, "authentication_error", "unauthorized")
    } else {
      httpUnauthorized("unauthorized")
    },
  )
  return false
}

/** Many problems come from one client or one version of it. */
internal fun ApplicationCall.logReceived(logId: String) {
  Log.i(TAG, "request_received logId=$logId path=${BridgeUtils.safeClientLabel(request.path())} " +
    "client=\"${clientProgram()}\"" +
    request.headers["anthropic-version"]?.let { " anthropicVersion=${BridgeUtils.safeClientLabel(it)}" }.orEmpty())
}

private fun ApplicationCall.clientProgram() = BridgeUtils.safeClientProgram(request.headers[HttpHeaders.UserAgent])

/** The diagnostic log gets other requests from their entry in the Logs tab when they end, but not these. */
internal suspend fun ApplicationCall.refuse(response: HttpResponse.Json) {
  // What the client can change comes last, because the log finds repetitions by the start.
  Log.w(TAG, "Request refused: ${response.statusCode} ${response.loggableError} for ${BridgeUtils.safeClientLabel(request.local.method.value)} " +
    "${BridgeUtils.safeClientLabel(request.path())} bytes=${request.headers[HttpHeaders.ContentLength]?.toLongOrNull()} client=\"${clientProgram()}\"")
  respondHttpResponse(response)
}

private const val MAX_LOGGED_CORS_HEADERS = 20

/** The CORS plugin of Ktor answers without a reason, and a web app shows its user only a network error. */
internal fun ApplicationCall.logCorsRefusal() {
  val requestedHeaders = request.headers[HttpHeaders.AccessControlRequestHeaders]?.split(',')?.take(MAX_LOGGED_CORS_HEADERS)
  Log.w(TAG, "Request refused: 403 by CORS for ${BridgeUtils.safeClientLabel(request.local.method.value)} " +
    "${BridgeUtils.safeClientLabel(request.path())} origin=${BridgeUtils.safeClientLabel(request.headers[HttpHeaders.Origin])} " +
    "requestedMethod=${BridgeUtils.safeClientLabel(request.headers[HttpHeaders.AccessControlRequestMethod])} client=\"${clientProgram()}\" " +
    "requestedHeaders=${requestedHeaders?.joinToString(",") { BridgeUtils.safeClientLabel(it.trim()) }}")
}

internal fun isJsonContentType(values: List<String>): Boolean {
  if (values.size != 1) return false
  if (parseHeaderValue(values.single()).size != 1) return false
  val contentType = try {
    ContentType.parse(values.single())
  } catch (_: BadContentTypeFormatException) {
    return false
  }
  return contentType.contentType.equals("application", ignoreCase = true) &&
    contentType.contentSubtype.equals("json", ignoreCase = true)
}

internal suspend fun requireServerControlJson(call: ApplicationCall): Boolean {
  // Even bodyless control actions need a non-safelisted content type so browsers preflight them.
  if (isJsonContentType(call.request.headers.getAll(HttpHeaders.ContentType) ?: emptyList())) return true
  call.refuse(httpJsonError(415, "Content-Type must be application/json"))
  return false
}

internal suspend fun requireServerControl(
  call: ApplicationCall,
  serviceContext: Context,
  requireJson: Boolean,
): Boolean {
  // One token snapshot determines both authentication and anonymous-origin handling.
  val expected = ServerPrefs.getBearerToken(serviceContext)
  val origins = if (expected.isBlank()) ServerPrefs.getCorsAllowedOrigins(serviceContext) else ""
  return requireServerControlForSettings(call, expected, origins, requireJson)
}

internal suspend fun requireServerControlForSettings(
  call: ApplicationCall,
  expected: String,
  allowedOrigins: String,
  requireJson: Boolean,
): Boolean {
  if (!requireInferenceRequestForSettings(call, expected, allowedOrigins, requireJson = false, anthropic = false)) {
    return false
  }
  return !requireJson || requireServerControlJson(call)
}

internal suspend fun requireInferenceRequest(
  call: ApplicationCall,
  serviceContext: Context,
  requireJson: Boolean,
  anthropic: Boolean = false,
): Boolean {
  // One token snapshot determines both authentication and anonymous-origin handling.
  val expected = ServerPrefs.getBearerToken(serviceContext)
  val origins = if (expected.isBlank()) ServerPrefs.getCorsAllowedOrigins(serviceContext) else ""
  return requireInferenceRequestForSettings(call, expected, origins, requireJson, anthropic)
}

internal suspend fun requireInferenceRequestForSettings(
  call: ApplicationCall,
  expected: String,
  allowedOrigins: String,
  requireJson: Boolean,
  anthropic: Boolean,
): Boolean {
  if (!requireAuthToken(call, expected)) return false
  if (expected.isBlank()) {
    val local = call.request.local
    val requestOrigin = if (isTrustedLocalHost(local.serverHost)) {
      try {
        java.net.URI(local.scheme, null, local.serverHost, local.serverPort, null, null, null).toString()
      } catch (_: java.net.URISyntaxException) { "" }
    } else {
      ""
    }
    if (!isAllowedAnonymousInferenceOrigin(
        call.request.headers.getAll(HttpHeaders.Origin) ?: emptyList(),
        call.request.headers.getAll("Sec-Fetch-Site") ?: emptyList(),
        requestOrigin,
        allowedOrigins,
      )) {
      val message = "Browser origin is not trusted; enable bearer authentication or configure a trusted CORS origin"
      call.refuse(if (anthropic) httpAnthropicError(403, "permission_error", message) else httpJsonError(403, message))
      return false
    }
  }
  if (requireJson && !isJsonContentType(call.request.headers.getAll(HttpHeaders.ContentType) ?: emptyList())) {
    val message = "Content-Type must be application/json"
    call.refuse(if (anthropic) httpAnthropicError(415, "invalid_request_error", message) else httpJsonError(415, message))
    return false
  }
  return true
}

/**
 * Rejects blocked peers before routing, authentication, body reads, or inference admission.
 */
fun Application.configureClientIpAccess(
  policy: AtomicReference<ClientIpAccessPolicy>,
  nextLogId: () -> String,
  modelNameProvider: () -> String?,
) {
  intercept(ApplicationCallPipeline.Plugins) {
    val applicationCall = context
    val remoteAddress = applicationCall.request.local.remoteAddress
    if (policy.get().allows(remoteAddress)) return@intercept

    val logId = nextLogId()
    // /v1/messages* must fail with the Anthropic envelope — Anthropic SDKs reject
    // the OpenAI error shape (see RouteResolver.isAnthropicApiPath).
    val response = if (RouteResolver.isAnthropicApiPath(applicationCall.request.uri)) {
      httpAnthropicError(403, "permission_error", "client_ip_not_allowed")
    } else {
      httpJsonError(403, "client_ip_not_allowed")
    }
    RequestLogStore.add(
      RequestLogEntry(
        id = logId,
        method = applicationCall.request.local.method.value,
        path = applicationCall.request.uri,
        responseBody = response.body,
        statusCode = response.statusCode,
        modelName = modelNameAtStart(applicationCall.request.uri, modelNameProvider()),
        clientIp = remoteAddress,
        level = LogLevel.WARNING,
      ),
    )
    applicationCall.response.headers.append("x-request-id", logId)
    applicationCall.refuse(response)
    finish()
  }
}

/**
 * Configures the Ktor CORS plugin based on the user's SharedPreferences setting.
 */
fun Application.configureCors(serviceContext: Context) {
  val allowedOrigins = ServerPrefs.getCorsAllowedOrigins(serviceContext).trim()
  if (allowedOrigins.isEmpty()) return

  install(CORS) {
    allowMethod(HttpMethod.Get)
    allowMethod(HttpMethod.Post)
    allowMethod(HttpMethod.Options)
    allowHeader(HttpHeaders.ContentType)
    allowHeader(HttpHeaders.Authorization)
    allowHeader("User-Agent")
    allowHeader("Accept")
    allowHeader("X-Requested-With")
    // The OpenAI and Anthropic SDKs send these from a browser. Without them the preflight fails.
    allowHeader("x-api-key")
    allowHeader("anthropic-version")
    allowHeader("anthropic-beta")
    allowHeader("anthropic-dangerous-direct-browser-access")
    allowHeadersPrefixed("x-stainless-")
    allowHeadersPrefixed("openai-")
    exposeHeader(HttpHeaders.RetryAfter)
    exposeHeader("x-request-id")
    exposeHeader("x-should-retry")
    maxAgeInSeconds = CORS_PREFLIGHT_MAX_AGE_SECONDS

    if (allowedOrigins == "*") {
      anyHost()
    } else {
      val origins = allowedOrigins.split(",").map { it.trim() }.filter { it.isNotEmpty() }
      for (origin in origins) {
        try {
          val url = Url(origin)
          val hostWithPort = if (url.port != url.protocol.defaultPort) {
            "${url.host}:${url.port}"
          } else {
            url.host
          }
          allowHost(hostWithPort, schemes = listOf(url.protocol.name))
        } catch (e: Exception) {
          Log.w(TAG, "CORS: failed to parse an allowed origin, using raw host fallback: ${e.javaClass.simpleName}")
          allowHost(origin.removePrefix("http://").removePrefix("https://"))
        }
      }
    }
  }
}

/**
 * Lightweight logging wrapper for GET routes.
 */
suspend fun withGetLogging(
  call: ApplicationCall,
  serviceContext: Context,
  defaultModel: Model?,
  keepAliveUnloadedModelName: String?,
  nextLogId: () -> String,
  emitDebugStackTrace: (Throwable, String, String?) -> Unit,
  handler: suspend (logId: String) -> HttpResponse,
) {
  withGetLoggingForSettings(
    call = call,
    resolveClientHostnames = ServerPrefs.isResolveClientHostnames(serviceContext),
    defaultModel = defaultModel,
    keepAliveUnloadedModelName = keepAliveUnloadedModelName,
    nextLogId = nextLogId,
    emitDebugStackTrace = emitDebugStackTrace,
    handler = handler,
  )
}

internal suspend fun withGetLoggingForSettings(
  call: ApplicationCall,
  resolveClientHostnames: Boolean,
  defaultModel: Model?,
  keepAliveUnloadedModelName: String?,
  nextLogId: () -> String,
  emitDebugStackTrace: (Throwable, String, String?) -> Unit,
  handler: suspend (logId: String) -> HttpResponse,
) {
  val startMs = SystemClock.elapsedRealtime()
  val logId = nextLogId()
  RequestLogStore.add(
    RequestLogEntry(
      id = logId,
      method = call.request.local.method.value,
      path = call.request.uri,
      modelName = modelNameAtStart(call.request.uri, defaultModel?.name ?: keepAliveUnloadedModelName),
      clientIp = call.clientIp(resolveClientHostnames),
      isPending = true,
    ),
  )

  // Only for a request that fails, because dashboards call these routes every few seconds.
  val response = try {
    handler(logId)
  } catch (e: kotlinx.coroutines.CancellationException) {
    call.logReceived(logId)
    RequestLogStore.unregisterCancellation(logId)
    RequestLogStore.update(logId) {
      it.copy(isPending = false, isCancelled = true, statusCode = 499, latencyMs = SystemClock.elapsedRealtime() - startMs)
    }
    throw e
  } catch (e: Exception) {
    ServerMetrics.incrementErrorCount(ErrorCategory.SYSTEM)
    emitDebugStackTrace(e, "ktor_get_catch_all", null)
    httpInternalError("internal_error")
  } catch (e: Error) {
    call.logReceived(logId)
    RequestLogStore.unregisterCancellation(logId)
    RequestLogStore.update(logId) {
      it.copy(isPending = false, statusCode = 500, loggableError = describeError(e), level = LogLevel.ERROR, latencyMs = SystemClock.elapsedRealtime() - startMs)
    }
    throw e
  }
  if (response.statusCode >= 400) call.logReceived(logId)

  val responseBodySnapshot = when (response) {
    is HttpResponse.Json -> response.body
    is HttpResponse.PlainText -> response.body
    is HttpResponse.Binary -> "[binary ${response.bytes.size} bytes]"
    is HttpResponse.Sse -> null
  }
  finalizeLogEntry(logId, startMs, response, requestBodySnapshot = null, responseBodySnapshot = responseBodySnapshot, defaultModelName = defaultModel?.name)
  call.response.headers.append("x-request-id", logId)
  call.respondHttpResponse(response)
}

internal sealed class RequestBodyHeaderValidation {
  data class Valid(val contentLength: Long?) : RequestBodyHeaderValidation()
  data class Invalid(
    val statusCode: Int,
    val message: String,
    val logSnapshot: String,
  ) : RequestBodyHeaderValidation()
}

/**
 * Validates `Content-Length` and `Transfer-Encoding` headers before reading a request body.
 * Rejects duplicate `Content-Length` headers, non-numeric or negative values, and lengths above
 * [maxBodyBytes]. When [allowTransferEncoding] is `false`, rejects any `Transfer-Encoding` header
 * even when `Content-Length` is also present. When `true` (multipart uploads), allows
 * `Transfer-Encoding` alone while rejecting conflicting `Content-Length` + `Transfer-Encoding`.
 */
internal fun validateRequestBodyHeaders(
  contentLengthHeaders: List<String>,
  transferEncodingHeaders: List<String>,
  maxBodyBytes: Long = MAX_FILE_SIZE_BYTES,
  allowTransferEncoding: Boolean = false,
): RequestBodyHeaderValidation {
  if (transferEncodingHeaders.isNotEmpty()) {
    if (!allowTransferEncoding) {
      return RequestBodyHeaderValidation.Invalid(
        statusCode = 413,
        message = "Request must declare Content-Length. Chunked transfer-encoding is not supported by this server.",
        logSnapshot = "[Transfer-Encoding not supported]",
      )
    }
    if (contentLengthHeaders.isNotEmpty()) {
      return RequestBodyHeaderValidation.Invalid(
        statusCode = 400,
        message = "Conflicting Content-Length and Transfer-Encoding headers are not allowed",
        logSnapshot = "[Conflicting Content-Length and Transfer-Encoding]",
      )
    }
    return RequestBodyHeaderValidation.Valid(contentLength = null)
  }
  if (contentLengthHeaders.isEmpty()) {
    return RequestBodyHeaderValidation.Valid(contentLength = null)
  }
  if (contentLengthHeaders.size > 1) {
    return RequestBodyHeaderValidation.Invalid(
      statusCode = 400,
      message = "Duplicate Content-Length headers are not allowed",
      logSnapshot = "[Duplicate Content-Length headers]",
    )
  }
  val raw = contentLengthHeaders.single().trim()
  if (raw.isEmpty() || raw.any { it !in '0'..'9' }) {
    return RequestBodyHeaderValidation.Invalid(
      statusCode = 400,
      message = "Invalid Content-Length header",
      logSnapshot = "[Invalid Content-Length: $raw]",
    )
  }
  val contentLength = raw.toLongOrNull() ?: return RequestBodyHeaderValidation.Invalid(
    statusCode = 413,
    message = "Request body too large. Maximum: ${maxBodyBytes / 1_000_000}MB.",
    logSnapshot = "[Content-Length overflow: $raw]",
  )
  if (contentLength > maxBodyBytes) {
    return RequestBodyHeaderValidation.Invalid(
      statusCode = 413,
      message = "Request body too large (${contentLength / 1_000_000}MB). Maximum: ${maxBodyBytes / 1_000_000}MB.",
      logSnapshot = "[Content-Length exceeded: $contentLength]",
    )
  }
  return RequestBodyHeaderValidation.Valid(contentLength = contentLength)
}

/**
 * Wraps a POST route handler with request logging, OOM protection, and keep-alive resetting.
 */
suspend fun withRequestLogging(
  call: ApplicationCall,
  serviceContext: Context,
  defaultModel: Model?,
  keepAliveUnloadedModelName: String?,
  nextLogId: () -> String,
  emitDebugStackTrace: (Throwable, String, String?) -> Unit,
  modelLifecycle: ModelLifecycle,
  admitModelRequest: Boolean = false,
  anthropicRequest: Boolean = false,
  nonChatType: ModelType? = null,
  handler: suspend (
    body: String,
    captureBody: (String) -> Unit,
    captureResponse: (String) -> Unit,
    logId: String,
    sseExtraHeaders: Map<String, String>,
    prefs: RequestPrefsSnapshot,
  ) -> HttpResponse,
) {
  var admission: ModelLifecycle.RequestAdmission? = null
  try {
    withRequestLoggingBody(
      call = call,
      serviceContext = serviceContext,
      defaultModel = defaultModel,
      keepAliveUnloadedModelName = keepAliveUnloadedModelName,
      nextLogId = nextLogId,
      emitDebugStackTrace = emitDebugStackTrace,
      modelLifecycle = modelLifecycle,
      admitModelRequest = admitModelRequest,
      anthropicRequest = anthropicRequest,
      nonChatType = nonChatType,
      handler = handler,
    ) {
      if (!admitModelRequest) {
        true
      } else {
        admission = modelLifecycle.tryAcquireRequestAdmission()
        admission != null
      }
    }
  } finally {
    admission?.close()
  }
}

private suspend fun withRequestLoggingBody(
  call: ApplicationCall,
  serviceContext: Context,
  defaultModel: Model?,
  keepAliveUnloadedModelName: String?,
  nextLogId: () -> String,
  emitDebugStackTrace: (Throwable, String, String?) -> Unit,
  modelLifecycle: ModelLifecycle,
  admitModelRequest: Boolean,
  anthropicRequest: Boolean,
  nonChatType: ModelType?,
  handler: suspend (
    body: String,
    captureBody: (String) -> Unit,
    captureResponse: (String) -> Unit,
    logId: String,
    sseExtraHeaders: Map<String, String>,
    prefs: RequestPrefsSnapshot,
  ) -> HttpResponse,
  beforeHandler: () -> Boolean,
) {
  val prefs = ServerPrefs.captureRequestSnapshot(serviceContext)
  val startMs = SystemClock.elapsedRealtime()
  val method = call.request.local.method.value
  val path = call.request.uri
  val clientIp = call.clientIp(prefs.resolveClientHostnames)

  val logId = nextLogId()
  RequestLogStore.add(
    RequestLogEntry(
      id = logId,
      method = method,
      path = path,
      modelName = modelNameAtStart(path, defaultModel?.name ?: keepAliveUnloadedModelName),
      clientIp = clientIp,
      isPending = true,
    ),
  )

  call.logReceived(logId)

  val sseExtraHeaders = mapOf("x-request-id" to logId)
  var requestBodySnapshot: String? = null
  var responseBodySnapshot: String? = null

  // Anthropic SDKs do not accept the OpenAI error format.
  fun errorInClientFormat(error: HttpResponse.Json) =
    if (anthropicRequest) toAnthropicError(Json, error) else error

  val response: HttpResponse = try {
    val headerValidation = validateRequestBodyHeaders(
      contentLengthHeaders = call.request.headers.getAll(HttpHeaders.ContentLength) ?: emptyList(),
      transferEncodingHeaders = call.request.headers.getAll(HttpHeaders.TransferEncoding) ?: emptyList(),
    )
    val contentLength = when (headerValidation) {
      is RequestBodyHeaderValidation.Valid -> headerValidation.contentLength
      is RequestBodyHeaderValidation.Invalid -> {
        val rejectedResponse = errorInClientFormat(
          if (headerValidation.statusCode == 413) {
            httpPayloadTooLarge(headerValidation.message)
          } else {
            httpJsonError(headerValidation.statusCode, headerValidation.message)
          },
        )
        requestBodySnapshot = headerValidation.logSnapshot
        finalizeLogEntry(logId, startMs, rejectedResponse, requestBodySnapshot, responseBodySnapshot, defaultModel?.name)
        call.response.headers.append("x-request-id", logId)
        call.respondHttpResponse(rejectedResponse)
        return
      }
    }

    // Neither header means that there is no body, as in a POST to /v1/server/stop without data.
    val body = if (contentLength == null) "" else try {
      withTimeoutOrNull(REQUEST_BODY_READ_TIMEOUT_MS) { withContext(Dispatchers.IO) { call.receiveText() } }
        ?: run {
          val message = "Request body took too long to receive"
          val response = errorInClientFormat(httpJsonError(408, message))
          finalizeLogEntry(logId, startMs, response, "[Request body read timed out]", response.body, defaultModel?.name)
          call.response.headers.append("x-request-id", logId)
          call.respondHttpResponse(response)
          return
        }
    } catch (_: PayloadTooLargeException) {
      val tooLargeResponse = errorInClientFormat(
        httpPayloadTooLarge("Request body exceeds the ${MAX_FILE_SIZE_BYTES / 1_000_000}MB limit"),
      )
      requestBodySnapshot = "[Request body exceeded size limit]"
      finalizeLogEntry(logId, startMs, tooLargeResponse, requestBodySnapshot, responseBodySnapshot, defaultModel?.name)
      call.response.headers.append("x-request-id", logId)
      call.respondHttpResponse(tooLargeResponse)
      return
    } catch (_: OutOfMemoryError) {
      System.gc()
      Log.w(TAG, "receiveText() OOM — returning HTTP 413 to client")
      ServerMetrics.incrementErrorCount(ErrorCategory.NETWORK)
      val oomResponse = errorInClientFormat(
        httpPayloadTooLarge("Request body too large — server ran out of memory parsing the request"),
      )
      requestBodySnapshot = "[OOM during body read]"
      finalizeLogEntry(logId, startMs, oomResponse, requestBodySnapshot, responseBodySnapshot, defaultModel?.name)
      call.response.headers.append("x-request-id", logId)
      call.respondHttpResponse(oomResponse)
      return
    }

    val compactImages = prefs.compactImageData
    val captureBody = { rawBody: String ->
      val stored = if (compactImages) BridgeUtils.compactBase64DataUris(rawBody) else rawBody
      val originalSize = if (compactImages && stored.length != rawBody.length) rawBody.length else 0
      requestBodySnapshot = stored
      RequestLogStore.update(logId) {
        it.copy(requestBody = stored, originalRequestBodySize = originalSize)
      }
    }
    val captureResponse = { resp: String -> responseBodySnapshot = resp }

    // Control and token-count requests do not use the model, so they work also while it is busy.
    if (admitModelRequest && prefs.rejectWhenBusy && ServerMetrics.isInferring.value) {
      val busyResponse = errorInClientFormat(
        httpServiceUnavailable(
          "Server is busy processing another request. Disable \"Reject Requests When Busy\" in settings to queue instead.",
        ),
      )
      // Apply the same image-compaction as captureBody — the raw body can hold
      // multi-MB base64 payloads that must not sit in the log ring verbatim.
      requestBodySnapshot = if (prefs.compactImageData) BridgeUtils.compactBase64DataUris(body) else body
      finalizeLogEntry(logId, startMs, busyResponse, requestBodySnapshot, responseBodySnapshot, defaultModel?.name)
      call.response.headers.append("x-request-id", logId)
      call.respondHttpResponse(busyResponse)
      return
    }

    if (!beforeHandler()) {
      val recoveryResponse = errorInClientFormat(httpServiceUnavailable(MODEL_RECOVERY_IN_PROGRESS_MESSAGE))
      requestBodySnapshot = "[Request rejected during model OOM recovery]"
      finalizeLogEntry(
        logId,
        startMs,
        recoveryResponse,
        requestBodySnapshot,
        recoveryResponse.body,
        defaultModel?.name,
      )
      call.response.headers.append("x-request-id", logId)
      call.respondHttpResponse(recoveryResponse)
      return
    }
    handler(body, captureBody, captureResponse, logId, sseExtraHeaders, prefs)
  } catch (_: kotlinx.coroutines.CancellationException) {
    RequestLogStore.unregisterCancellation(logId)
    RequestLogStore.update(logId) {
      it.copy(requestBody = requestBodySnapshot ?: it.requestBody, isPending = false, isCancelled = true, statusCode = 499, latencyMs = SystemClock.elapsedRealtime() - startMs)
    }
    throw kotlinx.coroutines.CancellationException("Client disconnected")
  } catch (t: Throwable) {
    // Before the unload, so that the log shows the memory at the time of the failure.
    emitDebugStackTrace(t, "ktor_serve_catch_all", null)
    // Vectors and audio fill only the memory of the app, which an unload does not free.
    if (t is OutOfMemoryError && nonChatType == null) {
      // Route through ModelLifecycle: the previous direct `defaultModel = null`
      // write from this coroutine bypassed keepAliveLock and could close the
      // engine underneath a concurrently inferring request.
      val isRecoverable = modelLifecycle.emergencyUnloadOnOom()
      // During a load, the load itself reports the result.
      if (!isRecoverable && ServerMetrics.status.value != ServerStatus.LOADING) {
        ServerMetrics.onServerError(t.message ?: "Out of memory", loggableMessage = describeError(t))
      }
    }
    val errorCategory = if (t is OutOfMemoryError) ErrorCategory.INFERENCE else ErrorCategory.SYSTEM
    ServerMetrics.incrementErrorCount(errorCategory)
    responseBodySnapshot = t.message
    val errorMsg = if (t is OutOfMemoryError) "out_of_memory" else "internal_error"
    // The app's own memory was full, which a large request causes. Most model memory is outside of it.
    val suggestion = when {
      t !is OutOfMemoryError -> null
      nonChatType != null -> "${shorterRequestHint(nonChatType)}."
      else -> "Send a smaller image or audio file, or a shorter prompt. If it still fails, try a smaller model."
    }
    errorInClientFormat(httpInternalError(errorMsg, suggestion))
  }

  finalizeLogEntry(logId, startMs, response, requestBodySnapshot, responseBodySnapshot, defaultModel?.name)

  call.response.headers.append("x-request-id", logId)
  if (response is HttpResponse.Sse) {
    respondSseOrCancelLogEntry(call, response, logId, startMs)
  } else {
    call.respondHttpResponse(response)
  }

  // The other handlers know which model they used.
  if (response.statusCode in 200..299 && nonChatType == null) {
    modelLifecycle.resetKeepAliveTimer()
  }
}

/**
 * The stream writer completes its own log entry. When the client leaves before the writer
 * starts, for example during a model reload, the entry must be completed here.
 */
private suspend fun respondSseOrCancelLogEntry(
  call: ApplicationCall,
  response: HttpResponse.Sse,
  logId: String,
  startMs: Long,
) {
  var writerStarted = false
  try {
    call.respondHttpResponse(
      response.copy(writer = { writer ->
        writerStarted = true
        try {
          response.writer(writer)
        } catch (t: Throwable) {
          // Without memory, the writer can fail before it completes the entry.
          RequestLogStore.update(logId) {
            if (!it.isPending) it else it.copy(
              isPending = false, loggableError = describeError(t), level = LogLevel.ERROR, latencyMs = SystemClock.elapsedRealtime() - startMs,
            )
          }
          throw t
        }
      }),
    )
  } finally {
    // Also for a writer that never started an inference, as for an empty prompt.
    RequestLogStore.unregisterCancellation(logId)
    if (!writerStarted) {
      RequestLogStore.update(logId) {
        it.copy(isPending = false, isCancelled = true, statusCode = 499, latencyMs = SystemClock.elapsedRealtime() - startMs)
      }
    }
  }
}

/**
 * Finalizes a log entry with status code, latency, streaming detection,
 * and per-request performance metrics.
 */
fun finalizeLogEntry(
  logId: String,
  startMs: Long,
  response: HttpResponse,
  requestBodySnapshot: String?,
  responseBodySnapshot: String?,
  defaultModelName: String?,
) {
  val elapsedMs = SystemClock.elapsedRealtime() - startMs
  val statusCode = response.statusCode
  val isStreaming = response is HttpResponse.Sse
  // A stream still runs after this and needs its cancellation.
  if (!isStreaming) RequestLogStore.unregisterCancellation(logId)
  RequestLogStore.update(logId) {
    if (it.isCancelled) return@update it.copy(
      requestBody = requestBodySnapshot ?: it.requestBody,
      statusCode = if (it.statusCode == 200) statusCode else it.statusCode,
    )
    val level = when {
      statusCode !in 200..299 -> LogLevel.ERROR
      it.isCompacted -> LogLevel.WARNING
      else -> LogLevel.INFO
    }
    val finalResponseBody = if (isStreaming) it.responseBody
    else (responseBodySnapshot ?: it.responseBody ?: (response as? HttpResponse.Json)?.body?.takeIf { statusCode !in 200..299 })
    val storedResponseBody = if (it.isEmbeddingRequest) finalResponseBody?.let(::shortenEmbeddingVectors) else finalResponseBody
    // The metrics belong to the last generation, not to requests without one.
    // The Anthropic beta client adds "?beta=true".
    val path = it.path.substringBefore('?')
    // A speech-to-text model can answer a transcription too, and has none of these values.
    val isChatModel = path in INFERENCE_PATHS && (!it.hasOwnModel ||
      (ServerMetrics.mainModelType.value == ModelType.CHAT && it.modelName == defaultModelName))
    val hasOwnMetrics = !isStreaming && statusCode in 200..299 && isChatModel && path != "/v1/messages/count_tokens"
    val perReqTtfb = if (hasOwnMetrics) ServerMetrics.lastTtfbMs.value else it.ttfbMs
    val perReqDecode = if (hasOwnMetrics) ServerMetrics.lastDecodeSpeed.value else it.decodeSpeed
    val perReqPrefill = if (hasOwnMetrics) ServerMetrics.lastPrefillSpeed.value else it.prefillSpeed
    val perReqItl = if (hasOwnMetrics) ServerMetrics.lastItlMs.value else it.itlMs
    val isThinking = ServerMetrics.thinkingEnabled.value && isChatModel
    it.copy(
      requestBody = requestBodySnapshot ?: it.requestBody,
      responseBody = storedResponseBody,
      originalResponseBodySize = finalResponseBody?.length?.takeIf { size -> size != storedResponseBody?.length } ?: 0,
      loggableError = (response as? HttpResponse.Json)?.loggableError ?: it.loggableError,
      errorKind = (response as? HttpResponse.Json)?.errorKind ?: it.errorKind,
      statusCode = statusCode,
      latencyMs = if (isStreaming) it.latencyMs else elapsedMs,
      isStreaming = isStreaming,
      isThinking = isThinking,
      modelName = if (it.hasOwnModel) it.modelName else defaultModelName,
      level = level,
      isPending = if (isStreaming) it.isPending else false,
      ttfbMs = perReqTtfb,
      decodeSpeed = perReqDecode,
      prefillSpeed = perReqPrefill,
      itlMs = perReqItl,
    )
  }
}
