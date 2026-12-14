package com.portoperatingsystem.portos

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Base of every exception this SDK throws. */
public open class PortosException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * An API error response, decoded from the Port OS `Error` schema (`code`, `family`, `message`) or an
 * OAuth error body (`error`, `error_description`). Branch on [code] or [family] (see `ERROR_CODES`
 * and `ERROR_FAMILIES`); show [message].
 */
public class ApiException(
    /** HTTP status. */
    public val status: Int,
    /** The specific failure, e.g. `NOT_FOUND` or OAuth `invalid_grant`; `HTTP_<status>` when the body was not a Port OS error. */
    public val code: String,
    /** The broad class, e.g. `NOT_FOUND`, `AUTHENTICATION`; `UNKNOWN` when the body was not a Port OS error. */
    public val family: String,
    message: String,
    /** The operation that failed. */
    public val operationId: String,
    /** Structured details, when the server sent them. */
    public val details: JsonObject? = null,
    /** Per-item failures of an atomic batch request, when the server sent them. */
    public val errors: JsonArray? = null,
    /** The raw response body. */
    public val body: String = "",
    /** The server's `X-Request-ID`. */
    public val requestId: String? = null,
) : PortosException(message) {
    public companion object {
        /** Decodes an error response body. Accepts the Port OS Error shape and OAuth `error` bodies. */
        public fun from(status: Int, text: String, operationId: String, requestId: String? = null): ApiException {
            val o = try {
                PortosJson.parseToJsonElement(text) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: JsonObject(emptyMap())
            fun str(key: String): String? = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
            val oauth = str("error")
            val code = str("code") ?: oauth ?: "HTTP_$status"
            val family = str("family") ?: if (oauth != null) "AUTHENTICATION" else "UNKNOWN"
            val message = str("message") ?: str("error_description") ?: oauth ?: "HTTP $status"
            return ApiException(
                status = status,
                code = code,
                family = family,
                message = message,
                operationId = operationId,
                details = o["details"] as? JsonObject,
                errors = o["errors"] as? JsonArray,
                body = text,
                requestId = requestId,
            )
        }
    }
}

/** A request attempt exceeded its timeout. */
public class PortosTimeoutException(public val operationId: String, public val timeoutMillis: Long, cause: Throwable? = null) :
    PortosException("$operationId: no response within $timeoutMillis ms", cause)

/** The request failed before an HTTP response arrived (DNS, connect, reset). */
public class PortosNetworkException(public val operationId: String, cause: Throwable) :
    PortosException("$operationId: request failed: ${cause.message}", cause)

internal fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
