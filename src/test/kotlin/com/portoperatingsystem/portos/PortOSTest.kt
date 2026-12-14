package com.portoperatingsystem.portos

import com.portoperatingsystem.portos.capabilities.Power
import com.portoperatingsystem.portos.models.MessageRequestStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse

class PortOSTest {
    @Test
    fun controlWaitsWithTheETagLongPoll(): Unit = withServer { server ->
        server.enqueue(json(messageRequestJson("port1/principals/p/message-requests/m1", "QUEUED"), 201).setHeader("ETag", "\"v1\""))
        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "\"v1\""))
        server.enqueue(json(messageRequestJson("port1/principals/p/message-requests/m1", "SUCCEEDED")).setHeader("ETag", "\"v2\""))
        val portos = PortOS(credentials = null, baseUrl = server.baseUrl(), clock = FakeClock())
        val result = runBlocking { portos.control("ep-1", Power.turnOff(), wait = true) }
        assertEquals(MessageRequestStatus.SUCCEEDED, result.status)

        val create = server.takeRequest()
        assertEquals("POST", create.method)
        assertEquals("/message-requests", create.path)
        val body = PortosJson.parseToJsonElement(create.body.readUtf8()).jsonObject
        assertEquals("""{"id":"ep-1","type":"ENDPOINT"}""", body["target"].toString())
        assertEquals("turn-off", body["message"]!!.jsonObject["header"]!!.jsonObject["name"].stringOrNull())

        for (poll in listOf(server.takeRequest(), server.takeRequest())) {
            assertEquals("GET", poll.method)
            assertEquals("/message-requests/port1%2Fprincipals%2Fp%2Fmessage-requests%2Fm1", poll.path)
            assertEquals("\"v1\"", poll.getHeader("If-None-Match"))
            assertEquals("wait=30", poll.getHeader("Prefer"))
        }
    }

    @Test
    fun simulatorDeleteReadsTheETagForIfMatch(): Unit = withServer { server ->
        val sim = """{"id":"s1","etag":"abc","device_type":"LIGHT","name":{"type":"PLAIN","value":"sdk-test-kotlin-x"}}"""
        server.enqueue(json(sim))
        server.enqueue(MockResponse().setResponseCode(204))
        runBlocking { PortOS(baseUrl = server.baseUrl(), clock = FakeClock()).simulators.delete("s1") }
        assertEquals("GET /endpoint-simulators/s1", server.takeRequest().let { "${it.method} ${it.path}" })
        val delete = server.takeRequest()
        assertEquals("DELETE /endpoint-simulators/s1", "${delete.method} ${delete.path}")
        assertEquals("\"abc\"", delete.getHeader("If-Match"))
    }

    @Test
    fun endpointFilterBuildsAnAndQuery(): Unit = withServer { server ->
        server.enqueue(json("""{"results":[${endpointJson("a")}],"paginationContext":{"nextToken":"n"}}"""))
        server.enqueue(json("""{"results":[${endpointJson("b")}]}"""))
        val found = runBlocking { PortOS(baseUrl = server.baseUrl(), clock = FakeClock()).endpoints.query(EndpointFilter(type = "LIGHT", name = "Lamp"), pageSize = 1) }
        assertEquals(listOf("a", "b"), found.map { it.id })
        assertEquals(
            """{"paginationContext":{"maxResults":1},"query":{"and":[{"match":{"key":"name","value":"Lamp"}},{"match":{"key":"type","value":"LIGHT"}}]}}""",
            server.takeRequest().body.readUtf8(),
        )
        assertEquals("n", PortosJson.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["paginationContext"]!!.jsonObject["nextToken"].stringOrNull())
    }
}
