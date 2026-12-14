package com.portoperatingsystem.portos.auth

import com.portoperatingsystem.portos.Clock
import com.portoperatingsystem.portos.SystemClock
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString

/**
 * The key that signs DPoP proofs (ES256, P-256). Implement it to keep the private key in the
 * Android Keystore, an HSM or any JCA provider; [DPoPKey.generate] makes an in-memory key.
 */
public interface DPoPKey {
    /** The public key as a JWK: `{"kty":"EC","crv":"P-256","x":...,"y":...}`. */
    public val publicJwk: JsonObject

    /** Signs [data] with ES256 and returns the JWS signature: the 64-byte R || S concatenation (not DER). */
    public fun sign(data: ByteArray): ByteArray

    public companion object {
        /** A new in-memory P-256 key. It lives as long as the process; persist your own key to keep tokens bound across restarts. */
        public fun generate(): DPoPKey {
            val gen = KeyPairGenerator.getInstance("EC")
            gen.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            return JcaDPoPKey(gen.generateKeyPair())
        }

        /** Wraps a P-256 key pair from any JCA provider (for example `AndroidKeyStore`). */
        public fun fromKeyPair(keyPair: KeyPair, provider: String? = null): DPoPKey = JcaDPoPKey(keyPair, provider)
    }
}

/**
 * A [DPoPKey] backed by a JCA key pair. The private key is only used through [Signature], so a
 * non-extractable Android Keystore key works:
 *
 * ```kotlin
 * val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
 * val entry = ks.getEntry("portos-dpop", null) as KeyStore.PrivateKeyEntry
 * val key = JcaDPoPKey(KeyPair(entry.certificate.publicKey, entry.privateKey))
 * ```
 */
public class JcaDPoPKey(
    private val privateKey: PrivateKey,
    public val publicKey: ECPublicKey,
    /** The JCA provider for `SHA256withECDSA`; null uses the default lookup. */
    private val provider: String? = null,
) : DPoPKey {
    public constructor(keyPair: KeyPair, provider: String? = null) :
        this(keyPair.private, keyPair.public as? ECPublicKey ?: throw IllegalArgumentException("DPoP needs an EC (P-256) key pair"), provider)

    override val publicJwk: JsonObject = buildJsonObject {
        put("kty", "EC")
        put("crv", "P-256")
        put("x", base64Url(unsigned(publicKey.w.affineX, 32)))
        put("y", base64Url(unsigned(publicKey.w.affineY, 32)))
    }

    override fun sign(data: ByteArray): ByteArray {
        val sig = if (provider == null) Signature.getInstance("SHA256withECDSA") else Signature.getInstance("SHA256withECDSA", provider)
        sig.initSign(privateKey)
        sig.update(data)
        return derToJose(sig.sign(), 32)
    }
}

/**
 * DPoP (RFC 9449): makes proof JWTs with [key] and remembers each server's `DPoP-Nonce`. Share one
 * instance between the token flows ([OAuthClient]) and the API client so tokens are bound to the key
 * that later proves possession.
 */
public class DPoP(
    public val key: DPoPKey = DPoPKey.generate(),
    private val clock: Clock = SystemClock,
    private val random: SecureRandom = SecureRandom(),
) {
    private val nonces = ConcurrentHashMap<String, String>()

    /**
     * A proof for one request: header `typ: dpop+jwt`, `alg: ES256`, `jwk`; claims `jti`, `htm`, `htu`
     * (the URL without query and fragment), `iat`, `nonce` when the server sent one, and `ath` (the
     * base64url SHA-256 of [accessToken]) on resource requests.
     */
    public fun proof(method: String, url: String, accessToken: String? = null): String {
        val htu = htu(url)
        val header = buildJsonObject {
            put("typ", "dpop+jwt")
            put("alg", "ES256")
            put("jwk", key.publicJwk)
        }
        val jti = ByteArray(16).also { random.nextBytes(it) }
        val claims = buildJsonObject {
            put("jti", base64Url(jti))
            put("htm", method.uppercase())
            put("htu", htu)
            put("iat", clock.nowMillis() / 1000)
            nonces[origin(url)]?.let { put("nonce", it) }
            if (accessToken != null) put("ath", accessToken.encodeUtf8().sha256().base64Url().trimEnd('='))
        }
        val input = base64Url(header.toString().toByteArray()) + "." + base64Url(claims.toString().toByteArray())
        return input + "." + base64Url(key.sign(input.toByteArray(Charsets.US_ASCII)))
    }

    /** The nonce last received from the server at [url]'s origin. */
    public fun nonce(url: String): String? = nonces[origin(url)]

    /** Stores the `DPoP-Nonce` a response from [url] carries; returns true when it changed. */
    public fun updateNonce(url: String, headers: Headers): Boolean {
        val n = headers["DPoP-Nonce"]?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return nonces.put(origin(url), n) != n
    }

    internal companion object {
        fun htu(url: String): String {
            val u = url.toHttpUrl()
            return u.newBuilder().query(null).fragment(null).build().toString()
        }

        fun origin(url: String): String {
            val u: HttpUrl = url.toHttpUrl()
            return "${u.scheme}://${u.host}:${u.port}"
        }

        /** Whether a 401 asks for a fresh DPoP nonce (`WWW-Authenticate: DPoP error="use_dpop_nonce"`). */
        fun asksForNonce(headers: Headers): Boolean =
            headers.values("WWW-Authenticate").any { it.contains("use_dpop_nonce") }
    }
}

internal fun base64Url(bytes: ByteArray): String = bytes.toByteString().base64Url().trimEnd('=')

/** The unsigned big-endian bytes of [v], left-padded to [size]. */
internal fun unsigned(v: BigInteger, size: Int): ByteArray {
    val b = v.toByteArray()
    return when {
        b.size == size -> b
        b.size > size -> b.copyOfRange(b.size - size, b.size)
        else -> ByteArray(size - b.size) + b
    }
}

/** Converts a DER `SEQUENCE { INTEGER r, INTEGER s }` ECDSA signature to the JOSE R || S form. */
internal fun derToJose(der: ByteArray, size: Int): ByteArray {
    var i = 0
    require(der[i++].toInt() == 0x30) { "not a DER ECDSA signature" }
    var len = der[i++].toInt() and 0xff
    if (len and 0x80 != 0) i += len and 0x7f
    fun int(): ByteArray {
        require(der[i++].toInt() == 0x02) { "not a DER ECDSA signature" }
        len = der[i++].toInt() and 0xff
        val v = der.copyOfRange(i, i + len)
        i += len
        return unsigned(BigInteger(1, v), size)
    }
    return int() + int()
}

/** Converts a JOSE R || S signature to DER (for verifying with JCA). */
internal fun joseToDer(jose: ByteArray): ByteArray {
    val half = jose.size / 2
    fun int(b: ByteArray): ByteArray {
        val v = BigInteger(1, b).toByteArray()
        return byteArrayOf(0x02, v.size.toByte()) + v
    }
    val body = int(jose.copyOfRange(0, half)) + int(jose.copyOfRange(half, jose.size))
    return byteArrayOf(0x30, body.size.toByte()) + body
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
