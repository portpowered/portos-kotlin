package com.portoperatingsystem.portos

import com.portoperatingsystem.portos.api.ListEndpointsParams
import com.portoperatingsystem.portos.auth.Credentials
import com.portoperatingsystem.portos.capabilities.Power
import com.portoperatingsystem.portos.models.TypeValue
import com.portoperatingsystem.portos.models.UpsertSimulatorRequest
import com.portoperatingsystem.portos.models.UpsertSimulatorRequestDeviceType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * Live tests against production. Skipped unless PORTOS_ACCESS_TOKEN is set; never print the token.
 * Writes touch only a simulator this test creates (sdk-test-kotlin-<random>) and deletes in `finally`.
 */
class LiveTest {
    private val token = System.getenv("PORTOS_ACCESS_TOKEN")?.takeIf { it.isNotBlank() }
    private val portos by lazy { PortOS(credentials = Credentials.provider { token!! }, userAgent = "portos-kotlin-live-test") }

    private fun live() = assumeTrue("PORTOS_ACCESS_TOKEN not set", token != null)

    @Test
    fun signInCheck(): Unit = runBlocking {
        live()
        val res = portos.api.endpoints.listEndpoints(ListEndpointsParams(maxResults = 1))
        assertTrue(res.results.size <= 1)
    }

    @Test
    fun paginatedListFollowsNextToken(): Unit = runBlocking {
        live()
        val eps = portos.endpoints.list(ListEndpointsParams(maxResults = 2)).take(5).toList()
        println("listed ${eps.size} endpoint(s) in pages of 2")
    }

    @Test
    fun endpointQuery(): Unit = runBlocking {
        live()
        val lights = portos.endpoints.queryAll(EndpointFilter(type = "LIGHT"), pageSize = 5).take(5).toList()
        lights.forEach { assertEquals("LIGHT", it.type) }
        println("query matched ${lights.size} light(s) (first 5 max)")
    }

    @Test
    fun simulatorCreateControlDelete(): Unit = runBlocking {
        live()
        val name = "sdk-test-kotlin-" + (1..8).map { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")
        val sim = portos.simulators.create(UpsertSimulatorRequest(name = TypeValue("PLAIN", name), deviceType = UpsertSimulatorRequestDeviceType.LIGHT))
        try {
            assertEquals(name, sim.name.value)
            val endpointId = sim.associatedEndpointId ?: portos.endpoints.query(EndpointFilter(name = name)).firstOrNull()?.id
            assertNotNull(endpointId, "simulator endpoint id")
            for (msg in listOf(Power.turnOn(), Power.turnOff())) {
                val req = portos.control(endpointId, msg, wait = true)
                assertTrue(req.status.isFinal())
                println("${msg.name}: ${req.status}, ${req.results.size} result(s), ${req.errors.size} error(s)")
            }
            println("power attribute after turn-off: ${portos.readAttribute(endpointId, Power.Attributes.power)}")
        } finally {
            portos.simulators.delete(sim.id)
            println("deleted the test simulator")
        }
    }
}
