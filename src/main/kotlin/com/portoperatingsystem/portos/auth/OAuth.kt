package com.portoperatingsystem.portos.auth

import com.portoperatingsystem.portos.Clock
import com.portoperatingsystem.portos.HttpObserver
import com.portoperatingsystem.portos.HttpRequestEvent
import com.portoperatingsystem.portos.HttpResponseEvent
import com.portoperatingsystem.portos.OAUTH_AUTHORIZATION_URL
import com.portoperatingsystem.portos.OAUTH_TOKEN_URL
import com.portoperatingsystem.portos.PortosException
import com.portoperatingsystem.portos.PortosJson
import com.portoperatingsystem.portos.PortosNetworkException
import com.portoperatingsystem.portos.SystemClock
import com.portoperatingsystem.portos.defaultOkHttpClient
import com.portoperatingsystem.portos.redactHeaders
import com.portoperatingsystem.portos.sendRequest
import com.portoperatingsystem.portos.userAgent
import java.io.IOException
import java.net.URLEncoder
import java.security.SecureRandom
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.encodeUtf8

/** The Port OS OAuth endpoints. [DEFAULT] matches `/.well-known/oauth-authorization-server` on the auth host. */
public data class OAuthEndpoints(
    val issuer: String = "https://auth.portoperatingsystem.com",
    val authorizationEndpoint: String = OAUTH_AUTHORIZATION_URL,
    val tokenEndpoint: String = OAUTH_TOKEN_URL,
    val deviceAuthorizationEndpoint: String = "https://auth.portoperatingsystem.com/auth/device-authorization",
    val revocationEndpoint: String = "https://auth.portoperatingsystem.com/auth/revoke",
    val registrationEndpoint: String = "https://auth.portoperatingsystem.com/oauth/register",
) {
    public companion object {
        public val DEFAULT: OAuthEndpoints = OAuthEndpoints()
    }
}

/** How a client proves its identity at the token endpoint. */
public enum class ClientAuthMethod {
    /** A public client (mobile, browser, device): `client_id` in the body, no secret. */
    NONE,

    /** `client_id` and `client_secret` in the form body. */
    CLIENT_SECRET_POST,

    /** HTTP Basic with the form-encoded id and secret (RFC 6749 section 2.3.1). */
    CLIENT_SECRET_BASIC,
}

/** A token response. [toString] never prints the tokens. */
@Serializable
public data class TokenSet(
    val accessToken: String,
    /** `Bearer`, or `DPoP` when the token is bound to a key. */
    val tokenType: String = "Bearer",
    /** Lifetime in seconds from when it was issued, when the server said. */
    val expiresIn: Long? = null,
    /** Present for grants that refresh; rotates on every refresh. */
    val refreshToken: String? = null,
    val scope: String? = null,
) {
    override fun toString(): String = "TokenSet(tokenType=$tokenType, expiresIn=$expiresIn, scope=$scope, refreshToken=${if (refreshToken == null) "null" else "<redacted>"})"

    internal companion object {
        fun from(o: JsonObject): TokenSet {
            val expires = (o["expires_in"] as? JsonPrimitive)?.let { it.longOrNull ?: it.content.toDoubleOrNull()?.toLong() }
            return TokenSet(
                accessToken = o.str("access_token") ?: throw OAuthException("invalid_response", "the token response has no access_token", 200),
                tokenType = o.str("token_type") ?: "Bearer",
                expiresIn = expires,
                refreshToken = o.str("refresh_token"),
                scope = o.str("scope"),
            )
        }
    }
}

/**
 * A pending authorization-code + PKCE sign-in. Open [url] in a browser (Android: Custom Tabs), keep
 * this object (it is `@Serializable`, so it fits a `SavedStateHandle` across process death), then pass
 * the redirect URL to [OAuthClient.completeAuthorization].
 */
@Serializable
public data class AuthorizationRequest(
    val url: String,
    val state: String,
    val codeVerifier: String,
    val redirectUri: String,
) {
    override fun toString(): String = "AuthorizationRequest(url=$url, redirectUri=$redirectUri)"
}

/** The device-code grant's first step (RFC 8628): show [userCode] and [verificationUri] to the user. */
public data class DeviceAuthorization(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    /** The verification URL with the code filled in, for a QR code. */
    val verificationUriComplete: String?,
    /** Seconds until the device code expires. */
    val expiresIn: Long,
    /** Seconds to wait between polls. */
    val interval: Long,
) {
    override fun toString(): String = "DeviceAuthorization(userCode=$userCode, verificationUri=$verificationUri, expiresIn=$expiresIn)"
}

/** A dynamic client registration result (RFC 7591). */
public data class ClientRegistration(val clientId: String, val clientSecret: String?, val raw: JsonObject) {
    override fun toString(): String = "ClientRegistration(clientId=$clientId)"
}

