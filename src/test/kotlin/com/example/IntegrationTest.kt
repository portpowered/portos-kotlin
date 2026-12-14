package com.example

// The README's "Testing your integration" section shows this file; keep the two identical.
import com.portoperatingsystem.portos.Clock
import com.portoperatingsystem.portos.PortOS
import com.portoperatingsystem.portos.auth.Credentials
import com.portoperatingsystem.portos.capabilities.Power
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class IntegrationTest {
    /** A clock that never waits, so retry tests run instantly. */
    class FakeClock : Clock {
        var now = 0L
        val sleeps = mutableListOf<Duration>()
        override fun nowMillis() = now
        override suspend fun sleep(duration: Duration) {
            sleeps += duration
            now += duration.inWholeMilliseconds
        }
    }

    @Test
    fun turnsTheLampOffAndRetriesAThrottledCall() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "2"))
        server.enqueue(
            MockResponse().setResponseCode(201).setHeader("Content-Type", "application/json").setBody(
                """{"id":"req-1","status":"SUCCEEDED","deadline":"2026-01-01T00:00:00Z","errors":[],"results":[],"syncDeadlineSeconds":10}""",
            ),
        )
        server.start()
        val clock = FakeClock()
        val portos = PortOS(
            credentials = Credentials.static("test-token"),
            baseUrl = server.url("/").toString(),
            clock = clock,
        )

        val request = portos.control("lamp-1", Power.turnOff())

        assertEquals("SUCCEEDED", request.status.value)
        assertEquals(listOf(2.seconds), clock.sleeps) // waited out Retry-After without sleeping
        server.takeRequest() // the throttled attempt
        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("/message-requests", sent.path)
        assertEquals("Bearer test-token", sent.getHeader("Authorization"))
        assertEquals(
            """{"message":{"header":{"namespace":"port1/systems/zero/capability-interfaces/power","name":"turn-off","version":"1.0"},"body":{}},"target":{"id":"lamp-1","type":"ENDPOINT"}}""",
            sent.body.readUtf8(),
        )
        server.shutdown()
    }
}
