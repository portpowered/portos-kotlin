import com.portoperatingsystem.portos.CONTRACT_VERSION
import com.portoperatingsystem.portos.PortOS
import com.portoperatingsystem.portos.PortosJson
import com.portoperatingsystem.portos.SDK_VERSION
import com.portoperatingsystem.portos.capabilities.CAPABILITIES
import com.portoperatingsystem.portos.capabilities.Power
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString

// Offline: builds a client and a capability message, and serializes it, without calling the API.
fun main() = runBlocking {
    val portos = PortOS("not-a-real-token")
    val turnOff = Power.turnOff()
    println("portos-kotlin $SDK_VERSION, contract $CONTRACT_VERSION, Kotlin ${KotlinVersion.CURRENT} at run time")
    println("${CAPABILITIES.size} capabilities; ${turnOff.namespace} ${turnOff.name} ${PortosJson.encodeToString(turnOff.body)}")
    println("client ready: ${portos.api::class.simpleName}")
}
