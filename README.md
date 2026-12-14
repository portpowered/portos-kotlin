# Port OS Kotlin SDK

[![Maven Central](https://img.shields.io/maven-central/v/com.portoperatingsystem/portos)](https://central.sonatype.com/artifact/com.portoperatingsystem/portos)
[![JitPack](https://jitpack.io/v/portpowered/portos-kotlin.svg)](https://jitpack.io/#portpowered/portos-kotlin)

Kotlin SDK for the [Port OS](https://portoperatingsystem.com) API, for the JVM and Android.

- Suspend functions for every call, and `Flow`s for paginated lists.
- Built on OkHttp 4, kotlinx-serialization and kotlinx-coroutines. Compiled for Java 11 bytecode and the Java 11 API
  (no `java.net.http`, no `java.time`), so it runs on Android (OkHttp 4 needs API 21+) as well as any JVM.
- Generated from the Port OS contract by [portos-sdkgen](https://github.com/portpowered/portos-sdkgen), with a small
  hand-written runtime and wrapper.

## Install

From Maven Central:

```kotlin
// build.gradle.kts
dependencies {
    implementation("com.portoperatingsystem:portos:0.1.1")
}
```

From JitPack, which builds any tag from this repository:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://jitpack.io")
    }
}

// build.gradle.kts
dependencies {
    implementation("com.github.portpowered:portos-kotlin:v0.1.1")
}
```

### Requirements

- **Kotlin 2.0 or later** in the consuming project (JVM or Android). The library is compiled with language and API
  version 2.0 and depends on kotlin-stdlib 2.0.21, kotlinx-serialization 1.7.3 and kotlinx-coroutines 1.9.0, so it
  never raises your stdlib or forces a newer compiler. Newer versions of those libraries in your app are fine.
  CI checks this with [`consumer-check/`](consumer-check), an app on Kotlin 2.0.21.
- **Java 11** or later, or **Android API 21** or later.
- Version 0.1.0 needed Kotlin 2.4 or later; use 0.1.1 or later on older compilers.

## First call

```kotlin
import com.portoperatingsystem.portos.EndpointFilter
import com.portoperatingsystem.portos.PortOS
import com.portoperatingsystem.portos.auth.Credentials
import com.portoperatingsystem.portos.capabilities.Power
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val portos = PortOS(Credentials.static(System.getenv("PORTOS_TOKEN")))
    portos.endpoints.list().collect { println("${it.type} ${it.name.value} ${it.id}") }
    val lamp = portos.endpoints.query(EndpointFilter(type = "LIGHT", name = "Floor lamp")).firstOrNull()
    if (lamp != null) println(portos.control(lamp, Power.turnOff(), wait = true).status)
}
```

`port auth token` prints a token for scripts. Applications sign in with one of the flows under
[Authentication](#authentication).

## Control

`portos.control(endpoint, message)` sends a capability message as a durable message request
(`POST /message-requests`). The request carries an Idempotency-Key, so a retry attaches to the same request and does
not send the command twice.

```kotlin
val request = portos.control(lamp.id, Brightness.setBrightness(BrightnessInterfaceSetBrightnessMessage(brightness = 40)))
val final = portos.waitForResult(request)           // ETag long poll until it is not QUEUED or IN_PROGRESS
val power = portos.readAttribute(lamp.id, Power.Attributes.power)  // asks the device for a fresh value
```

- `wait = true` on `control` waits for the final status.
- `responseType` chooses `SYNC`, `FIRE_FORGET` or `AUTO`.
- `routeId` picks one provider route of the endpoint.
- A status is final when `status.isFinal()` is true.

## Authentication

Every client takes one `Credentials`. It asks `token()` before each request, and after a 401 it calls
`invalidate(token)` and retries the request once with a new token. Each built-in flow below implements it.

Every OAuth flow lives on `OAuthClient`. Its endpoints default to the Port OS authorization server; read them from
discovery with `OAuthClient.discover()`.

### Static token

```kotlin
val portos = PortOS(Credentials.static(token))       // or PortOS(token)
val fromEnv = PortOS(Credentials.fromEnvironment())  // reads PORTOS_TOKEN
```

### Your own token store

```kotlin
val portos = PortOS(Credentials.provider { tokenStore.currentAccessToken() })
```

### Refresh token

`RefreshTokenCredentials` refreshes 60 seconds before `expires_in` runs out and after a 401. Concurrent requests
share one refresh. Port OS rotates refresh tokens, so save every new set in `onTokens`:

```kotlin
val oauth = OAuthClient(clientId = "your-client-id")
val credentials = RefreshTokenCredentials(
    oauth,
    TokenSet(accessToken = saved.accessToken, refreshToken = saved.refreshToken, expiresIn = saved.expiresIn),
    onTokens = { tokens -> store.save(tokens) },
)
val portos = PortOS(credentials)
```

### Client credentials (servers)

```kotlin
val oauth = OAuthClient(clientId = System.getenv("PORTOS_CLIENT_ID"), clientSecret = System.getenv("PORTOS_CLIENT_SECRET"))
val portos = PortOS(ClientCredentials(oauth, scopes = listOf("endpoint:read", "message:send")))
```

By default the secret goes in the form body. Pass `authMethod = ClientAuthMethod.CLIENT_SECRET_BASIC` to send it
with HTTP Basic instead. Each token is reused until 60 seconds before it expires.

### Authorization code + PKCE (Android with Custom Tabs)

`createAuthorizationRequest` returns the URL to open, plus the `state` and `codeVerifier` to keep. The class is
`@Serializable`, so it survives process death in a `SavedStateHandle`. `completeAuthorization` checks `state`,
exchanges the code and returns tokens. Public clients send no secret.

```kotlin
val dpop = DPoP()  // optional; binds the tokens to a key (see DPoP below)
val oauth = OAuthClient(clientId = "your-client-id", dpop = dpop)

// 1. Start: open the authorization page in a Custom Tab.
val request = oauth.createAuthorizationRequest(
    redirectUri = "com.example.app:/oauth/callback",
    scopes = listOf("endpoint:read", "message:send"),
)
savedStateHandle["portos-auth"] = Json.encodeToString(AuthorizationRequest.serializer(), request)
CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(request.url))

// 2. The activity with an intent filter for com.example.app:/oauth/callback receives the redirect.
val tokens = oauth.completeAuthorization(request, intent.data.toString())
val portos = PortOS(RefreshTokenCredentials(oauth, tokens, onTokens = ::save), dpop = dpop)
```

### Device code (TVs and headless devices)

```kotlin
val oauth = OAuthClient(clientId = deviceClientId, resource = OAuthClient.API_RESOURCE, dpop = DPoP())
val authorization = oauth.startDeviceAuthorization(listOf("endpoint:read", "message:send"))
println("Open ${authorization.verificationUri} and enter ${authorization.userCode}")
val tokens = oauth.pollDeviceToken(authorization)  // handles authorization_pending, slow_down, expired_token
```

A device can register its own public client first:

```kotlin
val registration = OAuthClient.register(
    clientName = "Kitchen display",
    grantTypes = listOf("urn:ietf:params:oauth:grant-type:device_code", "refresh_token"),
    scopes = listOf("endpoint:read", "message:send"),
)
```

### Sign out (revocation)

```kotlin
oauth.revoke(tokens.refreshToken!!, tokenTypeHint = "refresh_token")
```

### DPoP (proof of possession)

With a `DPoP` on the `OAuthClient`, every token request carries a proof, and Port OS binds the tokens to the key
(`token_type: DPoP`). Give the same `DPoP` to `PortOS`. It then sends `Authorization: DPoP <token>` plus a fresh
proof on each request. The proof has `htm`, `htu`, `iat`, `jti` and `ath` (and `nonce` once the server sends one).
The client keeps the server's `DPoP-Nonce` and retries once on `use_dpop_nonce`.

```kotlin
val dpop = DPoP()  // a new in-memory P-256 key
val oauth = OAuthClient(clientId = "your-client-id", dpop = dpop)
val portos = PortOS(RefreshTokenCredentials(oauth, tokens), dpop = dpop)
```

`DPoP()` keeps its key in memory only. To keep the key across restarts without exposing it, use a non-extractable
Android Keystore key, or implement `DPoPKey` for any other signer:

```kotlin
val spec = KeyGenParameterSpec.Builder("portos-dpop", KeyProperties.PURPOSE_SIGN)
    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
    .setDigests(KeyProperties.DIGEST_SHA256)
    .build()
val keyPair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
    .apply { initialize(spec) }
    .generateKeyPair()
val dpop = DPoP(DPoPKey.fromKeyPair(keyPair))

// Later runs: load the same key.
val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
val entry = ks.getEntry("portos-dpop", null) as KeyStore.PrivateKeyEntry
val sameDpop = DPoP(DPoPKey.fromKeyPair(KeyPair(entry.certificate.publicKey, entry.privateKey)))
```

The SDK never logs tokens, secrets, private keys or proofs. `toString()` on token types redacts them, and the hooks
receive `Authorization` and `DPoP` already redacted.

## Calls

Every operation is under `portos.api`, grouped by tag. Each method is named after its `operationId`:

```kotlin
val page = portos.api.endpoints.listEndpoints(ListEndpointsParams(type = "LIGHT", maxResults = 10))
portos.api.endpoints.listEndpointsAll(ListEndpointsParams(type = "LIGHT")).collect { println(it.id) }  // every page
val sims = portos.api.endpointSimulators.listSimulators()
```

Path, query and header parameters go in a `<OperationId>Params` data class, and the body is a model. Every method
ends with an optional `RequestOptions`. Paginated operations also have `<operationId>All`, a cold `Flow` of the items
that fetches the next page as you collect.

## Errors

A non-2xx response throws `ApiException`:

```kotlin
try {
    portos.api.endpoints.getEndpoint(GetEndpointParams(id = "missing"))
} catch (e: ApiException) {
    println("${e.status} ${e.code}/${e.family}: ${e.message} (request ${e.requestId})")
}
```

- `ApiException` has `code` and `family` (see `ERROR_CODES` and `ERROR_FAMILIES`), plus `details`, `errors`, `body`,
  `operationId` and the server's `requestId`.
- `OAuthException` reports an OAuth error (`error`, `description`).
- `PortosTimeoutException` and `PortosNetworkException` report failures that never got a response.
- All of them extend `PortosException`.

## Configuration

Every setting has a default; pass only what you change:

```kotlin
val portos = PortOS(
    credentials = Credentials.static(token),
    baseUrl = DEFAULT_BASE_URL,             // https://api.portoperatingsystem.com
    okHttpClient = OkHttpClient(),          // interceptors, proxies, certificate pinning, MockWebServer
    retryPolicy = RetryPolicy(),            // see below
    timeout = 60.seconds,                   // per attempt
    throttle = Throttle(maxConcurrent = 4, requestsPerSecond = 10.0),  // default: off
    clock = SystemClock,                    // inject a fake in tests
    observer = myObserver,                  // logging and metrics hooks
    userAgent = "my-app/1.2",               // appended to portos-kotlin/<version> contract/<version>
    defaultHeaders = mapOf("X-Team" to "home"),
)
```

### Retries

`RetryPolicy()` defaults to 3 attempts, a 500 ms first backoff doubling up to 8 s with jitter, and retries 429, 502,
503 and 504. It also retries network errors and timeouts. It waits out `Retry-After` up to 60 s; a longer
`Retry-After` throws instead.

A request is retried only when it is idempotent (GET, PUT, DELETE) or carries an Idempotency-Key. Every write gets
a random key that is kept across its retries. Pass `RetryPolicy.NONE` to turn retries off.

### Throttling

`Throttle(maxConcurrent, requestsPerSecond, burst)` caps the requests in flight and how often they start (a token
bucket). It is off by default.

### Per-request options

```kotlin
portos.api.endpoints.listEndpoints(
    options = RequestOptions(
        timeout = 5.seconds,
        maxAttempts = 1,
        headers = mapOf("X-Debug" to "1"),
        onResponse = { status, headers -> println("$status ${headers["ETag"]}") },
    ),
)
portos.control(lamp.id, Power.turnOn(), options = RequestOptions(idempotencyKey = "turn-on-2026-12-13"))
```

### Hooks and request ids

An `HttpObserver` sees every attempt (`onRequest`, `onResponse`, `onFailure`) with the operation id, URL, redacted
headers, status, duration and the server's `X-Request-ID`. Bodies are never passed.

```kotlin
val observer = object : HttpObserver {
    override fun onResponse(event: HttpResponseEvent) =
        println("${event.request.operationId} ${event.status} ${event.durationMillis} ms ${event.requestId}")
}
```

### Injecting OkHttp

The API calls and every OAuth call use the `OkHttpClient` you pass, so one interceptor sees all traffic, token
requests included. Give the same client to `OAuthClient(okHttpClient = ...)`. To replace the transport entirely,
pass `transport` (any `RequestExecutor`).

## Testing your integration

Point the client at OkHttp's `MockWebServer`, assert what your code sent, and inject a fake `Clock` so retries do
not wait. This file is
[a test in this repository](src/test/kotlin/com/example/IntegrationTest.kt), so the snippet stays correct:

```kotlin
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
```

Add `testImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")` to use it. To fake OAuth too, point
`OAuthEndpoints` at the same server. You can also skip HTTP entirely by passing your own `RequestExecutor` as
`transport`.

## Capabilities

Each capability interface is a generated object, with one builder per message it accepts:

- `Power.turnOff()` returns a `CapabilityMessage` whose JSON is
  `{"header":{"namespace":"port1/systems/zero/capability-interfaces/power","name":"turn-off","version":"1.0"},"body":{}}`.
- `Power.Attributes.power` reads and decodes the `power` attribute: `portos.readAttribute(endpoint, Power.Attributes.power)`.
- When an interface has several versions, the bare name (`Power`) is the newest; each version is also available as
  `PowerV1_0` and so on.
- `CAPABILITIES["power@1.0"]` looks up an interface by name and version.

## Naming rules

- Each schema becomes a `@Serializable` data class with the schema's name, PascalCased when the name is not an
  identifier (`Configuration-2` becomes `Configuration2`).
- A name that would shadow a Kotlin default import, a kotlinx type or a runtime class gets a `Model` suffix: `Error`
  becomes `ErrorModel`.
- Properties are camelCased (`device_type` becomes `deviceType`, with `@SerialName` keeping the wire name).
  Optional fields are nullable and default to null. Unknown JSON fields are ignored.
- Enums are open: `PowerState("ON")` is a value class, and the known values are constants (`PowerState.ON`). A value
  this SDK does not know round-trips unchanged; `isKnown` tells the two apart.
- Unions are sealed interfaces with a wrapper class per variant and `Unknown(json)` for variants this SDK does not
  know. The two capability envelope unions cannot be told apart by shape, so they keep raw JSON: build one with
  `CapabilityRequestMessage.of(value)` and read it with `decode<T>()`.
- Operation methods are the `operationId` (`listEndpoints`). Parameter classes are `<OperationId>Params`, with
  camelCased names (`Idempotency-Key` becomes `idempotencyKey`).
- Kotlin keywords used as names are escaped with backticks.

## Develop

```sh
./gradlew build                     # compile (Java 11 target), unit tests (MockWebServer, fake clock), examples
./gradlew publishToMavenLocal && (cd consumer-check && ./gradlew run)   # an app on Kotlin 2.0.21 uses the artifact
scripts/generate.sh                 # regenerate src/generated/ from contract.json (needs Go and bash)
PORTOS_ACCESS_TOKEN=... ./gradlew test --tests '*LiveTest'   # live tests; skipped without a token
PORTOS_TOKEN=... ./gradlew -q listEndpoints                  # examples/ListEndpoints.kt
PORTOS_TOKEN=... ./gradlew -q controlSimulator               # examples/ControlSimulator.kt
```

Do not edit `src/generated/`. [portos-sdkgen](https://github.com/portpowered/portos-sdkgen) writes it from the
`@portpowered/reference-data` release that [`contract.json`](contract.json) names, using the generator version
pinned there, and CI fails if the two differ. `PORTOS_SDKGEN=../portos-sdkgen scripts/generate.sh` uses a local
generator checkout. A daily workflow proposes newer contract releases; see [RELEASING.md](RELEASING.md).

## License

Apache-2.0
