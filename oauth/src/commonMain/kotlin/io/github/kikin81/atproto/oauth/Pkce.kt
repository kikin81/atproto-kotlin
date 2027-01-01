package io.github.kikin81.atproto.oauth

/**
 * PKCE (Proof Key for Code Exchange) S256 implementation per RFC 7636.
 */
internal object Pkce {
    fun generateVerifier(): String = randomBytes(32).base64Url()

    fun computeChallenge(verifier: String): String = sha256(verifier.encodeToByteArray()).base64Url()
}