/** An OAuth error response (`error`, `error_description`) or a flow failure such as a state mismatch. */
public class OAuthException(
    /** The OAuth error code: `invalid_grant`, `access_denied`, `expired_token`, `state_mismatch`, ... */
    public val error: String,
    public val description: String?,
    /** HTTP status; 0 when the error did not come from a response. */
    public val status: Int,
    public val requestId: String? = null,
) : PortosException(if (description.isNullOrEmpty()) error else "$error: $description")

/**
 * The OAuth flows against the Port OS authorization server: authorization code + PKCE, device code,
 * refresh, client credentials, revocation and registration. Token requests go through the same
 * [okHttpClient] as API calls, and carry a DPoP proof when [dpop] is set so the tokens are bound to its key.
 */
public class OAuthClient(
    public val clientId: String,
    private val clientSecret: String? = null,
    public val authMethod: ClientAuthMethod = if (clientSecret == null) ClientAuthMethod.NONE else ClientAuthMethod.CLIENT_SECRET_POST,
    public val endpoints: OAuthEndpoints = OAuthEndpoints.DEFAULT,
    /** Sent on token, device and authorization requests when set; self-registered device clients need [API_RESOURCE]. */
    public val resource: String? = null,
    public val dpop: DPoP? = null,
    private val okHttpClient: OkHttpClient = defaultOkHttpClient,
    public val clock: Clock = SystemClock,
    private val observer: HttpObserver? = null,
    private val random: SecureRandom = SecureRandom(),
) {
    init {
        require(authMethod == ClientAuthMethod.NONE || clientSecret != null) { "$authMethod needs a client secret" }
    }

    /**
     * Starts an authorization-code + PKCE (S256) sign-in. Open the returned [AuthorizationRequest.url]
     * in a browser; the server redirects to [redirectUri] with `code` and `state`.
     */
    public fun createAuthorizationRequest(
        redirectUri: String,
        scopes: List<String> = emptyList(),
        state: String = randomToken(16),
        extraParams: Map<String, String> = emptyMap(),
    ): AuthorizationRequest {
        val verifier = randomToken(32)
        val url = endpoints.authorizationEndpoint.toHttpUrl().newBuilder().apply {
            addQueryParameter("response_type", "code")
            addQueryParameter("client_id", clientId)
            addQueryParameter("redirect_uri", redirectUri)
            if (scopes.isNotEmpty()) addQueryParameter("scope", scopes.joinToString(" "))
            addQueryParameter("state", state)
            addQueryParameter("code_challenge", codeChallenge(verifier))
            addQueryParameter("code_challenge_method", "S256")
            resource?.let { addQueryParameter("resource", it) }
            extraParams.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build().toString()
        return AuthorizationRequest(url, state, verifier, redirectUri)
    }

    /**
     * Finishes a sign-in from the redirect URL (an Android deep link's `intent.data.toString()`): checks
     * `state`, surfaces an `error` redirect as [OAuthException], and exchanges the code.
     */
    public suspend fun completeAuthorization(request: AuthorizationRequest, redirectUrl: String): TokenSet {
        // java.net.URI, not HttpUrl: Android redirects often use a custom scheme (com.example.app:/callback).
        val query = (java.net.URI(redirectUrl).rawQuery ?: "").split('&').filter { it.isNotEmpty() }.associate {
            val k = it.substringBefore('=')
            val v = it.substringAfter('=', "")
            java.net.URLDecoder.decode(k, "UTF-8") to java.net.URLDecoder.decode(v, "UTF-8")
        }
        query["error"]?.let { throw OAuthException(it, query["error_description"], 0) }
        val code = query["code"] ?: throw OAuthException("invalid_request", "the redirect has no code", 0)
        return exchangeCode(code, query["state"], request)
    }

    /** Exchanges an authorization code after checking [returnedState] against the request's state. */
    public suspend fun exchangeCode(code: String, returnedState: String?, request: AuthorizationRequest): TokenSet {
        if (returnedState != request.state) throw OAuthException("state_mismatch", "the redirect state does not match the request", 0)
        return exchangeCode(code, request.codeVerifier, request.redirectUri)
    }

    /** Exchanges an authorization code with its PKCE verifier. */
    public suspend fun exchangeCode(code: String, codeVerifier: String, redirectUri: String): TokenSet =
        tokenRequest(
            listOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "redirect_uri" to redirectUri,
                "code_verifier" to codeVerifier,
            ),
        )

    /** Refreshes with a refresh token. Port OS rotates it: store the returned [TokenSet.refreshToken]. */
    public suspend fun refresh(refreshToken: String, scopes: List<String>? = null): TokenSet =
        tokenRequest(
            buildList {
                add("grant_type" to "refresh_token")
                add("refresh_token" to refreshToken)
                if (!scopes.isNullOrEmpty()) add("scope" to scopes.joinToString(" "))
            },
        )

    /** The client-credentials grant (needs a confidential client). */
    public suspend fun clientCredentials(scopes: List<String> = emptyList()): TokenSet {
        check(authMethod != ClientAuthMethod.NONE) { "client credentials need a client secret" }
        return tokenRequest(
            buildList {
                add("grant_type" to "client_credentials")
                if (scopes.isNotEmpty()) add("scope" to scopes.joinToString(" "))
            },
        )
    }

    /** Starts the device-code grant (RFC 8628). */
    public suspend fun startDeviceAuthorization(scopes: List<String> = emptyList()): DeviceAuthorization {
        val o = post(
            endpoints.deviceAuthorizationEndpoint,
            buildList {
                if (scopes.isNotEmpty()) add("scope" to scopes.joinToString(" "))
                resource?.let { add("resource" to it) }
            },
        )
        return DeviceAuthorization(
            deviceCode = o.str("device_code") ?: throw OAuthException("invalid_response", "no device_code", 200),
            userCode = o.str("user_code") ?: throw OAuthException("invalid_response", "no user_code", 200),
            verificationUri = o.str("verification_uri") ?: throw OAuthException("invalid_response", "no verification_uri", 200),
            verificationUriComplete = o.str("verification_uri_complete"),
            expiresIn = (o["expires_in"] as? JsonPrimitive)?.let { it.longOrNull ?: it.content.toLongOrNull() } ?: 600,
            interval = (o["interval"] as? JsonPrimitive)?.let { it.longOrNull ?: it.content.toLongOrNull() } ?: 5,
        )
    }

    /**
     * Polls the token endpoint until the user approves: waits `interval` between polls on the injected
     * clock, keeps going on `authorization_pending`, adds 5 s on `slow_down`, and throws
     * [OAuthException] on `access_denied`, `expired_token` or when the code's lifetime runs out.
     */
    public suspend fun pollDeviceToken(authorization: DeviceAuthorization): TokenSet {
        var interval = authorization.interval.coerceAtLeast(1)
        val deadline = clock.nowMillis() + authorization.expiresIn * 1000
        while (true) {
            clock.sleep(interval.seconds)
            if (clock.nowMillis() >= deadline) throw OAuthException("expired_token", "the device code expired before the user approved", 0)
            try {
                return tokenRequest(
                    listOf(
                        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                        "device_code" to authorization.deviceCode,
                    ),
                )
            } catch (e: OAuthException) {
                when (e.error) {
                    "authorization_pending" -> {}
                    "slow_down" -> interval += 5
                    else -> throw e
                }
            }
        }
    }

    /** Revokes an access or refresh token (sign-out). */
    public suspend fun revoke(token: String, tokenTypeHint: String? = null) {
        post(endpoints.revocationEndpoint, buildList {
            add("token" to token)
            tokenTypeHint?.let { add("token_type_hint" to it) }
        })
    }

    private suspend fun tokenRequest(form: List<Pair<String, String>>): TokenSet =
        TokenSet.from(post(endpoints.tokenEndpoint, if (resource != null) form + ("resource" to resource) else form))

    /** POSTs a form with client authentication, DPoP and one retry on `use_dpop_nonce`. */
    private suspend fun post(url: String, params: List<Pair<String, String>>): JsonObject {
        val fields = buildList {
            addAll(params)
            when (authMethod) {
                ClientAuthMethod.NONE -> add("client_id" to clientId)
                ClientAuthMethod.CLIENT_SECRET_POST -> {
                    add("client_id" to clientId)
                    add("client_secret" to clientSecret!!)
                }
                ClientAuthMethod.CLIENT_SECRET_BASIC -> {}
            }
        }
        var nonceRetried = false
        while (true) {
            val body = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
            val request = Request.Builder().url(url).post(body).apply {
                header("Accept", "application/json")
                header("User-Agent", userAgent(null))
                if (authMethod == ClientAuthMethod.CLIENT_SECRET_BASIC) header("Authorization", basic(clientId, clientSecret!!))
                dpop?.let { header("DPoP", it.proof("POST", url)) }
            }.build()
            val raw = send(okHttpClient, observer, clock, request, "oauth")
            dpop?.updateNonce(url, raw.headers)
            val o = parseObject(raw.text())
            if (raw.status in 200..299) return o ?: JsonObject(emptyMap())
            val error = o?.str("error") ?: "http_${raw.status}"
            if (error == "use_dpop_nonce" && dpop != null && !nonceRetried && raw.headers["DPoP-Nonce"] != null) {
                nonceRetried = true
                continue
            }
            throw OAuthException(error, o?.str("error_description"), raw.status, raw.headers["X-Request-ID"])
        }
    }

    private fun randomToken(bytes: Int): String = base64Url(ByteArray(bytes).also { random.nextBytes(it) })

    public companion object {
        /** The `resource` for the REST API. */
        public const val API_RESOURCE: String = "https://api.portoperatingsystem.com"

        /** The `resource` for the Port OS MCP server. */
        public const val MCP_RESOURCE: String = "https://api.portoperatingsystem.com/mcp"

        /** The PKCE S256 challenge for a verifier: base64url(SHA-256(verifier)) without padding. */
        public fun codeChallenge(verifier: String): String = verifier.encodeUtf8().sha256().base64Url().trimEnd('=')

        /** Reads `/.well-known/oauth-authorization-server` from [issuer]. */
        public suspend fun discover(
            issuer: String = OAuthEndpoints.DEFAULT.issuer,
            okHttpClient: OkHttpClient = defaultOkHttpClient,
        ): OAuthEndpoints {
            val url = issuer.trimEnd('/') + "/.well-known/oauth-authorization-server"
            val raw = send(okHttpClient, null, SystemClock, Request.Builder().url(url).header("Accept", "application/json").build(), "discovery")
            val o = parseObject(raw.text())
            if (raw.status !in 200..299 || o == null) throw OAuthException("discovery_failed", "GET $url returned HTTP ${raw.status}", raw.status)
            val d = OAuthEndpoints.DEFAULT
            return OAuthEndpoints(
                issuer = o.str("issuer") ?: issuer,
                authorizationEndpoint = o.str("authorization_endpoint") ?: d.authorizationEndpoint,
                tokenEndpoint = o.str("token_endpoint") ?: d.tokenEndpoint,
                deviceAuthorizationEndpoint = o.str("device_authorization_endpoint") ?: d.deviceAuthorizationEndpoint,
                revocationEndpoint = o.str("revocation_endpoint") ?: d.revocationEndpoint,
                registrationEndpoint = o.str("registration_endpoint") ?: d.registrationEndpoint,
            )
        }

        /**
         * Registers a public client (RFC 7591), e.g. a device that names the device-code grant:
         * `grantTypes = listOf("urn:ietf:params:oauth:grant-type:device_code", "refresh_token")`.
         */
        public suspend fun register(
            clientName: String,
            grantTypes: List<String>,
            scopes: List<String> = emptyList(),
            redirectUris: List<String> = emptyList(),
            tokenEndpointAuthMethod: String = "none",
            endpoints: OAuthEndpoints = OAuthEndpoints.DEFAULT,
            okHttpClient: OkHttpClient = defaultOkHttpClient,
        ): ClientRegistration {
            val body = buildJsonObject {
                put("client_name", clientName)
                put("token_endpoint_auth_method", tokenEndpointAuthMethod)
                putJsonArray("grant_types") { grantTypes.forEach { add(JsonPrimitive(it)) } }
                if (scopes.isNotEmpty()) put("scope", scopes.joinToString(" "))
                if (redirectUris.isNotEmpty()) put("redirect_uris", JsonArray(redirectUris.map { JsonPrimitive(it) }))
            }
            val request = Request.Builder().url(endpoints.registrationEndpoint)
                .header("Accept", "application/json")
                .header("User-Agent", userAgent(null))
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val raw = send(okHttpClient, null, SystemClock, request, "register")
            val o = parseObject(raw.text())
            if (raw.status !in 200..299 || o == null) {
                throw OAuthException(o?.str("error") ?: "http_${raw.status}", o?.str("error_description"), raw.status, raw.headers["X-Request-ID"])
            }
            return ClientRegistration(o.str("client_id") ?: throw OAuthException("invalid_response", "no client_id", raw.status), o.str("client_secret"), o)
        }

        /** `Basic base64(urlencode(id) ":" urlencode(secret))`, RFC 6749 section 2.3.1. */
        internal fun basic(id: String, secret: String): String {
            val enc = { s: String -> URLEncoder.encode(s, "UTF-8") }
            return "Basic " + "${enc(id)}:${enc(secret)}".encodeUtf8().base64()
        }

        private fun parseObject(text: String): JsonObject? = try {
            PortosJson.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        }

        private suspend fun send(client: OkHttpClient, observer: HttpObserver?, clock: Clock, request: Request, operationId: String) =
            run {
                val event = HttpRequestEvent(operationId, request.method, request.url.toString(), redactHeaders(request.headers), 1)
                observer?.onRequest(event)
                val start = clock.nowMillis()
                val raw = try {
                    client.sendRequest(request, 60_000)
                } catch (e: IOException) {
                    observer?.onFailure(event, e)
                    throw PortosNetworkException(operationId, e)
                }
                observer?.onResponse(HttpResponseEvent(event, raw.status, redactHeaders(raw.headers), clock.nowMillis() - start, raw.headers["X-Request-ID"]))
                raw
            }
    }
}
