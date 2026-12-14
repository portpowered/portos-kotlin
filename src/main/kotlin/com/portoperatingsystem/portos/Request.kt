package com.portoperatingsystem.portos

import kotlin.time.Duration
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers

/** How a request body is encoded. */
public enum class BodyType { JSON, FORM }

/** What a successful response carries. */
public enum class ResponseKind { JSON, TEXT, BYTES, NONE }

/** One query parameter; a null value is skipped. Arrays repeat the key when [explode] is set. */
public class QueryParam(public val name: String, public val value: JsonElement?, public val explode: Boolean = false)

/** How a generated operation describes one HTTP request to the transport. */
public class RequestSpec(
    public val operationId: String,
    public val method: String,
    /** Path template, e.g. `/{namespace}/{principalType}/{principalId}/subscriptions/{subscriptionId}`. */
    public val path: String,
    public val pathParams: Map<String, JsonElement?> = emptyMap(),
    public val query: List<QueryParam> = emptyList(),
    /** Header parameters; null values are skipped. */
    public val headers: Map<String, JsonElement?> = emptyMap(),
    public val body: JsonElement? = null,
    public val bodyType: BodyType = BodyType.JSON,
    /** False for operations that never carry credentials (token, discovery). */
    public val auth: Boolean = true,
    /** Idempotent requests (and writes with an Idempotency-Key) are retried. */
    public val idempotent: Boolean = false,
    public val response: ResponseKind = ResponseKind.JSON,
)

/** Per-call options every generated method accepts as its last argument. */
public data class RequestOptions(
    /** Per-attempt timeout; overrides the client default. [Duration.ZERO] disables it. */
    val timeout: Duration? = null,
    /** Extra headers for this call. */
    val headers: Map<String, String> = emptyMap(),
    /** Overrides the retry policy's attempt count for this call (1 = no retries). */
    val maxAttempts: Int? = null,
    /**
     * Idempotency-Key for a write. When unset, the transport sends a random UUID per call (kept across
     * that call's retries); Port OS requires the header on many writes.
     */
    val idempotencyKey: String? = null,
    /** Receives the status and headers of the successful response (e.g. to read an ETag for If-Match). */
    val onResponse: ((status: Int, headers: Headers) -> Unit)? = null,
)

/** A successful HTTP response. */
public class HttpResult(
    public val status: Int,
    public val headers: Headers,
    public val body: ByteArray,
) {
    /** The server's `X-Request-ID`, for support requests and logs. */
    public val requestId: String? get() = headers["X-Request-ID"]

    /** The body as UTF-8 text. */
    public fun text(): String = body.toString(Charsets.UTF_8)

    /** The body as JSON; null when empty. */
    public fun json(): JsonElement? {
        val t = text()
        return if (t.isBlank()) null else PortosJson.parseToJsonElement(t)
    }

    /** Decodes the JSON body. */
    public fun <T> decode(deserializer: DeserializationStrategy<T>): T {
        val t = text()
        if (t.isBlank()) throw PortosException("empty response body (HTTP $status)")
        return PortosJson.decodeFromString(deserializer, t)
    }
}

/** What generated operation groups need from a transport. [Transport] is the real one. */
public interface RequestExecutor {
    public suspend fun execute(spec: RequestSpec, options: RequestOptions = RequestOptions()): HttpResult
}
