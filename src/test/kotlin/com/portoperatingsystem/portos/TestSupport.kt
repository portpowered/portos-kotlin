package com.portoperatingsystem.portos

import kotlin.time.Duration
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/** A clock that never waits: [sleep] advances [now] and records the duration. */
class FakeClock(var now: Long = 1_700_000_000_000) : Clock {
    val sleeps = mutableListOf<Duration>()

    override fun nowMillis(): Long = now

    override suspend fun sleep(duration: Duration) {
        sleeps += duration
        now += duration.inWholeMilliseconds
    }
}

fun json(body: String, status: Int = 200): MockResponse =
    MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)

/** Starts a MockWebServer, runs [block], shuts it down. */
inline fun <T> withServer(block: (MockWebServer) -> T): T {
    val server = MockWebServer()
    server.start()
    try {
        return block(server)
    } finally {
        server.shutdown()
    }
}

fun MockWebServer.baseUrl(): String = url("/").toString().trimEnd('/')

fun endpointJson(id: String, name: String = id, extra: String = ""): String =
    """{"id":"$id","name":{"type":"PLAIN","value":"$name"},"type":"LIGHT","enablement":"ENABLED","etag":"e1","ownerId":"o","interfaces":[]$extra}"""

fun messageRequestJson(id: String, status: String): String =
    """{"id":"$id","status":"$status","deadline":"2026-12-13T00:00:00Z","errors":[],"results":[],"syncDeadlineSeconds":10}"""
