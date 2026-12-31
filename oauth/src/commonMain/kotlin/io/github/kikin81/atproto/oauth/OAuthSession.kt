package io.github.kikin81.atproto.oauth

import kotlinx.serialization.Serializable

/**
 * Persisted OAuth session state. Contains everything needed to make
 * authenticated XRPC requests and refresh the session when the access
 * token expires.
 *
 * The DPoP keypair is serialized as raw byte arrays (PKCS8 private key +
 * X509 public key) rather than as JWK JSON. The consumer's
 * [OAuthSessionStore] implementation is responsible for encrypting these
 * at rest (e.g. via EncryptedSharedPreferences on Android).
 *
 * [did], [handle], and [pdsUrl] are nullable to accommodate the signup
 * flow's brief window between token exchange and identity hydration. Once
 * hydration completes (or its bounded retry budget exhausts) the session
 * is re-persisted with whatever values resolved. The login flow always
 * populates all three eagerly.
 *
 * Equality is structural over every field, the DPoP keys by content. It
 * must stay that way: stores routinely skip a write whose value equals the
 * stored one (AndroidX DataStore's `updateData` does), and this library
 * re-saves sessions that differ only in fields other than the tokens: the
 * signup flow's hydrated [did]/[handle]/[pdsUrl], [refreshInDoubt], and the
 * DPoP nonces. An equality that ignored those fields made such stores drop
 * every one of those writes.
 */
@Serializable
data class OAuthSession(
    val accessToken: String,
    val refreshToken: String,
    val did: String?,
    val handle: String?,
    val pdsUrl: String?,
    val tokenEndpoint: String,
    val revocationEndpoint: String? = null,
    val clientId: String? = null,
    val dpopPrivateKey: ByteArray,
    val dpopPublicKey: ByteArray,
    val authServerNonce: String? = null,
    val clockOffsetSeconds: Long = 0,
    val pdsNonce: String? = null,
    /**
     * The authorization server's issuer identifier. `null` on sessions stored
     * before it was recorded; the origin of [tokenEndpoint] is used then.
     */
    val issuer: String? = null,
    /**
     * The id of the client signing key this session is bound to, once a
     * [TokenEndpointTransport] has reported one for a confidential client.
     * Set once and never replaced: the authorization server deletes a session
     * that is refreshed with a different key.
     */
    val clientAuthKid: String? = null,
    /**
     * The client's `token_endpoint_auth_method` as last reported by the
     * [TokenEndpointTransport] (`"none"` or `"private_key_jwt"`), or `null`
     * when no transport has reported one. Tells a consumer which session
     * lifetime the authorization server applies.
     */
    val clientAuthMethod: String? = null,
    /**
     * `true` while a refresh has been sent with this [refreshToken] and no
     * definitive answer has come back, so the token may already be spent.
     * Only maintained for a transport whose
     * [TokenEndpointTransport.tracksRefreshOutcome] is set.
     */
    val refreshInDoubt: Boolean = false,
) {
    // Serialized device-epoch hint from expires_in. Keep the existing JVM constructor
    // and copy signatures intact; only a new grant or rotation changes the expiry.
    internal var accessTokenExpiresAt: Long? = null

    /** A new login can use the same DID, but not the previous proof-of-possession key. */
    fun sameLogin(other: OAuthSession?): Boolean = other != null &&
        did == other.did &&
        clientId == other.clientId &&
        issuer == other.issuer &&
        pdsUrl == other.pdsUrl &&
        tokenEndpoint == other.tokenEndpoint &&
        dpopPublicKey.contentEquals(other.dpopPublicKey)

    internal fun withState(
        refreshInDoubt: Boolean = this.refreshInDoubt,
        authServerNonce: String? = this.authServerNonce,
        pdsNonce: String? = this.pdsNonce,
        clockOffsetSeconds: Long = this.clockOffsetSeconds,
    ): OAuthSession = copy(
        refreshInDoubt = refreshInDoubt,
        authServerNonce = authServerNonce,
        pdsNonce = pdsNonce,
        clockOffsetSeconds = clockOffsetSeconds,
    ).also { it.accessTokenExpiresAt = accessTokenExpiresAt }

    // Overridden only because a data class compares ByteArray fields by
    // reference; every field takes part, the keys by content. See the class
    // KDoc for why a partial equality here loses writes.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OAuthSession) return false
        return accessToken == other.accessToken &&
            refreshToken == other.refreshToken &&
            did == other.did &&
            handle == other.handle &&
            pdsUrl == other.pdsUrl &&
            tokenEndpoint == other.tokenEndpoint &&
            revocationEndpoint == other.revocationEndpoint &&
            clientId == other.clientId &&
            dpopPrivateKey.contentEquals(other.dpopPrivateKey) &&
            dpopPublicKey.contentEquals(other.dpopPublicKey) &&
            authServerNonce == other.authServerNonce &&
            clockOffsetSeconds == other.clockOffsetSeconds &&
            pdsNonce == other.pdsNonce &&
            issuer == other.issuer &&
            clientAuthKid == other.clientAuthKid &&
            clientAuthMethod == other.clientAuthMethod &&
            refreshInDoubt == other.refreshInDoubt &&
            accessTokenExpiresAt == other.accessTokenExpiresAt
    }

    override fun hashCode(): Int {
        var result = accessToken.hashCode()
        result = 31 * result + refreshToken.hashCode()
        result = 31 * result + (did?.hashCode() ?: 0)
        result = 31 * result + (handle?.hashCode() ?: 0)
        result = 31 * result + (pdsUrl?.hashCode() ?: 0)
        result = 31 * result + tokenEndpoint.hashCode()
        result = 31 * result + (revocationEndpoint?.hashCode() ?: 0)
        result = 31 * result + (clientId?.hashCode() ?: 0)
        result = 31 * result + dpopPrivateKey.contentHashCode()
        result = 31 * result + dpopPublicKey.contentHashCode()
        result = 31 * result + (authServerNonce?.hashCode() ?: 0)
        result = 31 * result + clockOffsetSeconds.hashCode()
        result = 31 * result + (pdsNonce?.hashCode() ?: 0)
        result = 31 * result + (issuer?.hashCode() ?: 0)
        result = 31 * result + (clientAuthKid?.hashCode() ?: 0)
        result = 31 * result + (clientAuthMethod?.hashCode() ?: 0)
        result = 31 * result + refreshInDoubt.hashCode()
        result = 31 * result + (accessTokenExpiresAt?.hashCode() ?: 0)
        return result
    }
}

/**
 * Platform-agnostic session persistence interface. Consumers provide
 * the storage backend — the module handles serialization.
 *
 * On Android, use `EncryptedSharedPreferences` (the sample shows how).
 * On JVM desktop, use a file-backed store with appropriate permissions.
 */
interface OAuthSessionStore {
    suspend fun load(): OAuthSession?

    /**
     * Persists the session. MUST be durable before returning: [save] is
     * called AFTER the authorization server has already rotated the
     * single-use refresh token, so a write that is deferred (e.g. Android
     * `SharedPreferences.apply()`) or lost to process death leaves a
     * consumed refresh token on disk — the next cold-start refresh is then
     * rejected as token reuse (`invalid_grant`) and the whole session is
     * revoked. Prefer synchronous commits (`commit()`, DataStore
     * `updateData`) over fire-and-forget writes.
     */
    suspend fun save(session: OAuthSession)

    suspend fun clear()
}
