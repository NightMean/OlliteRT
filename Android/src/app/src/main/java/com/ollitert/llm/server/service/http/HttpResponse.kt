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

import com.ollitert.llm.server.diagnostics.describeError
import com.ollitert.llm.server.service.*
import com.ollitert.llm.server.service.http.*
import com.ollitert.llm.server.service.inference.*

import com.ollitert.llm.server.data.model.ErrorKind

sealed class HttpResponse {
  abstract val statusCode: Int

  data class Json(
    override val statusCode: Int,
    val body: String,
    val extraHeaders: Map<String, String> = emptyMap(),
    /** The error for the diagnostic log, which must not contain text of the client or of a library. */
    val loggableError: String? = null,
    val errorKind: ErrorKind? = null,
  ) : HttpResponse()

  data class Binary(
    override val statusCode: Int,
    val contentType: String,
    val bytes: ByteArray,
  ) : HttpResponse()

  data class PlainText(
    override val statusCode: Int,
    val contentType: String,
    val body: String,
  ) : HttpResponse()

  data class Sse(
    override val statusCode: Int = 200,
    val writer: suspend (SseWriter) -> Unit,
  ) : HttpResponse()
}

/** The text for the Logs. Null for a stream, which writes its own entry, and for data. */
internal val HttpResponse.bodyText: String?
  get() = when (this) {
    is HttpResponse.Json -> body
    is HttpResponse.PlainText -> body
    is HttpResponse.Binary, is HttpResponse.Sse -> null
  }

fun httpOkJson(body: String) = HttpResponse.Json(200, body)

/** [error] goes to the diagnostic log. For the text of an exception, use [httpBadRequest] with its cause. */
fun httpJsonError(statusCode: Int, error: String, suggestion: String? = null, kind: ErrorKind? = null) =
  HttpResponse.Json(statusCode, ResponseRenderer.renderJsonError(error, suggestion, kind, statusCode), loggableError = error)

fun httpBadRequest(msg: String) = httpJsonError(400, msg)

/** For a [text] that quotes [clientText]. The diagnostic log gets only a label of it. */
internal fun httpBadRequest(clientText: String?, text: (String?) -> String) =
  httpBadRequest(text(clientText)).copy(loggableError = text(BridgeUtils.safeClientLabel(clientText)))

/** [msg] can have the text of [cause], which can quote the request. The diagnostic log gets only its safe parts. */
fun httpBadRequest(msg: String, cause: Exception) = httpBadRequest(msg).copy(loggableError = describeError(cause))

fun httpNotFound(error: String = "not_found") = httpJsonError(404, error)
fun httpUnauthorized(error: String) = HttpResponse.Json(
  401, ResponseRenderer.renderJsonError(error, statusCode = 401),
  extraHeaders = mapOf("WWW-Authenticate" to "Bearer"),
  loggableError = error,
)
fun httpMethodNotAllowed() = httpJsonError(405, "method_not_allowed")
fun httpPayloadTooLarge(error: String) = httpJsonError(413, error)
fun httpInternalError(error: String, suggestion: String? = null, kind: ErrorKind? = null) = httpJsonError(500, error, suggestion, kind)
internal fun httpThermalPause(message: String) = httpServiceUnavailable(message).copy(errorKind = ErrorKind.THERMAL)

fun httpServiceUnavailable(error: String) = HttpResponse.Json(
  503, ResponseRenderer.renderJsonError(error, statusCode = 503),
  extraHeaders = mapOf("Retry-After" to "5"),
  loggableError = error,
)

fun ModelLifecycle.ModelSelection.Error.toHttpResponse() = HttpResponse.Json(
  statusCode = statusCode,
  body = ResponseRenderer.renderJsonError(message, statusCode = statusCode),
  extraHeaders = buildMap { retryAfterSeconds?.let { put("Retry-After", it.toString()) } },
  loggableError = loggableMessage,
)

/**
 * Build an Anthropic-shaped error response: `{type:"error", error:{type, message}}`.
 *
 * Distinct from [httpJsonError] which produces the OpenAI shape. Anthropic SDKs
 * expect this exact envelope and parse [errorType] strings like
 * `invalid_request_error`, `authentication_error`, `not_found_error`,
 * `request_too_large`, `api_error`, `overloaded_error`.
 */
fun httpAnthropicError(statusCode: Int, errorType: String, message: String): HttpResponse.Json =
  HttpResponse.Json(
    statusCode = statusCode,
    body = ResponseRenderer.renderAnthropicError(errorType, message),
    extraHeaders = if (statusCode == 401) mapOf("WWW-Authenticate" to "Bearer") else emptyMap(),
    loggableError = message,
  )

/** The client gets the text of [error], which can quote its request. The diagnostic log gets only the safe parts. */
internal fun httpAnthropicError(statusCode: Int, error: AnthropicConversionError): HttpResponse.Json =
  httpAnthropicError(statusCode, error.errorType, error.message).copy(loggableError = describeError(error))
