package com.portoperatingsystem.portos

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.min
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import okhttp3.Headers

/** Time source for retries, backoff, throttling, token expiry and device-code polling; tests inject a fake one. */
public interface Clock {
    /** Milliseconds since the epoch. */
    public fun nowMillis(): Long

    /** Suspends for [duration]; cancellable. */
    public suspend fun sleep(duration: Duration)
}

/** The real clock: `System.currentTimeMillis()` and coroutine `delay`. */
public object SystemClock : Clock {
    override fun nowMillis(): Long = System.currentTimeMillis()

    override suspend fun sleep(duration: Duration) {
        delay(duration)
    }
}

/**
 * When and how requests are retried.
 *
 * A request is retried only when it is idempotent (GET, HEAD, PUT, DELETE) or carries an
 * Idempotency-Key (every write does by default), on network errors, timeouts and [retryableStatuses].
 */
public data class RetryPolicy(
    /** Total attempts, the first included. 1 disables retries. */
    val maxAttempts: Int = 3,
    val initialBackoff: Duration = 500.milliseconds,
    val maxBackoff: Duration = 8.seconds,
    val multiplier: Double = 2.0,
    /** Equal jitter: wait half the step plus a random half. Off: wait the full step. */
    val jitter: Boolean = true,
    val retryableStatuses: Set<Int> = setOf(429, 502, 503, 504),
    /** Wait what the server's `Retry-After` says instead of the backoff step. */
    val respectRetryAfter: Boolean = true,
    /** A `Retry-After` longer than this is not waited out; the error is thrown. */
    val maxRetryAfter: Duration = 60.seconds,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
    }

    /** The backoff before retry number [retry] (0-based), given a random number in [0, 1). */
    public fun backoff(retry: Int, random: Double): Duration {
        val step = min(maxBackoff.inWholeMilliseconds.toDouble(), initialBackoff.inWholeMilliseconds * multiplier.pow(retry))
        val ms = if (jitter) step / 2 + random * step / 2 else step
        return ms.toLong().milliseconds
    }

    public companion object {
        /** No retries. */
        public val NONE: RetryPolicy = RetryPolicy(maxAttempts = 1)
    }
}

/** Parses `Retry-After` (delta seconds or an HTTP date) into a delay from [nowMillis]; null when absent or invalid. */
public fun parseRetryAfter(value: String?, nowMillis: Long): Duration? {
    val v = value?.trim().orEmpty()
    if (v.isEmpty()) return null
    v.toLongOrNull()?.let { return if (it >= 0) it.seconds else null }
    val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
    val at = try {
        format.parse(v)?.time
    } catch (e: java.text.ParseException) {
        null
    } ?: return null
    return maxOf(0L, at - nowMillis).milliseconds
}

/**
 * A client-side throttle: at most [maxConcurrent] requests in flight and, optionally, at most
 * [requestsPerSecond] request starts per second (a token bucket of [burst] tokens). Off by default.
 */
public class Throttle(
    public val maxConcurrent: Int? = null,
    public val requestsPerSecond: Double? = null,
    public val burst: Int = 1,
    private val clock: Clock = SystemClock,
) {
    private val semaphore = maxConcurrent?.let {
        require(it >= 1) { "maxConcurrent must be at least 1" }
        Semaphore(it)
    }
    private val bucketLock = Mutex()
    private var tokens = burst.toDouble()
    private var refilledAt = -1L

    init {
        require(requestsPerSecond == null || requestsPerSecond > 0) { "requestsPerSecond must be positive" }
        require(burst >= 1) { "burst must be at least 1" }
    }

    /** Runs [block] once a concurrency slot and a rate token are free. */
    public suspend fun <T> run(block: suspend () -> T): T {
        takeToken()
        if (semaphore == null) return block()
        semaphore.acquire()
        try {
            return block()
        } finally {
            semaphore.release()
        }
    }

    private suspend fun takeToken() {
        val rate = requestsPerSecond ?: return
        bucketLock.withLock {
            while (true) {
                val now = clock.nowMillis()
                if (refilledAt < 0) refilledAt = now
                tokens = minOf(burst.toDouble(), tokens + (now - refilledAt) * rate / 1000.0)
                refilledAt = now
                if (tokens >= 1.0) {
                    tokens -= 1.0
                    return
                }
                clock.sleep(((1.0 - tokens) * 1000.0 / rate).toLong().coerceAtLeast(1).milliseconds)
            }
        }
    }
}

/** One HTTP attempt as the observer sees it. Sensitive headers are already redacted. */
public class HttpRequestEvent(
    public val operationId: String,
    public val method: String,
    public val url: String,
    public val headers: Headers,
    /** 1 for the first attempt. */
    public val attempt: Int,
)

/** The response to an attempt. */
public class HttpResponseEvent(
    public val request: HttpRequestEvent,
    public val status: Int,
    public val headers: Headers,
    public val durationMillis: Long,
    public val requestId: String?,
)

/**
 * Observes every HTTP attempt, for logging and metrics. `Authorization`, `DPoP`, `Cookie` and
 * `Set-Cookie` values arrive redacted; bodies are never passed.
 */
public interface HttpObserver {
    public fun onRequest(event: HttpRequestEvent) {}

    public fun onResponse(event: HttpResponseEvent) {}

    /** The attempt failed before a response (network error or timeout). */
    public fun onFailure(event: HttpRequestEvent, error: Throwable) {}
}

private val SENSITIVE = setOf("authorization", "dpop", "cookie", "set-cookie", "proxy-authorization")

/** Returns headers with sensitive values replaced by `<redacted>`. */
public fun redactHeaders(headers: Headers): Headers {
    val b = Headers.Builder()
    for (i in 0 until headers.size) {
        val name = headers.name(i)
        b.add(name, if (name.lowercase() in SENSITIVE) "<redacted>" else headers.value(i))
    }
    return b.build()
}
