package com.portoperatingsystem.portos.auth

import com.portoperatingsystem.portos.FakeClock
import com.portoperatingsystem.portos.PortOS
import com.portoperatingsystem.portos.baseUrl
import com.portoperatingsystem.portos.json
import com.portoperatingsystem.portos.withServer
import java.math.BigInteger
import java.net.URLDecoder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8

class AuthTest {
    private fun endpoints(server: MockWebServer) = OAuthEndpoints(
        issuer = server.baseUrl(),
        authorizationEndpoint = server.baseUrl() + "/oauth/authorize",
        tokenEndpoint = server.baseUrl() + "/auth/token",
        deviceAuthorizationEndpoint = server.baseUrl() + "/auth/device-authorization",
        revocationEndpoint = server.baseUrl() + "/auth/revoke",
        registrationEndpoint = server.baseUrl() + "/oauth/register",
    )

    private fun form(req: RecordedRequest): Map<String, String> =
        req.body.readUtf8().split('&').filter { it.isNotEmpty() }.associate {
            val (k, v) = it.split('=', limit = 2)
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }

    private fun tokenJson(access: String, refresh: String? = null, type: String = "Bearer", expiresIn: String = "3600") =
        json("""{"access_token":"$access","token_type":"$type","expires_in":$expiresIn${refresh?.let { ""","refresh_token":"$it"""" } ?: ""}}""")

    @Test
    fun pkceRequestUsesS256AndCompletionChecksState(): Unit = withServer { server ->
        val oauth = OAuthClient("app-1", endpoints = endpoints(server))
        val req = oauth.createAuthorizationRequest("com.example.app:/callback", listOf("endpoint:read"))
        val url = req.url.toHttpUrl()
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals(req.codeVerifier.encodeUtf8().sha256().base64Url().trimEnd('='), url.queryParameter("code_challenge"))
        assertEquals(req.state, url.queryParameter("state"))
        assertTrue(req.codeVerifier.length >= 43)

        val bad = assertFailsWith<OAuthException> { runBlocking { oauth.completeAuthorization(req, "com.example.app:/callback?code=c1&state=wrong") } }
        assertEquals("state_mismatch", bad.error)
        assertEquals(0, server.requestCount, "no exchange on a state mismatch")

        server.enqueue(tokenJson("at-1", "rt-1"))
        val tokens = runBlocking { oauth.completeAuthorization(req, "com.example.app:/callback?code=c1&state=${req.state}") }
        assertEquals("at-1", tokens.accessToken)
        val body = form(server.takeRequest())
        assertEquals(
            mapOf(
                "grant_type" to "authorization_code", "code" to "c1", "redirect_uri" to "com.example.app:/callback",
                "code_verifier" to req.codeVerifier, "client_id" to "app-1",
            ),
            body,
        )
    }

