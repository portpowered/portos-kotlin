package com.portoperatingsystem.portos

import com.portoperatingsystem.portos.auth.AccessToken
import com.portoperatingsystem.portos.auth.Credentials
import com.portoperatingsystem.portos.auth.DPoP
import java.io.IOException
import java.util.UUID
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

/** This SDK's version; a test keeps it equal to `gradle.properties`. */
public const val SDK_VERSION: String = "0.1.0"

internal fun userAgent(suffix: String?): String =
    "portos-kotlin/$SDK_VERSION contract/$CONTRACT_VERSION" + if (suffix.isNullOrBlank()) "" else " $suffix"

private val JSON_MEDIA = "application/json".toMediaType()

/**
 * The HTTP transport every operation goes through: builds the request from a [RequestSpec], adds
 * credentials (Bearer or DPoP), throttles, retries, and decodes errors into [ApiException].
 */
public class Transport(
    public val baseUrl: String = DEFAULT_BASE_URL,
    private val credentials: Credentials? = null,
    private val okHttpClient: OkHttpClient = defaultOkHttpClient,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val timeout: Duration = 60.seconds,
    private val throttle: Throttle? = null,
    private val clock: Clock = SystemClock,
    private val observer: HttpObserver? = null,
    private val dpop: DPoP? = null,
    private val userAgentSuffix: String? = null,
    private val defaultHeaders: Map<String, String> = emptyMap(),
    /** Adds a random Idempotency-Key (kept across retries) to every write that has none, so writes can be retried safely. */
    private val autoIdempotencyKey: Boolean = true,
    private val random: Random = Random.Default,
) : RequestExecutor {
    private val base: HttpUrl = baseUrl.trimEnd('/').toHttpUrl()

    override suspend fun execute(spec: RequestSpec, options: RequestOptions): HttpResult {
        val url = buildUrl(spec)
        val maxAttempts = options.maxAttempts ?: retryPolicy.maxAttempts
        val idempotencyKey = idempotencyKey(spec, options)
        val retryable = spec.idempotent || idempotencyKey != null
        val timeoutMillis = (options.timeout ?: timeout).inWholeMilliseconds
        var attempt = 0
        var authRetried = false
        var nonceRetried = false
        while (true) {
            attempt++
            val token = if (spec.auth) credentials?.token() else null
            val request = buildRequest(spec, url, options, idempotencyKey, token)
            val event = HttpRequestEvent(spec.operationId, spec.method, url.toString(), redactHeaders(request.headers), attempt)
            observer?.onRequest(event)
            val started = clock.nowMillis()
            val raw = try {
                if (throttle != null) throttle.run { okHttpClient.sendRequest(request, timeoutMillis) } else okHttpClient.sendRequest(request, timeoutMillis)
            } catch (e: IOException) {
                observer?.onFailure(event, e)
                val wrapped = if (e is CallTimeoutException) PortosTimeoutException(spec.operationId, timeoutMillis, e) else PortosNetworkException(spec.operationId, e)
                if (!retryable || attempt >= maxAttempts) throw wrapped
                clock.sleep(retryPolicy.backoff(attempt - 1, random.nextDouble()))
                continue
            }
            val requestId = raw.headers["X-Request-ID"]
            observer?.onResponse(HttpResponseEvent(event, raw.status, redactHeaders(raw.headers), clock.nowMillis() - started, requestId))
            dpop?.updateNonce(url.toString(), raw.headers)
            if (raw.status in 200..299) {
                options.onResponse?.invoke(raw.status, raw.headers)
                return HttpResult(raw.status, raw.headers, raw.body)
            }
            if (raw.status == 401 && token != null) {
                if (token.isDPoP && dpop != null && DPoP.asksForNonce(raw.headers) && !nonceRetried) {
                    nonceRetried = true
                    attempt--
                    continue
                }
                if (!authRetried) {
                    authRetried = true
                    credentials?.invalidate(token)
                    attempt--
                    continue
                }
            }
            val error = ApiException.from(raw.status, raw.text(), spec.operationId, requestId)
            if (!retryable || attempt >= maxAttempts || raw.status !in retryPolicy.retryableStatuses) throw error
            val retryAfter = if (retryPolicy.respectRetryAfter) parseRetryAfter(raw.headers["Retry-After"], clock.nowMillis()) else null
            if (retryAfter != null && retryAfter > retryPolicy.maxRetryAfter) throw error
            clock.sleep(retryAfter ?: retryPolicy.backoff(attempt - 1, random.nextDouble()))
        }
    }

    private fun idempotencyKey(spec: RequestSpec, options: RequestOptions): String? {
        options.idempotencyKey?.let { return it }
        val isKey = { k: String -> k.equals("Idempotency-Key", ignoreCase = true) }
        spec.headers.entries.firstOrNull { isKey(it.key) && it.value != null }?.let { return scalarText(it.value!!) }
        (options.headers.entries + defaultHeaders.entries).firstOrNull { isKey(it.key) }?.let { return it.value }
        if (!autoIdempotencyKey || spec.method == "GET" || spec.method == "HEAD") return null
        return UUID.randomUUID().toString()
    }

    private fun buildUrl(spec: RequestSpec): HttpUrl {
        val b = base.newBuilder()
        val template = spec.path.trimStart('/')
        if (template.isNotEmpty()) {
            for (segment in template.split('/')) {
                val expanded = Regex("\\{([^}]+)}").replace(segment) { m ->
                    val v = spec.pathParams[m.groupValues[1]] ?: throw IllegalArgumentException("${spec.operationId}: path parameter ${m.groupValues[1]} is required")
                    scalarText(v)
                }
                b.addPathSegment(expanded)
            }
        }
        for (q in spec.query) {
            val v = q.value ?: continue
            if (v is JsonArray) {
                if (q.explode) v.forEach { b.addQueryParameter(q.name, scalarText(it)) } else b.addQueryParameter(q.name, v.joinToString(",") { scalarText(it) })
            } else {
                b.addQueryParameter(q.name, scalarText(v))
            }
        }
        return b.build()
    }

    private fun buildRequest(spec: RequestSpec, url: HttpUrl, options: RequestOptions, idempotencyKey: String?, token: AccessToken?): Request {
        val b = Request.Builder().url(url)
        b.header("User-Agent", userAgent(userAgentSuffix))
        b.header("X-Portos-Client", userAgent(userAgentSuffix))
        b.header("Accept", if (spec.response == ResponseKind.JSON) "application/json" else "*/*")
        defaultHeaders.forEach { (k, v) -> if (!k.equals("Idempotency-Key", ignoreCase = true)) b.header(k, v) }
        for ((k, v) in spec.headers) {
            if (k.equals("Idempotency-Key", ignoreCase = true)) continue
            if (v != null) b.header(k, scalarText(v))
        }
        if (idempotencyKey != null) b.header("Idempotency-Key", idempotencyKey)
        if (token != null) {
            if (token.isDPoP && dpop != null) {
                b.header("Authorization", "DPoP ${token.value}")
                b.header("DPoP", dpop.proof(spec.method, url.toString(), token.value))
            } else {
                b.header("Authorization", "Bearer ${token.value}")
            }
        }
        options.headers.forEach { (k, v) -> if (!k.equals("Idempotency-Key", ignoreCase = true)) b.header(k, v) }
        b.method(spec.method, body(spec))
        return b.build()
    }

    private fun body(spec: RequestSpec): RequestBody? {
        val body = spec.body
        if (body == null) return if (spec.method in setOf("POST", "PUT", "PATCH")) ByteArray(0).toRequestBody(null) else null
        return when (spec.bodyType) {
            BodyType.JSON -> body.toString().toRequestBody(JSON_MEDIA)
            BodyType.FORM -> FormBody.Builder().apply {
                (body as? JsonObject)?.forEach { (k, v) -> formValues(v).forEach { add(k, it) } }
            }.build()
        }
    }

    private fun formValues(v: JsonElement): List<String> = if (v is JsonArray) v.map { scalarText(it) } else listOf(scalarText(v))
}
