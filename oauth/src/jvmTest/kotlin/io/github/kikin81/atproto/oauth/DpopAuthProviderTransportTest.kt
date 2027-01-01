package io.github.kikin81.atproto.oauth

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Refresh behaviour of [DpopAuthProvider] when the token endpoint is reached
 * through a [TokenEndpointTransport] that is not the direct one — the shape a
 * token-mediating backend takes.
 */
class DpopAuthProviderTransportTest {

    private class InMemorySessionStore : OAuthSessionStore {
        var session: OAuthSession? = null
        var clearCalls = 0
        var failReads = false
        var failBeforeSave = false
        var failAfterSave = false
        override suspend fun load(): OAuthSession? {
            if (failReads) throw IOException("session store unavailable")
            return session
        }
        override suspend fun save(session: OAuthSession) {
            if (failBeforeSave) throw IOException("write failed")
            this.session = session
            if (failAfterSave) throw IOException("write acknowledgement lost")
        }
        override suspend fun clear() {
            clearCalls++
            session = null
        }
    }

    /** Answers from a script, and records what it was asked and what was on disk at the time. */
    private class ScriptedTransport(
        private val store: InMemorySessionStore,
        override val tracksRefreshOutcome: Boolean = true,
        private val script: MutableList<suspend (TokenEndpointRequest) -> TokenEndpointResponse>,
    ) : TokenEndpointTransport {
        val requests = mutableListOf<TokenEndpointRequest>()
        val inDoubtOnDiskAtSend = mutableListOf<Boolean?>()

        override suspend fun send(request: TokenEndpointRequest): TokenEndpointResponse {
            requests += request
            inDoubtOnDiskAtSend += store.session?.refreshInDoubt
            return script.removeAt(0)(request)
        }
    }

    private fun success(
        origin: TokenEndpointResponseOrigin = TokenEndpointResponseOrigin.AuthorizationServer,
        kid: String? = null,
        method: String? = null,
        token: String = "new",
    ): suspend (TokenEndpointRequest) -> TokenEndpointResponse = {
        TokenEndpointResponse(
            status = 200,
            body = """{"access_token":"at_$token","refresh_token":"rt_$token","token_type":"DPoP"}""",
            origin = origin,
            clientAuthKid = kid,
            clientAuthMethod = method,
        )
    }

    private fun error(
        status: Int,
        error: String,
        origin: TokenEndpointResponseOrigin,
        nonce: String? = null,
    ): suspend (TokenEndpointRequest) -> TokenEndpointResponse = {
        TokenEndpointResponse(status = status, body = """{"error":"$error"}""", dpopNonce = nonce, origin = origin)
    }

    private class Fixture(
        val provider: DpopAuthProvider,
        val store: InMemorySessionStore,
        val transport: ScriptedTransport,
        val signer: DpopSigner,
    )

    private fun fixture(
        tracksRefreshOutcome: Boolean = true,
        session: (OAuthSession) -> OAuthSession = { it },
        vararg script: suspend (TokenEndpointRequest) -> TokenEndpointResponse,
    ): Fixture {
        val signer = DpopSigner.generate()
        val exported = signer.exportKeyPair()
        val store = InMemorySessionStore()
        val initial = session(
            OAuthSession(
                accessToken = expiredJwt(),
                refreshToken = "rt_old",
                did = "did:plc:transport-${System.nanoTime()}",
                handle = "alice.test",
                pdsUrl = "https://pds.test",
                tokenEndpoint = "https://auth.test/oauth/token",
                clientId = "https://app.test/meta.json",
                dpopPrivateKey = exported.privateKeyEncoded,
                dpopPublicKey = exported.publicKeyEncoded,
            ),
        )
        store.session = initial
        val transport = ScriptedTransport(store, tracksRefreshOutcome, script.toMutableList())
        // These tests script one attempt straight after another to see what
        // each tells the transport. The wait between attempts is not their
        // subject (DpopAuthProviderRefreshCooldownTest), so there is none.
        val provider = DpopAuthProvider(initial, signer, store, transport, refreshCooldown = RefreshCooldown.None)
        return Fixture(provider, store, transport, signer)
    }

