package com.portoperatingsystem.portos

import com.portoperatingsystem.portos.api.ListEndpointsParams
import com.portoperatingsystem.portos.auth.AccessToken
import com.portoperatingsystem.portos.auth.Credentials
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse

class TransportTest {
    private fun client(baseUrl: String, clock: FakeClock = FakeClock(), observer: HttpObserver? = null, credentials: Credentials? = Credentials.static("tok-1")) =
        PortOS(credentials = credentials, baseUrl = baseUrl, clock = clock, observer = observer, userAgent = "unit-test/1")

    @Test
    fun sendsAuthUserAgentAndQuery(): Unit = withServer { server ->
        server.enqueue(json("""{"results":[]}"""))
        runBlocking { client(server.baseUrl()).api.endpoints.listEndpoints(ListEndpointsParams(type = "LIGHT", maxResults = 2)) }
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/endpoints?type=LIGHT&maxResults=2", req.path)
        assertEquals("Bearer tok-1", req.getHeader("Authorization"))
        assertEquals("portos-kotlin/$SDK_VERSION contract/$CONTRACT_VERSION unit-test/1", req.getHeader("User-Agent"))
        assertNull(req.getHeader("Idempotency-Key"), "reads carry no idempotency key")
    }

    @Test
    fun retriesHonourRetryAfterOnTheFakeClock(): Unit = withServer { server ->
        server.enqueue(json("""{"code":"THROTTLED","family":"THROTTLING","message":"slow down"}""", 429).setHeader("Retry-After", "7"))
        server.enqueue(json("{}", 503))
        server.enqueue(json("""{"results":[]}"""))
        val clock = FakeClock()
        val res = runBlocking { client(server.baseUrl(), clock).api.endpoints.listEndpoints() }
        assertEquals(0, res.results.size)
        assertEquals(3, server.requestCount)
        assertEquals(7.seconds, clock.sleeps[0], "Retry-After wins over backoff")
        assertTrue(clock.sleeps[1] in 500.milliseconds..1000.milliseconds, "second wait is jittered backoff step 1: ${clock.sleeps[1]}")
    }

    @Test
    fun writesKeepOneIdempotencyKeyAcrossRetries(): Unit = withServer { server ->
        server.enqueue(json("{}", 502))
        server.enqueue(json(messageRequestJson("m1", "QUEUED"), 201))
        val portos = client(server.baseUrl())
        runBlocking { portos.control("ep-1", com.portoperatingsystem.portos.capabilities.Power.turnOff()) }
        val first = server.takeRequest().getHeader("Idempotency-Key")
        val second = server.takeRequest().getHeader("Idempotency-Key")
        assertNotNull(first)
        assertEquals(first, second)
    }

