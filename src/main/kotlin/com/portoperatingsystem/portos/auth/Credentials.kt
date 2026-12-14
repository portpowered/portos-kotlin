package com.portoperatingsystem.portos.auth

import com.portoperatingsystem.portos.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An access token and how to present it. */
public class AccessToken(
    public val value: String,
    /** `Bearer`, or `DPoP` for a token bound to a [DPoP] key. */
    public val type: String = "Bearer",
    /** When it expires (epoch milliseconds), when known. */
    public val expiresAtMillis: Long? = null,
) {
    public val isDPoP: Boolean get() = type.equals("DPoP", ignoreCase = true)

    /** Never prints the token. */
    override fun toString(): String = "AccessToken(type=$type, expiresAtMillis=$expiresAtMillis)"
}

/**
 * Where the client gets credentials. It asks [token] before each request and calls [invalidate] after
 * a 401, then asks once more and retries the request once.
 */
public interface Credentials {
    public suspend fun token(): AccessToken

    /** The server rejected [token] with 401; drop it so the next [token] call fetches a fresh one. */
    public suspend fun invalidate(token: AccessToken) {}

    public companion object {
        /** A fixed token, e.g. from `port auth token` or `PORTOS_TOKEN`. */
        public fun static(token: String, type: String = "Bearer"): Credentials = StaticToken(token, type)

        /** Calls [provider] before every request; return a token from your own store. */
        public fun provider(provider: suspend () -> String): Credentials = TokenProvider(provider)

        /** Reads `PORTOS_TOKEN`; null when unset or blank. */
        public fun fromEnvironment(name: String = "PORTOS_TOKEN"): Credentials? =
            System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let { StaticToken(it) }
    }
}

/** A fixed access token. */
public class StaticToken(token: String, type: String = "Bearer") : Credentials {
    private val token = AccessToken(token, type)

    override suspend fun token(): AccessToken = token

    override fun toString(): String = "StaticToken(<redacted>)"
}

/** Asks [provider] for a bearer token before every request. */
public class TokenProvider(private val provider: suspend () -> String, private val type: String = "Bearer") : Credentials {
    override suspend fun token(): AccessToken = AccessToken(provider(), type)
}

/**
 * Keeps an access token fresh with the refresh-token grant: refreshes [skew] before `expires_in` runs
 * out and after a 401, one refresh at a time however many requests wait. Port OS rotates refresh
 * tokens, so persist each new [TokenSet] in [onTokens] (it runs inside the refresh, before the new
 * token is used).
 */
public class RefreshTokenCredentials(
    private val oauth: OAuthClient,
    initial: TokenSet,
    private val onTokens: suspend (TokenSet) -> Unit = {},
    private val skew: Duration = 60.seconds,
    private val clock: Clock = oauth.clock,
    /** Scopes to ask for on refresh; null keeps the original grant. */
    private val scopes: List<String>? = null,
) : Credentials {
    private val lock = Mutex()
    private var current: TokenSet = initial
    private var expiresAt: Long? = initial.expiresIn?.let { clock.nowMillis() + it * 1000 }
    private var stale = false

    /** The latest token set (rotated refresh token included). */
    public val tokens: TokenSet get() = current

    override suspend fun token(): AccessToken = lock.withLock {
        if (stale || expiresAt?.let { clock.nowMillis() >= it - skew.inWholeMilliseconds } == true) refreshLocked()
        AccessToken(current.accessToken, current.tokenType, expiresAt)
    }

    override suspend fun invalidate(token: AccessToken) {
        lock.withLock { if (token.value == current.accessToken) stale = true }
    }

    private suspend fun refreshLocked() {
        val refreshToken = current.refreshToken ?: throw OAuthException("no_refresh_token", "the access token expired and there is no refresh token", 0)
        val next = oauth.refresh(refreshToken, scopes)
        // Servers may omit the refresh token when they do not rotate; keep the old one then.
        current = if (next.refreshToken == null) next.copy(refreshToken = refreshToken) else next
        expiresAt = current.expiresIn?.let { clock.nowMillis() + it * 1000 }
        stale = false
        onTokens(current)
    }
}

/**
 * The client-credentials grant for servers and automation: fetches a token with the client id and
 * secret, reuses it until [skew] before it expires, and fetches a new one after a 401. Port OS
 * issues no refresh token for this grant.
 */
public class ClientCredentials(
    private val oauth: OAuthClient,
    private val scopes: List<String> = emptyList(),
    private val skew: Duration = 60.seconds,
    private val clock: Clock = oauth.clock,
) : Credentials {
    private val lock = Mutex()
    private var current: AccessToken? = null

    override suspend fun token(): AccessToken = lock.withLock {
        current?.takeIf { t -> t.expiresAtMillis == null || clock.nowMillis() < t.expiresAtMillis - skew.inWholeMilliseconds }
            ?: oauth.clientCredentials(scopes).let { s ->
                AccessToken(s.accessToken, s.tokenType, s.expiresIn?.let { clock.nowMillis() + it * 1000 }).also { current = it }
            }
    }

    override suspend fun invalidate(token: AccessToken) {
        lock.withLock { if (current?.value == token.value) current = null }
    }
}