    private suspend fun Fixture.refresh(): Boolean = provider.onUnauthorized(mapOf("WWW-Authenticate" to """DPoP error="invalid_token""""))

    @OptIn(ExperimentalEncodingApi::class)
    private fun expiredJwt(): String {
        val header = Base64.UrlSafe.encode("""{"alg":"ES256","typ":"at+jwt"}""".toByteArray()).trimEnd('=')
        val exp = (System.currentTimeMillis() / 1000) - 3600
        val payload = Base64.UrlSafe.encode("""{"exp":$exp}""".toByteArray()).trimEnd('=')
        return "$header.$payload.fakesignature"
    }

    // --- Who may end a session ---

    @Test
    fun aReadFailureAfterRotationNeverReplaysTheConsumedToken() = runTest {
        for (challenge in listOf(false, true)) {
            lateinit var f: Fixture
            val rotate: suspend (TokenEndpointRequest) -> TokenEndpointResponse = { request ->
                f.store.failReads = true
                success()(request)
            }
            val nonce = error(400, "use_dpop_nonce", TokenEndpointResponseOrigin.AuthorizationServer, nonce = "n1")
            f = fixture(script = if (challenge) arrayOf(nonce, rotate, success()) else arrayOf(rotate, success()))

            assertTrue(f.refresh())
            assertEquals("rt_old", f.store.session?.refreshToken)
            assertEquals("DPoP at_new", f.provider.authHeaders("GET", "https://pds.test")["Authorization"])
            f.store.failReads = false
            assertTrue(f.refresh())
            assertEquals("rt_new", f.transport.requests.last().formParameters["refresh_token"])
            assertEquals("rt_new", f.store.session?.refreshToken)
        }
    }

    private fun Fixture.peer(): DpopAuthProvider {
        val stored = assertNotNull(store.session)
        val freshSigner = DpopSigner.fromExported(DpopSigner.ExportedKeyPair(stored.dpopPrivateKey, stored.dpopPublicKey))
        return DpopAuthProvider(stored, freshSigner, store, transport).apply { requireStoredLogin = true }
    }

    @Test
    fun stalePeersCannotReplayOrWriteNoncesUntilTheRotationIsSaved() = runTest {
        for (tracking in listOf(false, true)) {
            lateinit var f: Fixture
            f = fixture(
                tracksRefreshOutcome = tracking,
                script = arrayOf(
                    { request ->
                        f.store.failBeforeSave = true
                        success()(request)
                    },
                    error(400, "invalid_grant", TokenEndpointResponseOrigin.AuthorizationServer),
                ),
            )
            val challenge = mapOf("WWW-Authenticate" to """DPoP error="invalid_token"""")
            val existing = f.peer()
            assertTrue(f.refresh())
            f.store.failBeforeSave = false
            val stale = assertNotNull(f.store.session)
            assertEquals("rt_old", stale.refreshToken)
            // A second login for the DID must neither inherit nor clear this guard.
            val unrelated = fixture(session = { it.copy(did = stale.did, accessToken = stale.accessToken) }, script = arrayOf(success()))
            assertTrue(unrelated.refresh())
            val peers = listOf(existing, f.peer())
            for (peer in peers) {
                assertFailsWith<OAuthRefreshFailedException> { peer.onUnauthorized(challenge) }
                assertFailsWith<OAuthRefreshFailedException> { peer.onUnauthorized(mapOf("DPoP-Nonce" to "stale")) }
                assertEquals(stale, f.store.session)
            }

            // The holder can repair the store. Both peers then adopt the new pair.
            assertTrue(f.provider.onUnauthorized(mapOf("DPoP-Nonce" to "fresh")))
            assertEquals("rt_new", f.store.session?.refreshToken)
            for (peer in peers) {
                assertTrue(peer.onUnauthorized(challenge))
                assertEquals("DPoP at_new", peer.authHeaders("GET", "https://pds.test")["Authorization"])
            }
            assertEquals(1, f.transport.requests.size)
            assertEquals(0, f.store.clearCalls)
        }
    }

    @Test
    fun peerPreservesAnUncertainRefreshEvenWhenOnlyTheStoredFlagChanged() = runTest {
        val f = fixture(session = { it.copy(accessToken = "opaque") }, script = arrayOf({ throw IOException("response lost") }, success()))
        val peer = f.peer()
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        assertTrue(peer.onUnauthorized(mapOf("DPoP-Nonce" to "fresh")))
        assertEquals(true, f.store.session?.refreshInDoubt)
        assertTrue(peer.onUnauthorized(mapOf("WWW-Authenticate" to """DPoP error="invalid_token"""")))
        assertTrue(f.transport.requests.last().outcomeInDoubt)
    }

    @Test
    fun refreshAdoptsAnotherProvidersRotationAfterACommittedSaveThrows() = runTest {
        val f = fixture(tracksRefreshOutcome = false, script = arrayOf(success()))
        f.store.failAfterSave = true
        assertTrue(f.refresh())
        assertEquals("rt_new", f.store.session?.refreshToken)
        f.store.failAfterSave = false
        f.rotateFromAnotherProvider()

        assertTrue(f.refresh())
        assertEquals(1, f.transport.requests.size)
        assertEquals("DPoP at_latest", f.provider.authHeaders("GET", "https://pds.test")["Authorization"])
    }

    @Test
    fun nonceWritePreservesAnotherProvidersRotationAfterALaterMarkSucceeds() = runTest {
        val f = fixture(script = arrayOf(success(), { throw IOException("response lost") }))
        f.store.failBeforeSave = true
        assertTrue(f.refresh())
        assertEquals("rt_old", f.store.session?.refreshToken)
        f.store.failBeforeSave = false
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        assertEquals(true, f.store.session?.refreshInDoubt)
        f.rotateFromAnotherProvider()

        assertTrue(f.provider.onUnauthorized(mapOf("DPoP-Nonce" to "fresh")))
        assertEquals("rt_latest", f.store.session?.refreshToken)
        assertEquals("fresh", f.store.session?.pdsNonce)
    }

    private suspend fun Fixture.rotateFromAnotherProvider() {
        val other = ScriptedTransport(store, script = mutableListOf(success(token = "latest")))
        val provider = DpopAuthProvider(assertNotNull(store.session), signer, store, other)
        assertTrue(provider.onUnauthorized(mapOf("WWW-Authenticate" to """DPoP error="invalid_token"""")))
        assertEquals("rt_new", other.requests.single().formParameters["refresh_token"])
        assertEquals("rt_latest", store.session?.refreshToken)
    }

    @Test
    fun consecutiveFailedSavesNeverRestoreTheOriginalStoredTokens() = runTest {
        val f = fixture(tracksRefreshOutcome = false, script = arrayOf(success(), success(token = "second"), success(token = "third")))
        f.store.failBeforeSave = true
        assertTrue(f.refresh())
        assertTrue(f.refresh())
        assertEquals("rt_old", f.store.session?.refreshToken)
        f.store.failBeforeSave = false

        assertTrue(f.refresh())
        assertEquals(listOf("rt_old", "rt_new", "rt_second"), f.transport.requests.map { it.formParameters["refresh_token"] })
        assertEquals("rt_third", f.store.session?.refreshToken)
    }

    private val otherSubject: suspend (TokenEndpointRequest) -> TokenEndpointResponse = {
        TokenEndpointResponse(
            status = 200,
            body = """{"access_token":"at_other","refresh_token":"rt_other","token_type":"DPoP","sub":"did:plc:other"}""",
        )
    }

    @Test
    fun mismatchedSubjectEndsTheLoginWithoutReplayingTheConsumedToken() = runTest {
        val nonce = error(400, "use_dpop_nonce", TokenEndpointResponseOrigin.AuthorizationServer, nonce = "n1")
        for ((tracking, script) in listOf(false to arrayOf(otherSubject), true to arrayOf(nonce, otherSubject))) {
            val f = fixture(tracksRefreshOutcome = tracking, script = script)
            assertFailsWith<OAuthAccountMismatchException> { f.refresh() }
            assertNull(f.store.session)
            assertFailsWith<OAuthSessionExpiredException> { f.refresh() }
            assertEquals(script.size, f.transport.requests.size)
            assertEquals(1, f.store.clearCalls)
        }
    }

    @Test
    fun aRefreshSubjectDoesNotConflictWithAnUnknownDid() = runTest {
        val f = fixture(session = { it.copy(did = null) }, script = arrayOf(otherSubject))
        assertTrue(f.refresh())
        assertEquals("rt_other", f.store.session?.refreshToken)
        assertEquals(0, f.store.clearCalls)
    }

    @Test
    fun lateRefreshResultsCannotReplaceOrClearANewLoginForTheSameDid() = runTest {
        for (response in listOf(success(), error(400, "invalid_grant", TokenEndpointResponseOrigin.AuthorizationServer), otherSubject)) {
            lateinit var f: Fixture
            lateinit var replacement: OAuthSession
            f = fixture(
                script = arrayOf({ request ->
                    val keys = DpopSigner.generate().exportKeyPair()
                    replacement = assertNotNull(f.store.session).copy(
                        dpopPublicKey = keys.publicKeyEncoded,
                        dpopPrivateKey = keys.privateKeyEncoded,
                        refreshToken = "relinked",
                        refreshInDoubt = false,
                    )
                    f.store.save(replacement)
                    response(request)
                }),
            )

            if (response === otherSubject) {
                assertFailsWith<OAuthAccountMismatchException> { f.refresh() }
            } else {
                assertFalse(f.refresh())
            }
            assertEquals(replacement, f.store.session)
            assertEquals(0, f.store.clearCalls)
        }
    }

    @Test
    fun mediatorOriginInvalidGrantDoesNotClearTheSession() = runTest {
        val f = fixture(script = arrayOf(error(400, "invalid_grant", TokenEndpointResponseOrigin.Mediator)))

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(0, f.store.clearCalls, "A backend-produced response must never clear the session")
        assertEquals("rt_old", f.store.session?.refreshToken)
    }

    @Test
    fun authorizationServerOriginInvalidGrantClearsTheSession() = runTest {
        val f = fixture(script = arrayOf(error(400, "invalid_grant", TokenEndpointResponseOrigin.AuthorizationServer)))

        assertFailsWith<OAuthSessionExpiredException> { f.refresh() }

        assertEquals(1, f.store.clearCalls)
    }

    @Test
    fun mediatorOriginSuccessStatusIsNotTrustedAsTokens() = runTest {
        val f = fixture(script = arrayOf(success(origin = TokenEndpointResponseOrigin.Mediator)))

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals("rt_old", f.store.session?.refreshToken, "Tokens only come from the authorization server")
    }

    @Test
    fun mediatorOriginNonceIsNotRetried() = runTest {
        val f = fixture(script = arrayOf(error(400, "use_dpop_nonce", TokenEndpointResponseOrigin.Mediator, nonce = "n1")))

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(1, f.transport.requests.size)
    }

    @Test
    fun nonceChallengeFromTheAuthorizationServerIsRetriedThroughTheTransport() = runTest {
        val f = fixture(
            script = arrayOf(
                error(400, "use_dpop_nonce", TokenEndpointResponseOrigin.AuthorizationServer, nonce = "n1"),
                success(),
            ),
        )

        assertTrue(f.refresh())

        assertEquals(2, f.transport.requests.size)
        assertEquals("rt_new", f.store.session?.refreshToken)
        assertEquals("n1", f.store.session?.authServerNonce)
    }

    // --- What the request carries ---

    @Test
    fun refreshRequestCarriesKindEndpointFormAndProof() = runTest {
        val f = fixture(script = arrayOf(success()))

        f.refresh()

        val request = f.transport.requests.single()
        assertEquals(TokenEndpointRequestKind.Refresh, request.kind)
        assertEquals("https://auth.test/oauth/token", request.endpointUrl)
        assertEquals(
            mapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to "rt_old",
                "client_id" to "https://app.test/meta.json",
            ),
            request.formParameters,
        )
        assertEquals(2, request.dpopProof.count { it == '.' }, "DPoP proof must be a compact JWT")
    }

    @Test
    fun issuerIsDerivedFromTheTokenEndpointForSessionsStoredWithoutOne() = runTest {
        val f = fixture(script = arrayOf(success()))

        f.refresh()

        assertEquals("https://auth.test", f.transport.requests.single().issuer)
    }

    @Test
    fun storedIssuerIsSentAsIs() = runTest {
        val f = fixture(session = { it.copy(issuer = "https://issuer.example") }, script = arrayOf(success()))

        f.refresh()

        assertEquals("https://issuer.example", f.transport.requests.single().issuer)
    }

    // --- Key binding ---

    @Test
    fun keyIdReportedAlongsideAPublicMethodIsNotStored() = runTest {
        val f = fixture(script = arrayOf(success(kid = "k1", method = "none")))

        f.refresh()

        assertNull(f.store.session?.clientAuthKid, "Nothing is bound while the client is public")
        assertEquals("none", f.store.session?.clientAuthMethod)
    }

    @Test
    fun keyIdReportedAlongsideAConfidentialMethodIsStored() = runTest {
        val f = fixture(script = arrayOf(success(kid = "k1", method = "private_key_jwt")))

        f.refresh()

        assertEquals("k1", f.store.session?.clientAuthKid)
        assertEquals("private_key_jwt", f.store.session?.clientAuthMethod)
    }

    @Test
    fun storedKeyIdIsSentAndNeverReplaced() = runTest {
        val f = fixture(
            session = { it.copy(clientAuthKid = "k1", clientAuthMethod = "private_key_jwt") },
            script = arrayOf(success(kid = "k2", method = "private_key_jwt")),
        )

        f.refresh()

        assertEquals("k1", f.transport.requests.single().clientAuthKid)
        assertEquals("k1", f.store.session?.clientAuthKid, "A bound session keeps its key for life")
    }

    @Test
    fun sessionWithoutAKeyIdSendsNone() = runTest {
        val f = fixture(script = arrayOf(success()))

        f.refresh()

        assertNull(f.transport.requests.single().clientAuthKid)
    }

    // --- Refresh outcome in doubt ---

    @Test
    fun inDoubtFlagIsOnDiskBeforeTheTransportIsCalled() = runTest {
        val f = fixture(script = arrayOf(success()))

        f.refresh()

        assertEquals(listOf<Boolean?>(true), f.transport.inDoubtOnDiskAtSend)
        assertFalse(f.transport.requests.single().outcomeInDoubt, "A first attempt has no earlier attempt to doubt")
    }

    @Test
    fun successClearsTheInDoubtFlag() = runTest {
        val f = fixture(script = arrayOf(success()))

        f.refresh()

        assertEquals(false, f.store.session?.refreshInDoubt)
    }

    @Test
    fun transportFailureLeavesTheFlagSetAndTheNextAttemptSaysSo() = runTest {
        val f = fixture(
            script = arrayOf(
                { throw IOException("response lost") },
                success(),
            ),
        )

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        assertEquals(true, f.store.session?.refreshInDoubt)
        assertEquals("rt_old", f.store.session?.refreshToken)

        assertTrue(f.refresh())
        assertTrue(f.transport.requests[1].outcomeInDoubt, "The retry must tell the transport the token may be spent")
        assertEquals(false, f.store.session?.refreshInDoubt)
    }

    @Test
    fun malformedSuccessLeavesTheNextRefreshInDoubtOnlyForTrackingTransports() = runTest {
        for (tracking in listOf(true, false)) {
            val f = fixture(
                tracksRefreshOutcome = tracking,
                script = arrayOf({ TokenEndpointResponse(status = 200, body = "{") }, success()),
            )

            assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
            assertEquals(tracking, f.store.session?.refreshInDoubt)
            assertTrue(f.refresh())
            assertEquals(listOf(false, tracking), f.transport.requests.map { it.outcomeInDoubt })
            assertEquals("rt_old", f.transport.requests.last().formParameters["refresh_token"])
            assertEquals(false, f.store.session?.refreshInDoubt)
        }
    }

    @Test
    fun replayedLifetimeDoesNotPreventRefreshOnBareUnauthorized() = runTest {
        for (replayed in listOf(true, false)) {
            val response = TokenEndpointResponse(
                status = 200,
                body = """{"access_token":"${expiredJwt()}","refresh_token":"rt_rotated","token_type":"DPoP","expires_in":3600}""",
                replayed = replayed,
            )
            val f = fixture(script = arrayOf({ response }, success()))

            assertTrue(f.refresh())
            if (replayed) {
                assertNull(f.store.session?.accessTokenExpiresAt)
                assertTrue(f.provider.onUnauthorized(emptyMap()))
                assertEquals("rt_rotated", f.transport.requests.last().formParameters["refresh_token"])
            } else {
                assertNotNull(f.store.session?.accessTokenExpiresAt)
                assertFalse(f.provider.onUnauthorized(emptyMap()))
                assertEquals(1, f.transport.requests.size)
            }
        }
    }

    @Test
    fun onlyFreshRefreshResponsesRecalibrateTheClock() = runTest {
        for (replayed in listOf(true, false)) {
            val response = TokenEndpointResponse(
                status = 200,
                body = """{"access_token":"at_new","refresh_token":"rt_new","token_type":"DPoP"}""",
                serverDate = "Wed, 21 Oct 2015 07:28:00 GMT",
                replayed = replayed,
            )
            val f = fixture(script = arrayOf({ response }))
            f.signer.clockOffsetSeconds = 120L

            assertTrue(f.refresh())
            if (replayed) {
                assertEquals(120L, f.signer.clockOffsetSeconds)
            } else {
                assertTrue(f.signer.clockOffsetSeconds < 0, "The same Date must calibrate a fresh response")
            }
            assertEquals(f.signer.clockOffsetSeconds, f.store.session?.clockOffsetSeconds)
        }
    }

    @Test
    fun flagSurvivesAProcessRestart() = runTest {
        val first = fixture(script = arrayOf({ throw IOException("process died mid-refresh") }))
        assertFailsWith<OAuthRefreshFailedException> { first.refresh() }
        val onDisk = assertNotNull(first.store.session)
        assertTrue(onDisk.refreshInDoubt)

        // A new provider built from what is on disk, as after a cold start.
        val roundTripped = Json.decodeFromString(OAuthSession.serializer(), Json.encodeToString(OAuthSession.serializer(), onDisk))
        val store = InMemorySessionStore().apply { session = roundTripped }
        val transport = ScriptedTransport(store, true, mutableListOf(success()))
        val provider = DpopAuthProvider(roundTripped, first.signer, store, transport)

        provider.onUnauthorized(mapOf("WWW-Authenticate" to """DPoP error="invalid_token""""))

        assertTrue(transport.requests.single().outcomeInDoubt)
    }

    @Test
    fun relayedErrorClearsTheFlag() = runTest {
        val f = fixture(script = arrayOf(error(400, "invalid_request", TokenEndpointResponseOrigin.AuthorizationServer)))

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(false, f.store.session?.refreshInDoubt, "The server answered, so the token's state is known")
    }

    @Test
    fun mediatorErrorLeavesTheFlagSet() = runTest {
        val f = fixture(script = arrayOf(error(503, "mediator_upstream_timeout", TokenEndpointResponseOrigin.Mediator)))

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(true, f.store.session?.refreshInDoubt)
    }

    @Test
    fun nonceRetryIsNotMarkedInDoubt() = runTest {
        val f = fixture(
            script = arrayOf(
                error(400, "use_dpop_nonce", TokenEndpointResponseOrigin.AuthorizationServer, nonce = "n1"),
                success(),
            ),
        )

        f.refresh()

        assertFalse(f.transport.requests[1].outcomeInDoubt, "A nonce challenge proves the token was not consumed")
    }

    @Test
    fun transportThatDoesNotTrackOutcomesNeverSetsTheFlag() = runTest {
        val f = fixture(tracksRefreshOutcome = false, script = arrayOf({ throw IOException("lost") }))

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(listOf<Boolean?>(false), f.transport.inDoubtOnDiskAtSend)
        assertEquals(false, f.store.session?.refreshInDoubt)
    }

    @Test
    fun requestNotSentIsReportedAsNotConsumed() = runTest {
        val f = fixture(script = arrayOf({ throw TokenRequestNotSentException("backend unreachable") }))

        val failure = assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertTrue(failure.message.orEmpty().contains("refresh token not consumed"))
    }

    @Test
    fun requestNotSentTakesBackTheMarkItWrote() = runTest {
        val f = fixture(
            script = arrayOf(
                { throw TokenRequestNotSentException("backend unreachable") },
                success(),
            ),
        )

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(listOf<Boolean?>(true), f.transport.inDoubtOnDiskAtSend, "The mark is still written before sending")
        assertEquals(false, f.store.session?.refreshInDoubt, "A request that never left leaves no doubt on disk either")

        assertTrue(f.refresh())
        assertFalse(f.transport.requests[1].outcomeInDoubt)
    }

    @Test
    fun requestNotSentAfterAnUnknownOutcomeKeepsTheMark() = runTest {
        val f = fixture(
            script = arrayOf(
                { throw IOException("response lost") },
                { throw TokenRequestNotSentException("backend unreachable") },
                success(),
            ),
        )

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(true, f.store.session?.refreshInDoubt, "The first attempt's outcome is still unknown")
        assertTrue(f.refresh())
        assertTrue(f.transport.requests[2].outcomeInDoubt)
    }
}
