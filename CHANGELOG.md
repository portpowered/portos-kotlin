# Changelog

## 0.1.1

### Fixed

- Apps on Kotlin 2.0 to 2.3 can use the SDK. 0.1.0 depended on kotlin-stdlib 2.5.0, which older compilers reject with
  "can read versions up to ...". The library now compiles with language and API version 2.0 (Kotlin 2.3.21 compiler)
  and depends on kotlin-stdlib 2.0.21, kotlinx-serialization-json 1.7.3 and kotlinx-coroutines-core 1.9.0. Kotlin 2.0
  is the minimum consumer version; CI compiles and runs an app on Kotlin 2.0.21 against the published artifact.

## 0.1.0

First release, generated from `@portpowered/reference-data` 0.5.28.

### Added

- Every Port OS operation is a suspend function under `PortOS.api`. Paginated operations also have
  `<operationId>All`, which returns a `Flow`.
- The `PortOS` wrapper covers the common tasks:
  - `endpoints.list`, `query` and `get`;
  - `control` (with `wait`), `waitForResult` (ETag long poll) and `readAttribute`;
  - `subscriptions` and `simulators`, whose `delete` reads the ETag for If-Match.
- Models are `@Serializable` data classes. Enums and unions are open, so values this SDK does not know round-trip.
- Typed capability objects: `Power.turnOff()`, `Power.Attributes.power` and `CAPABILITIES`.
- Authentication through one `Credentials` interface:
  - a static token, a provider callback, and `PORTOS_TOKEN`;
  - `RefreshTokenCredentials`: single-flight refresh, rotation reported to `onTokens`, one retry after a 401;
  - `ClientCredentials`, with the secret in the form body or HTTP Basic;
  - `OAuthClient`: authorization code + PKCE (S256), helpers for Android Custom Tabs, the device code grant
    (`authorization_pending` and `slow_down`), revocation, discovery and dynamic client registration.
- DPoP (RFC 9449):
  - ES256 proofs with `htm`, `htu`, `iat`, `jti`, `ath` and `nonce`;
  - `DPoP-Nonce` kept per server, with one retry on `use_dpop_nonce`;
  - an in-memory key by default, or any JCA key pair such as an Android Keystore key, through `DPoPKey`.
- Configuration:
  - an injectable `OkHttpClient`, which OAuth calls use too;
  - `RetryPolicy` (honours `Retry-After`, and retries only idempotent requests or requests with an Idempotency-Key);
  - `Throttle` (concurrency and requests per second);
  - an injectable `Clock`;
  - `HttpObserver` hooks with redacted headers;
  - a per-request `RequestOptions`;
  - the request id on `ApiException`.
