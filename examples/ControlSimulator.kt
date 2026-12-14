// Create a simulated light, turn it on and off, read its power state, and delete it.
//
//   PORTOS_TOKEN=... ./gradlew -q controlSimulator
package examples

import com.portoperatingsystem.portos.ApiException
import com.portoperatingsystem.portos.EndpointFilter
import com.portoperatingsystem.portos.PortOS
import com.portoperatingsystem.portos.auth.Credentials
import com.portoperatingsystem.portos.capabilities.Power
import com.portoperatingsystem.portos.models.TypeValue
import com.portoperatingsystem.portos.models.UpsertSimulatorRequest
import com.portoperatingsystem.portos.models.UpsertSimulatorRequestDeviceType
import kotlinx.coroutines.runBlocking

public fun main(): Unit = runBlocking {
    val credentials = Credentials.fromEnvironment() ?: error("set PORTOS_TOKEN (for example from `port auth token`)")
    val portos = PortOS(credentials, userAgent = "control-simulator-example")
    val name = "sdk-test-kotlin-example-" + (1..6).map { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")

    val sim = portos.simulators.create(UpsertSimulatorRequest(name = TypeValue("PLAIN", name), deviceType = UpsertSimulatorRequestDeviceType.LIGHT))
    println("created simulator $name")
    try {
        val endpointId = sim.associatedEndpointId
            ?: portos.endpoints.query(EndpointFilter(name = name)).firstOrNull()?.id
            ?: error("the simulator has no endpoint yet")
        for (msg in listOf(Power.turnOn(), Power.turnOff())) {
            // A durable message request; `wait` long-polls until it is final.
            val request = portos.control(endpointId, msg, wait = true)
            println("${msg.name}: ${request.status}")
            println("  power: ${portos.readAttribute(endpointId, Power.Attributes.power)?.value}")
        }
    } catch (e: ApiException) {
        System.err.println("${e.status} ${e.code}/${e.family}: ${e.message} (request ${e.requestId})")
        throw e
    } finally {
        portos.simulators.delete(sim.id) // reads the simulator's ETag for If-Match
        println("deleted simulator $name")
    }
}