    @Test
    fun noRetryWithoutIdempotencyAndGivesUpAfterMaxAttempts(): Unit = withServer { server ->
        repeat(3) { server.enqueue(json("{}", 503)) }
        val transport = Transport(server.baseUrl(), clock = FakeClock(), autoIdempotencyKey = false)
        val spec = RequestSpec("op", "POST", "/x", body = null)
        assertFailsWith<ApiException> { runBlocking { transport.execute(spec) } }
        assertEquals(1, server.requestCount, "a non-idempotent POST without a key is not retried")
        val get = RequestSpec("op", "GET", "/x", idempotent = true)
        val e = assertFailsWith<ApiException> { runBlocking { transport.execute(get, RequestOptions(maxAttempts = 2)) } }
        assertEquals(503, e.status)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun decodesErrorsWithRequestId(): Unit = withServer { server ->
        server.enqueue(
            json("""{"code":"NOT_FOUND","family":"NOT_FOUND","message":"no such endpoint","details":{"id":"x"}}""", 404)
                .setHeader("X-Request-ID", "req-123"),
        )
        val e = assertFailsWith<ApiException> { runBlocking { client(server.baseUrl()).api.endpoints.listEndpoints() } }
        assertEquals(404, e.status)
        assertEquals("NOT_FOUND", e.code)
        assertEquals("NOT_FOUND", e.family)
        assertEquals("no such endpoint", e.message)
        assertEquals("req-123", e.requestId)
        assertEquals("listEndpoints", e.operationId)
        assertNotNull(e.details)
    }

    @Test
    fun paginationFollowsNextTokenUntilAbsent(): Unit = withServer { server ->
        server.enqueue(json("""{"results":[${endpointJson("a")},${endpointJson("b")}],"paginationContext":{"nextToken":"t2"}}"""))
        server.enqueue(json("""{"results":[${endpointJson("c")}],"paginationContext":{}}"""))
        val ids = runBlocking { client(server.baseUrl()).endpoints.list(ListEndpointsParams(maxResults = 2)).toList().map { it.id } }
        assertEquals(listOf("a", "b", "c"), ids)
        assertEquals("/endpoints?maxResults=2", server.takeRequest().path)
        assertEquals("/endpoints?nextToken=t2&maxResults=2", server.takeRequest().path)
    }

    @Test
    fun a401InvalidatesTheTokenAndRetriesOnce(): Unit = withServer { server ->
        server.enqueue(json("""{"code":"UNAUTHENTICATED","family":"AUTHENTICATION","message":"expired"}""", 401))
        server.enqueue(json("""{"results":[]}"""))
        val n = AtomicInteger()
        val invalidated = mutableListOf<String>()
        val creds = object : Credentials {
            override suspend fun token() = AccessToken("tok-${n.incrementAndGet()}")
            override suspend fun invalidate(token: AccessToken) {
                invalidated += token.value
            }
        }
        runBlocking { client(server.baseUrl(), credentials = creds).api.endpoints.listEndpoints() }
        assertEquals(listOf("tok-1"), invalidated)
        assertEquals("Bearer tok-1", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer tok-2", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun observerSeesRedactedHeaders(): Unit = withServer { server ->
        server.enqueue(json("""{"results":[]}""").setHeader("X-Request-ID", "r1"))
        val seen = mutableListOf<String>()
        val observer = object : HttpObserver {
            override fun onRequest(event: HttpRequestEvent) {
                seen += "${event.method} ${event.operationId} auth=${event.headers["Authorization"]}"
            }

            override fun onResponse(event: HttpResponseEvent) {
                seen += "${event.status} ${event.requestId}"
            }
        }
        runBlocking { client(server.baseUrl(), observer = observer).api.endpoints.listEndpoints() }
        assertEquals(listOf("GET listEndpoints auth=<redacted>", "200 r1"), seen)
    }

    @Test
    fun timeoutBecomesPortosTimeoutException(): Unit = withServer { server ->
        server.enqueue(json("{}").setHeadersDelay(2, TimeUnit.SECONDS))
        val portos = PortOS(baseUrl = server.baseUrl(), clock = FakeClock(), retryPolicy = RetryPolicy.NONE)
        assertFailsWith<PortosTimeoutException> {
            runBlocking { portos.api.endpoints.listEndpoints(options = RequestOptions(timeout = 100.milliseconds)) }
        }
    }

    @Test
    fun throttleLimitsConcurrency(): Unit = withServer { server ->
        val inFlight = AtomicInteger()
        val peak = AtomicInteger()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val now = inFlight.incrementAndGet()
                peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                Thread.sleep(20) // server-side work, so concurrent calls overlap
                inFlight.decrementAndGet()
                return json("""{"results":[]}""")
            }
        }
        val portos = PortOS(baseUrl = server.baseUrl(), throttle = Throttle(maxConcurrent = 2), clock = FakeClock())
        runBlocking { (1..8).map { async { portos.api.endpoints.listEndpoints() } }.awaitAll() }
        assertEquals(8, server.requestCount)
        assertTrue(peak.get() <= 2, "peak concurrency ${peak.get()}")
    }

    @Test
    fun throttleRateUsesTheClock(): Unit = runBlocking {
        val clock = FakeClock()
        val throttle = Throttle(requestsPerSecond = 2.0, clock = clock)
        repeat(3) { throttle.run { } }
        assertEquals(listOf(500.milliseconds, 500.milliseconds), clock.sleeps)
    }

    @Test
    fun retryAfterParsesSecondsAndDates() {
        assertEquals(3.seconds, parseRetryAfter("3", 0))
        assertEquals(10.seconds, parseRetryAfter("Thu, 01 Jan 1970 00:00:10 GMT", 0))
        assertNull(parseRetryAfter("soon", 0))
    }
}
