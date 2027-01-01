package io.github.kikin81.atproto.oauth

import io.ktor.http.fromHttpToGmtDate
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** The provider's EC public key (java.security.interfaces.ECPublicKey on JVM). */
expect interface DpopPublicKey

internal expect class DpopKeyPair
internal expect fun generateKeyPair(): DpopKeyPair
internal expect fun importKeyPair(exported: DpopSigner.ExportedKeyPair): DpopKeyPair
internal expect fun DpopKeyPair.export(): DpopSigner.ExportedKeyPair
internal expect fun DpopKeyPair.publicKey(): DpopPublicKey
internal expect fun DpopKeyPair.signEs256(input: ByteArray): ByteArray
internal expect fun DpopPublicKey.coordinates(): Pair<ByteArray, ByteArray>
internal expect fun sha256(input: ByteArray): ByteArray
internal expect fun randomBytes(size: Int): ByteArray

internal fun ByteArray.base64Url(): String = Base64.UrlSafe.encode(this).trimEnd('=')

/**
 * Signs DPoP proof JWTs using EC P-256 (ES256) per RFC 9449.
 *
 * Each [DpopSigner] instance is bound to a single EC keypair for the
 * lifetime of an OAuth session. The private key signs proofs; the public
 * key is embedded in every proof's JWT header as a JWK so the server can
 * verify possession.
 *
 * AT Protocol DPoP proof JWT structure:
 *
 * **Header:**
 * ```json
 * { "typ": "dpop+jwt", "alg": "ES256", "jwk": { "kty": "EC", "crv": "P-256", "x": "...", "y": "..." } }
 * ```
 *
 * **Payload:**
 * ```json
 * { "jti": "<unique>", "htm": "POST", "htu": "https://pds/oauth/par", "iat": 1234567890, "nonce": "..." }
 * ```
 *
 * For PDS resource requests (not PAR/token), the payload also includes:
 * ```json
 * { "ath": "<base64url(sha256(access_token))>" }
 * ```
 *
 * Per the AT Protocol spec, the `iss` claim is deliberately **omitted**
 * from all DPoP proofs.
 */
class DpopSigner private constructor(
    private val keyPair: DpopKeyPair,
) {
    val publicKey: DpopPublicKey get() = keyPair.publicKey()

    /**
     * Clock offset in seconds between the device and the server. If the
     * server's `Date` header says 12:00:05 and the device says 12:00:00,
     * offset is +5. Applied to `iat` claims so DPoP proofs are accepted
     * even when the device clock is off.
     */
    var clockOffsetSeconds: Long = 0

    /**
     * Calibrates [clockOffsetSeconds] from a server response's `Date` header.
     * Call this after the first response from any AT Protocol server.
     */
    fun calibrateClockFromHeader(dateHeader: String?) {
        if (dateHeader == null) return
        try {
            val serverEpoch = dateHeader.fromHttpToGmtDate().timestamp / 1000
            clockOffsetSeconds = serverEpoch - Clock.System.now().epochSeconds
        } catch (_: Exception) {
            // Couldn't parse — leave offset at 0
        }
    }

    /**
     * Signs a DPoP proof JWT for the given HTTP method + URL.
     *
     * @param method HTTP method (GET, POST, etc.)
     * @param url Full target URL (scheme + host + path, no query string)
     * @param accessTokenHash Base64url(SHA-256(access_token)) for PDS
     *   resource requests. `null` for PAR and token endpoint requests
     *   (where no access token exists yet).
     * @param nonce Server-issued DPoP nonce. `null` on the first request
     *   to a server (before the nonce-discovery cycle).
     * @return The signed JWT string (header.payload.signature).
     */
    fun sign(
        method: String,
        url: String,
        accessTokenHash: String? = null,
        nonce: String? = null,
    ): String {
        val (x, y) = publicKey.coordinates()
        val header = """{"typ":"dpop+jwt","alg":"ES256","jwk":{"kty":"EC","crv":"P-256","x":"${x.base64Url()}","y":"${y.base64Url()}"}}"""
        val payload = buildJsonObject {
            put("jti", Uuid.random().toString())
            put("htm", method)
            put("htu", url.substringBefore('?').substringBefore('#'))
            put("iat", Clock.System.now().epochSeconds + clockOffsetSeconds)
            nonce?.let { put("nonce", it) }
            accessTokenHash?.let { put("ath", it) }
        }
        val signingInput = "${header.encodeToByteArray().base64Url()}.${payload.toString().encodeToByteArray().base64Url()}"
        val signature = keyPair.signEs256(signingInput.encodeToByteArray())
        return "$signingInput.${signature.base64Url()}"
    }

    /**
     * Exports the keypair for session persistence. The caller is
     * responsible for storing these securely (e.g. EncryptedSharedPreferences).
     */
    fun exportKeyPair(): ExportedKeyPair = keyPair.export()

    data class ExportedKeyPair(
        val privateKeyEncoded: ByteArray,
        val publicKeyEncoded: ByteArray,
    )

    companion object {
        /**
         * Generates a fresh EC P-256 keypair for a new OAuth session.
         * Call this once per login; persist the keypair via [exportKeyPair].
         */
        fun generate(): DpopSigner = DpopSigner(generateKeyPair())

        /** Restores a [DpopSigner] from a previously exported keypair. */
        fun fromExported(exported: ExportedKeyPair): DpopSigner = DpopSigner(importKeyPair(exported))

        /** Computes the RFC 9449 access-token hash (ath). */
        fun accessTokenHash(accessToken: String): String = sha256(accessToken.encodeToByteArray()).base64Url()

        /** RFC 7638: required members only, in lexical order. */
        fun jwkThumbprint(publicKey: DpopPublicKey): String {
            val (x, y) = publicKey.coordinates()
            val canonical = """{"crv":"P-256","kty":"EC","x":"${x.base64Url()}","y":"${y.base64Url()}"}"""
            return sha256(canonical.encodeToByteArray()).base64Url()
        }
    }
}
