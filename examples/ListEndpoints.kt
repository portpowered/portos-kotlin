// List the endpoints the token can see, with their capability interfaces.
//
//   PORTOS_TOKEN=... ./gradlew -q listEndpoints
package examples

import com.portoperatingsystem.portos.PortOS
import com.portoperatingsystem.portos.api.ListEndpointsParams
import com.portoperatingsystem.portos.auth.Credentials
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking

public fun main(): Unit = runBlocking {
    val credentials = Credentials.fromEnvironment() ?: error("set PORTOS_TOKEN (for example from `port auth token`)")
    val portos = PortOS(credentials, userAgent = "list-endpoints-example")
    portos.endpoints.list(ListEndpointsParams(maxResults = 50)).collect { ep ->
        val interfaces = ep.interfaces.joinToString(", ") { it.name }
        println("${ep.name.value} [${ep.type}] ${ep.id}  $interfaces")
    }
}