    @Test
    fun refreshIsSingleFlightAndRotates(): Unit = withServer { server ->
        server.enqueue(tokenJson("at-2", "rt-2"))
        val clock = FakeClock()
        val oauth = OAuthClient("app-1", endpoints = endpoints(server), clock = clock)
        val saved = mutableListOf<TokenSet>()
        val creds = RefreshTokenCredentials(oauth, TokenSet("at-1", expiresIn = 3600, refreshToken = "rt-1"), onTokens = { saved += it })
        runBlocking { assertEquals("at-1", creds.token().value) }
        clock.now += 3550_000 // inside the 60 s skew
        val tokens = runBlocking { (1..10).map { async { creds.token().value } }.awaitAll() }
        assertEquals(List(10) { "at-2" }, tokens)
        assertEquals(1, server.requestCount, "one refresh for ten waiting requests")
        assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to "rt-1", "client_id" to "app-1"), form(server.takeRequest()))
        assertEquals(listOf("rt-2"), saved.map { it.refreshToken })
        assertEquals("rt-2", creds.tokens.refreshToken)

        // A 401 marks the token stale; the next request refreshes with the rotated token.
        server.enqueue(tokenJson("at-3", "rt-3"))
        runBlocking {
            creds.invalidate(AccessToken("at-2"))
            assertEquals("at-3", creds.token().value)
        }
        assertEquals("rt-2", form(server.takeRequest())["refresh_token"])
    }

    @Test
    fun clientCredentialsBasicVersusBody(): Unit = withServer { server ->
        server.enqueue(tokenJson("at-b", expiresIn = "\"86400\""))
        server.enqueue(tokenJson("at-p"))
        val basic = OAuthClient("port1/systems/zero/oauth-clients/a b", "s:cret", ClientAuthMethod.CLIENT_SECRET_BASIC, endpoints(server))
        val post = OAuthClient("client-2", "secret-2", endpoints = endpoints(server))
        val b = runBlocking { basic.clientCredentials(listOf("endpoint:read")) }
        assertEquals(86400L, b.expiresIn, "expires_in may arrive as a string")
        val r1 = server.takeRequest()
        val expected = "port1%2Fsystems%2Fzero%2Foauth-clients%2Fa+b:s%3Acret".encodeUtf8().base64()
        assertEquals("Basic $expected", r1.getHeader("Authorization"))
        assertEquals(mapOf("grant_type" to "client_credentials", "scope" to "endpoint:read"), form(r1))

        runBlocking { post.clientCredentials() }
        val r2 = server.takeRequest()
        assertNull(r2.getHeader("Authorization"))
        assertEquals(mapOf("grant_type" to "client_credentials", "client_id" to "client-2", "client_secret" to "secret-2"), form(r2))
    }

    @Test
    fun clientCredentialsCachesUntilExpiry(): Unit = withServer { server ->
        server.enqueue(tokenJson("at-1", expiresIn = "120"))
        server.enqueue(tokenJson("at-2", expiresIn = "120"))
        val clock = FakeClock()
        val creds = ClientCredentials(OAuthClient("c", "s", endpoints = endpoints(server), clock = clock))
        runBlocking {
            assertEquals("at-1", creds.token().value)
            assertEquals("at-1", creds.token().value)
            clock.now += 61_000
            assertEquals("at-2", creds.token().value)
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun deviceCodePollsWithSlowDownOnTheFakeClock(): Unit = withServer { server ->
        server.enqueue(json("""{"device_code":"dc","user_code":"ABCD-EFGH","verification_uri":"https://auth.example/device","expires_in":600,"interval":5}"""))
        server.enqueue(json("""{"error":"authorization_pending"}""", 400))
        server.enqueue(json("""{"error":"slow_down"}""", 400))
        server.enqueue(json("""{"error":"authorization_pending"}""", 400))
        server.enqueue(tokenJson("at-d", "rt-d"))
        val clock = FakeClock()
        val oauth = OAuthClient("tv-1", endpoints = endpoints(server), clock = clock, resource = OAuthClient.API_RESOURCE)
        val auth = runBlocking { oauth.startDeviceAuthorization(listOf("endpoint:read")) }
        assertEquals("ABCD-EFGH", auth.userCode)
        val tokens = runBlocking { oauth.pollDeviceToken(auth) }
        assertEquals("at-d", tokens.accessToken)
        assertEquals(listOf(5.seconds, 5.seconds, 10.seconds, 10.seconds), clock.sleeps)
        assertEquals(
            mapOf("scope" to "endpoint:read", "resource" to OAuthClient.API_RESOURCE, "client_id" to "tv-1"),
            form(server.takeRequest()),
        )
        assertEquals("urn:ietf:params:oauth:grant-type:device_code", form(server.takeRequest())["grant_type"])
    }

    @Test
    fun deviceCodeStopsOnDenialAndExpiry(): Unit = withServer { server ->
        server.enqueue(json("""{"error":"access_denied","error_description":"the user said no"}""", 400))
        val clock = FakeClock()
        val oauth = OAuthClient("tv-1", endpoints = endpoints(server), clock = clock)
        val e = assertFailsWith<OAuthException> { runBlocking { oauth.pollDeviceToken(DeviceAuthorization("dc", "U", "https://x", null, 600, 5)) } }
        assertEquals("access_denied", e.error)
        val expired = assertFailsWith<OAuthException> { runBlocking { oauth.pollDeviceToken(DeviceAuthorization("dc", "U", "https://x", null, 3, 5)) } }
        assertEquals("expired_token", expired.error)
    }

    @Test
    fun revokeSendsTheToken(): Unit = withServer { server ->
        server.enqueue(MockResponse().setResponseCode(200))
        runBlocking { OAuthClient("app-1", endpoints = endpoints(server)).revoke("rt-1", "refresh_token") }
        val req = server.takeRequest()
        assertEquals("/auth/revoke", req.path)
        assertEquals(mapOf("token" to "rt-1", "token_type_hint" to "refresh_token", "client_id" to "app-1"), form(req))
    }

    @Test
    fun dpopProofVerifiesAndCarriesTheClaims() {
        val clock = FakeClock()
        val dpop = DPoP(clock = clock)
        val proof = dpop.proof("get", "https://api.example.com/endpoints?type=LIGHT#x", accessToken = "at-1")
        val (header, claims) = verify(proof)
        assertEquals("dpop+jwt", header.str("typ"))
        assertEquals("ES256", header.str("alg"))
        assertEquals("GET", claims.str("htm"))
        assertEquals("https://api.example.com/endpoints", claims.str("htu"))
        assertEquals(clock.now / 1000, claims["iat"]!!.jsonPrimitive.long)
        assertEquals("at-1".encodeUtf8().sha256().base64Url().trimEnd('='), claims.str("ath"))
        val other = verify(dpop.proof("GET", "https://api.example.com/endpoints")).second
        assertNotEquals(claims.str("jti"), other.str("jti"))
        assertNull(other.str("ath"), "token requests carry no ath")
    }

    @Test
    fun jcaKeyPairsSignToo() {
        val gen = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val dpop = DPoP(DPoPKey.fromKeyPair(gen.generateKeyPair()))
        verify(dpop.proof("POST", "https://auth.example/auth/token"))
    }

    @Test
    fun dpopTokenRequestRetriesOnceWithTheServerNonce(): Unit = withServer { server ->
        server.enqueue(json("""{"error":"use_dpop_nonce"}""", 400).setHeader("DPoP-Nonce", "n-1"))
        server.enqueue(tokenJson("at-dpop", "rt-dpop", type = "DPoP"))
        val dpop = DPoP(clock = FakeClock())
        val oauth = OAuthClient("app-1", endpoints = endpoints(server), dpop = dpop)
        val tokens = runBlocking { oauth.refresh("rt-0") }
        assertEquals("DPoP", tokens.tokenType)
        assertNull(verify(server.takeRequest().getHeader("DPoP")!!).second.str("nonce"))
        assertEquals("n-1", verify(server.takeRequest().getHeader("DPoP")!!).second.str("nonce"))
    }

    @Test
    fun dpopResourceRequestsAndNonceChallenge(): Unit = withServer { server ->
        server.enqueue(json("{}", 401).setHeader("WWW-Authenticate", "DPoP error=\"use_dpop_nonce\"").setHeader("DPoP-Nonce", "rn-1"))
        server.enqueue(json("""{"results":[]}"""))
        val dpop = DPoP(clock = FakeClock())
        val portos = PortOS(credentials = Credentials.static("at-9", type = "DPoP"), baseUrl = server.baseUrl(), dpop = dpop, clock = FakeClock())
        runBlocking { portos.api.endpoints.listEndpoints() }
        val first = server.takeRequest()
        assertEquals("DPoP at-9", first.getHeader("Authorization"))
        val (_, c1) = verify(first.getHeader("DPoP")!!)
        assertEquals(server.baseUrl() + "/endpoints", c1.str("htu"))
        assertEquals("at-9".encodeUtf8().sha256().base64Url().trimEnd('='), c1.str("ath"))
        assertEquals("rn-1", verify(server.takeRequest().getHeader("DPoP")!!).second.str("nonce"))
    }

    @Test
    fun theInjectedOkHttpClientSeesTokenRequestsToo(): Unit = withServer { server ->
        server.enqueue(tokenJson("at-1", expiresIn = "3600"))
        server.enqueue(json("""{"results":[]}"""))
        val seen = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain -> seen += chain.request().url.encodedPath; chain.proceed(chain.request()) }).build()
        val oauth = OAuthClient("c", "s", endpoints = endpoints(server), okHttpClient = http)
        val portos = PortOS(credentials = ClientCredentials(oauth), baseUrl = server.baseUrl(), okHttpClient = http, clock = FakeClock())
        runBlocking { portos.api.endpoints.listEndpoints() }
        assertEquals(listOf("/auth/token", "/endpoints"), seen)
    }

    @Test
    fun secretsNeverPrint() {
        val t = TokenSet("at-secret", refreshToken = "rt-secret")
        assertTrue("secret" !in t.toString())
        assertTrue("secret" !in AccessToken("at-secret").toString())
        assertTrue("secret" !in StaticToken("at-secret").toString())
    }

    /** Verifies a DPoP proof's ES256 signature with its own JWK and returns header and claims. */
    private fun verify(jwt: String): Pair<JsonObject, JsonObject> {
        val parts = jwt.split('.')
        assertEquals(3, parts.size)
        fun b64(s: String) = s.decodeBase64() ?: error("bad base64url")
        val header = com.portoperatingsystem.portos.PortosJson.parseToJsonElement(b64(parts[0]).utf8()).jsonObject
        val claims = com.portoperatingsystem.portos.PortosJson.parseToJsonElement(b64(parts[1]).utf8()).jsonObject
        val jwk = header["jwk"]!!.jsonObject
        assertEquals("EC", jwk.str("kty"))
        assertEquals("P-256", jwk.str("crv"))
        val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
        val point = ECPoint(BigInteger(1, b64(jwk.str("x")!!).toByteArray()), BigInteger(1, b64(jwk.str("y")!!).toByteArray()))
        val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(key)
            update("${parts[0]}.${parts[1]}".toByteArray())
        }
        val raw = b64(parts[2]).toByteArray()
        assertEquals(64, raw.size, "JOSE R||S signature")
        assertTrue(sig.verify(joseToDer(raw)), "signature verifies with the proof's JWK")
        return header to claims
    }
}
