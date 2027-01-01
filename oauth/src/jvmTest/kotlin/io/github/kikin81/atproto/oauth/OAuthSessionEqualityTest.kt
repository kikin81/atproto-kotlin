package io.github.kikin81.atproto.oauth

import kotlinx.serialization.json.Json
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class OAuthSessionEqualityTest {
    private val base =
        OAuthSession(
            accessToken = "at",
            refreshToken = "rt",
            did = "did:plc:abc",
            handle = null,
            pdsUrl = null,
            tokenEndpoint = "https://auth.test/token",
            revocationEndpoint = "https://auth.test/revoke",
            clientId = "https://client.test/metadata.json",
            dpopPrivateKey = byteArrayOf(1, 2, 3),
            dpopPublicKey = byteArrayOf(4, 5, 6),
            authServerNonce = "n1",
            clockOffsetSeconds = 0,
            pdsNonce = "p1",
            issuer = "https://auth.test",
            clientAuthKid = "k1",
            clientAuthMethod = "private_key_jwt",
            refreshInDoubt = false,
        )

    // One variant per field, each differing from [base] in that field alone.
    private val singleFieldVariants: Map<String, OAuthSession> =
        mapOf(
            "accessToken" to base.copy(accessToken = "at2"),
            "refreshToken" to base.copy(refreshToken = "rt2"),
            "did" to base.copy(did = "did:plc:other"),
            "handle" to base.copy(handle = "alice.bsky.social"),
            "pdsUrl" to base.copy(pdsUrl = "https://pds.test"),
            "tokenEndpoint" to base.copy(tokenEndpoint = "https://auth.test/token2"),
            "revocationEndpoint" to base.copy(revocationEndpoint = null),
            "clientId" to base.copy(clientId = null),
            "dpopPrivateKey" to base.copy(dpopPrivateKey = byteArrayOf(9)),
            "dpopPublicKey" to base.copy(dpopPublicKey = byteArrayOf(9)),
            "authServerNonce" to base.copy(authServerNonce = "n2"),
            "clockOffsetSeconds" to base.copy(clockOffsetSeconds = 5),
            "pdsNonce" to base.copy(pdsNonce = "p2"),
            "issuer" to base.copy(issuer = null),
            "clientAuthKid" to base.copy(clientAuthKid = "k2"),
            "clientAuthMethod" to base.copy(clientAuthMethod = "none"),
            "refreshInDoubt" to base.copy(refreshInDoubt = true),
            "accessTokenExpiresAt" to base.copy(accessTokenExpiresAt = 1234L),
        )

    @Test
    fun `public session copies preserve stored expiry when updating a nonce`() {
        val session = base.copy(accessTokenExpiresAt = 1234L)
        assertEquals(session, session.copy())
        val updated = session.copy(pdsNonce = "p2")
        val stored = Json.encodeToString(OAuthSession.serializer(), updated)
        assertEquals(1234L, Json.decodeFromString(OAuthSession.serializer(), stored).accessTokenExpiresAt)
    }

    @Test
    fun `public pending copies preserve clock calibration across the browser redirect`() {
        val pending = PendingAuth(
            state = "state",
            codeVerifier = "verifier",
            redirectUri = "https://client.test/callback",
            flowOrigin = "Login",
            authServerNonce = null,
            dpopPrivateKey = base.dpopPrivateKey,
            dpopPublicKey = base.dpopPublicKey,
            issuer = "https://auth.test",
            authorizationEndpoint = "https://auth.test/authorize",
            tokenEndpoint = base.tokenEndpoint,
            parEndpoint = "https://auth.test/par",
            clockOffsetSeconds = -180L,
        )
        assertEquals(pending, pending.copy())
        val updated = pending.copy(authServerNonce = "n2")
        val stored = Json.encodeToString(PendingAuth.serializer(), updated)
        assertEquals(-180L, Json.decodeFromString(PendingAuth.serializer(), stored).clockOffsetSeconds)
    }

    @Test
    fun `a change to any single field makes sessions unequal`() {
        singleFieldVariants.forEach { (field, variant) ->
            assertNotEquals(base, variant, "a change to '$field' alone must make the sessions unequal")
        }
    }

    @Test
    fun `every field of OAuthSession has a variant in this test`() {
        // A new field must join equals, hashCode and the variants above; this
        // fails until it does, rather than letting a partial equality return.
        val fields =
            OAuthSession::class.java.declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .map { it.name }
                .toSet()
        assertEquals(fields, singleFieldVariants.keys)
    }

    @Test
    fun `DPoP keys compare by content, not by array identity`() {
        val sameContent =
            base.copy(
                dpopPrivateKey = base.dpopPrivateKey.copyOf(),
                dpopPublicKey = base.dpopPublicKey.copyOf(),
            )

        assertEquals(base, sameContent)
        assertEquals(base.hashCode(), sameContent.hashCode())
    }

    @Test
    fun `a store that skips equal writes keeps the signup identity and refreshInDoubt`() {
        // AndroidX DataStore's updateData writes only when the new value is
        // != the stored one. These are the saves this library makes with the
        // same tokens: the signup flow's hydration, and the refresh-in-doubt mark.
        val store = SkipEqualWritesStore(base)

        store.save(base.copy(handle = "alice.bsky.social", pdsUrl = "https://pds.test"))
        assertEquals("alice.bsky.social", store.session.handle)
        assertEquals("https://pds.test", store.session.pdsUrl)

        store.save(store.session.copy(refreshInDoubt = true, authServerNonce = "n2"))
        assertEquals(true, store.session.refreshInDoubt)
        assertEquals("n2", store.session.authServerNonce)
    }

    private class SkipEqualWritesStore(
        var session: OAuthSession,
    ) {
        fun save(new: OAuthSession) {
            if (session != new) session = new
        }
    }
}
