package com.example

// The README's snippets (all but the Android-only ones), compiled with the tests so they cannot rot.
// Nothing here runs.
import com.portoperatingsystem.portos.ApiException
import com.portoperatingsystem.portos.DEFAULT_BASE_URL
import com.portoperatingsystem.portos.EndpointFilter
import com.portoperatingsystem.portos.HttpObserver
import com.portoperatingsystem.portos.HttpResponseEvent
import com.portoperatingsystem.portos.PortOS
import com.portoperatingsystem.portos.RequestOptions
import com.portoperatingsystem.portos.RetryPolicy
import com.portoperatingsystem.portos.SystemClock
import com.portoperatingsystem.portos.Throttle
import com.portoperatingsystem.portos.api.GetEndpointParams
import com.portoperatingsystem.portos.api.ListEndpointsParams
import com.portoperatingsystem.portos.auth.ClientCredentials
import com.portoperatingsystem.portos.auth.Credentials
import com.portoperatingsystem.portos.auth.DPoP
import com.portoperatingsystem.portos.auth.OAuthClient
import com.portoperatingsystem.portos.auth.RefreshTokenCredentials
import com.portoperatingsystem.portos.auth.TokenSet
import com.portoperatingsystem.portos.capabilities.Brightness
import com.portoperatingsystem.portos.capabilities.Power
import com.portoperatingsystem.portos.models.BrightnessInterfaceSetBrightnessMessage
import com.portoperatingsystem.portos.models.Endpoint
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient

private object FirstCall {
    fun main() = runBlocking {
        val portos = PortOS(Credentials.static(System.getenv("PORTOS_TOKEN")))
        portos.endpoints.list().collect { println("${it.type} ${it.name.value} ${it.id}") }
        val lamp = portos.endpoints.query(EndpointFilter(type = "LIGHT", name = "Floor lamp")).firstOrNull()
        if (lamp != null) println(portos.control(lamp, Power.turnOff(), wait = true).status)
    }
}

private class Saved(val accessToken: String, val refreshToken: String, val expiresIn: Long)

private object Store {
    fun save(tokens: TokenSet) {}
    fun currentAccessToken(): String = ""
}

@Suppress("unused", "UNUSED_VARIABLE")
private suspend fun snippets(portos: PortOS, lamp: Endpoint, token: String, saved: Saved, tokens: TokenSet, deviceClientId: String) {
    val store = Store
    val tokenStore = Store

    val request = portos.control(lamp.id, Brightness.setBrightness(BrightnessInterfaceSetBrightnessMessage(brightness = 40)))
    val final = portos.waitForResult(request)
    val power = portos.readAttribute(lamp.id, Power.Attributes.power)

    val p1 = PortOS(Credentials.static(token))
    val fromEnv = PortOS(Credentials.fromEnvironment())
    val p2 = PortOS(Credentials.provider { tokenStore.currentAccessToken() })

    run {
        val oauth = OAuthClient(clientId = "your-client-id")
        val credentials = RefreshTokenCredentials(
            oauth,
            TokenSet(accessToken = saved.accessToken, refreshToken = saved.refreshToken, expiresIn = saved.expiresIn),
            onTokens = { tokens -> store.save(tokens) },
        )
        val portos = PortOS(credentials)
    }
    run {
        val oauth = OAuthClient(clientId = System.getenv("PORTOS_CLIENT_ID"), clientSecret = System.getenv("PORTOS_CLIENT_SECRET"))
        val portos = PortOS(ClientCredentials(oauth, scopes = listOf("endpoint:read", "message:send")))
    }
    run {
        val oauth = OAuthClient(clientId = deviceClientId, resource = OAuthClient.API_RESOURCE, dpop = DPoP())
        val authorization = oauth.startDeviceAuthorization(listOf("endpoint:read", "message:send"))
        println("Open ${authorization.verificationUri} and enter ${authorization.userCode}")
        val tokens = oauth.pollDeviceToken(authorization)
        val registration = OAuthClient.register(
            clientName = "Kitchen display",
            grantTypes = listOf("urn:ietf:params:oauth:grant-type:device_code", "refresh_token"),
            scopes = listOf("endpoint:read", "message:send"),
        )
        oauth.revoke(tokens.refreshToken!!, tokenTypeHint = "refresh_token")
    }
    run {
        val dpop = DPoP()
        val oauth = OAuthClient(clientId = "your-client-id", dpop = dpop)
        val portos = PortOS(RefreshTokenCredentials(oauth, tokens), dpop = dpop)
    }

    val page = portos.api.endpoints.listEndpoints(ListEndpointsParams(type = "LIGHT", maxResults = 10))
    portos.api.endpoints.listEndpointsAll(ListEndpointsParams(type = "LIGHT")).collect { println(it.id) }
    val sims = portos.api.endpointSimulators.listSimulators()

    try {
        portos.api.endpoints.getEndpoint(GetEndpointParams(id = "missing"))
    } catch (e: ApiException) {
        println("${e.status} ${e.code}/${e.family}: ${e.message} (request ${e.requestId})")
    }

    val observer = object : HttpObserver {
        override fun onResponse(event: HttpResponseEvent) =
            println("${event.request.operationId} ${event.status} ${event.durationMillis} ms ${event.requestId}")
    }
    val myObserver = observer
    val configured = PortOS(
        credentials = Credentials.static(token),
        baseUrl = DEFAULT_BASE_URL,
        okHttpClient = OkHttpClient(),
        retryPolicy = RetryPolicy(),
        timeout = 60.seconds,
        throttle = Throttle(maxConcurrent = 4, requestsPerSecond = 10.0),
        clock = SystemClock,
        observer = myObserver,
        userAgent = "my-app/1.2",
        defaultHeaders = mapOf("X-Team" to "home"),
    )
    portos.api.endpoints.listEndpoints(
        options = RequestOptions(
            timeout = 5.seconds,
            maxAttempts = 1,
            headers = mapOf("X-Debug" to "1"),
            onResponse = { status, headers -> println("$status ${headers["ETag"]}") },
        ),
    )
    portos.control(lamp.id, Power.turnOn(), options = RequestOptions(idempotencyKey = "turn-on-2026-12-13"))
}
