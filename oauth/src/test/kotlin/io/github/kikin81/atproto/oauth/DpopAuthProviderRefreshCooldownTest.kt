package io.github.kikin81.atproto.oauth

import io.github.kikin81.atproto.runtime.XrpcClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * A refresh that fails without ending the session used to be forgotten at
 * once, so every request answered 401 started a refresh of its own. Seen on a
 * device whose client could no longer refresh directly: 18 token requests in
 * three seconds on one cold start, every one answered 400.
 *
 * After such a failure the provider now holds further attempts back for a
 * [RefreshCooldown], and requests that arrive meanwhile fail at once.
 */
class DpopAuthProviderRefreshCooldownTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val invalidTokenChallenge = mapOf("WWW-Authenticate" to """DPoP error="invalid_token"""")

    private class Store(var session: OAuthSession?) : OAuthSessionStore {
        var clearCalls = 0
        override suspend fun load(): OAuthSession? = session
        override suspend fun save(session: OAuthSession) {
            this.session = session
        }
        override suspend fun clear() {
            clearCalls++
            session = null
        }
    }

    /**
     * A provider whose token endpoint answers from [answer], which is told the
     * number of the token request it is answering (from 1). The access token is
     * opaque, so an `invalid_token` challenge is what asks for a refresh.
     */
    private inner class Fixture(
        cooldown: (TestTimeSource) -> RefreshCooldown = { RefreshCooldown(timeSource = it) },
        answer: suspend MockRequestHandleScope.(call: Int) -> HttpResponseData,
    ) {
        val clock = TestTimeSource()
        val tokenCalls = AtomicInteger()
        val store: Store
        val provider: DpopAuthProvider

        init {
            val signer = DpopSigner.generate()
            val exported = signer.exportKeyPair()
            val session = OAuthSession(
                accessToken = "opaque-at-old",
                refreshToken = "rt_old",
                // The refresh lock is shared per DID across the process.
                did = "did:plc:cooldown-${fixtures.incrementAndGet()}",
                handle = "alice.test",
                pdsUrl = "https://pds.test",
                tokenEndpoint = "https://auth.test/token",
                clientId = "https://app.test/meta.json",
                dpopPrivateKey = exported.privateKeyEncoded,
                dpopPublicKey = exported.publicKeyEncoded,
                pdsNonce = "nonce",
            )
            store = Store(session)
            val tokenEndpoint = HttpClient(MockEngine { _ -> answer(tokenCalls.incrementAndGet()) })
            provider = DpopAuthProvider(session, signer, store, tokenEndpoint, refreshCooldown = cooldown(clock))
        }

        suspend fun refresh(): Boolean = provider.onUnauthorized(invalidTokenChallenge)
    }

    /** What the device saw: a 400 that is not `invalid_grant`, so the session stays. */
    private fun MockRequestHandleScope.rejected() = respond(
        ByteReadChannel("""{"error":"invalid_client","error_description":"client authentication required"}"""),
        HttpStatusCode.BadRequest,
        jsonHeaders,
    )

    private fun MockRequestHandleScope.rotated(call: Int) = respond(
        ByteReadChannel("""{"access_token":"at_$call","refresh_token":"rt_$call","token_type":"DPoP"}"""),
        HttpStatusCode.OK,
        jsonHeaders,
    )

    private fun MockRequestHandleScope.invalidGrant() = respond(
        ByteReadChannel("""{"error":"invalid_grant","error_description":"token has been revoked"}"""),
        HttpStatusCode.BadRequest,
        jsonHeaders,
    )

    @Test
    fun concurrent401sAroundAFailedRefreshSendOneTokenRequest() = runTest {
        val answerTheFirst = CompletableDeferred<Unit>()
        val f = Fixture { call ->
            if (call == 1) answerTheFirst.await()
            rejected()
        }

        val requests = List(18) { async { runCatching { f.refresh() } } }
        // Every request is now either sending the refresh or waiting behind it.
        testScheduler.advanceUntilIdle()
        answerTheFirst.complete(Unit)
        val outcomes = requests.awaitAll()

        assertEquals(1, f.tokenCalls.get(), "the requests waiting behind a failed refresh must not each repeat it")
        outcomes.forEach { assertIs<OAuthRefreshFailedException>(it.exceptionOrNull(), "every request fails as retryable") }
        assertEquals(0, f.store.clearCalls, "a refresh that is held back must not end the session")
        assertEquals("rt_old", f.store.session?.refreshToken)
    }

    @Test
    fun requestsThatArriveAfterAFailedRefreshDoNotStartAnother() = runTest {
        val f = Fixture { rejected() }
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        val outcomes = List(18) { async { runCatching { f.refresh() } } }.awaitAll()

        assertEquals(1, f.tokenCalls.get())
        outcomes.forEach { assertIs<OAuthRefreshFailedException>(it.exceptionOrNull()) }
    }

    @Test
    fun aRequestAfterTheCooldownTriesAgain() = runTest {
        val f = Fixture { rejected() }
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        f.clock += 2.seconds - 1.milliseconds
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        assertEquals(1, f.tokenCalls.get(), "still inside the cooldown")

        f.clock += 1.milliseconds
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        assertEquals(2, f.tokenCalls.get(), "the cooldown is over, so this request tries again")
    }

    @Test
    fun aRequestAfterTheCooldownCanSucceed() = runTest {
        val f = Fixture { call -> if (call == 1) rejected() else rotated(call) }
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        f.clock += 2.seconds

        assertTrue(f.refresh())
        assertEquals("rt_2", f.store.session?.refreshToken)
    }

    @Test
    fun theCooldownDoublesOnRepeatedFailuresUpToItsMaximum() = runTest {
        val f = Fixture { rejected() }
        var expectedCalls = 0

        for (cooldown in listOf(2, 4, 8, 16, 30, 30)) {
            assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
            assertEquals(++expectedCalls, f.tokenCalls.get(), "an attempt once the previous cooldown is over")

            f.clock += cooldown.seconds - 1.milliseconds
            assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
            assertEquals(expectedCalls, f.tokenCalls.get(), "held back for the whole ${cooldown}s")
            f.clock += 1.milliseconds
        }
    }

    @Test
    fun aSuccessfulRefreshStartsTheCooldownOver() = runTest {
        // The success keeps the refresh token, as a server that does not
        // rotate would. The failures before and after it are then for the same
        // token, and only the success in between separates them.
        val f = Fixture { call ->
            if (call == 2) {
                respond(ByteReadChannel("""{"access_token":"at_2","token_type":"DPoP"}"""), HttpStatusCode.OK, jsonHeaders)
            } else {
                rejected()
            }
        }
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        f.clock += 2.seconds
        assertTrue(f.refresh())

        // A first failure again: 2 s, where a second in a row would mean 4 s.
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        f.clock += 2.seconds
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(4, f.tokenCalls.get())
        assertEquals("rt_old", f.store.session?.refreshToken)
    }

    @Test
    fun aRequestHeldBackFailsWithTheFailureThatStartedTheCooldown() = runTest {
        val f = Fixture { rejected() }
        val original = assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        val heldBack = assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        // Not the same instance: coroutines may re-create an exception on its
        // way out of the refresh, so the caller's copy is compared by message.
        val cause = assertIs<OAuthRefreshFailedException>(heldBack.cause, "the reason the refresh is not being retried")
        assertEquals(original.message, cause.message)
        assertTrue(heldBack.message!!.contains("invalid_client"), "got: ${heldBack.message}")
    }

    @Test
    fun aNetworkFailureStartsTheCooldownToo() = runTest {
        val f = Fixture { throw IOException("connection reset") }
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        assertEquals(1, f.tokenCalls.get())
    }

    @Test
    fun invalidGrantAfterTheCooldownStillEndsTheSession() = runTest {
        val f = Fixture { call -> if (call == 1) rejected() else invalidGrant() }
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        f.clock += 2.seconds

        assertFailsWith<OAuthSessionExpiredException> { f.refresh() }
        assertEquals(1, f.store.clearCalls)

        // Terminal from here on: the answer is "signed out", not "retry later".
        assertFailsWith<OAuthSessionExpiredException> { f.refresh() }
        assertEquals(2, f.tokenCalls.get())
        assertEquals(1, f.store.clearCalls)
    }

    @Test
    fun aRotationByAnotherProviderIsAdoptedDuringTheCooldown() = runTest {
        val f = Fixture { rejected() }
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }

        // Another client of the same account refreshed and saved its tokens.
        f.store.session = f.store.session?.copy(accessToken = "at_other", refreshToken = "rt_other")

        assertTrue(f.refresh(), "there is a usable token now, so the request must retry with it")
        assertEquals(1, f.tokenCalls.get())

        // The cooldown belonged to the token that failed, not to this one.
        assertFailsWith<OAuthRefreshFailedException> { f.refresh() }
        assertEquals(2, f.tokenCalls.get())
    }

    @Test
    fun noCooldownTriesOnEveryRequest() = runTest {
        val f = Fixture(cooldown = { RefreshCooldown.None }) { rejected() }

        repeat(3) { assertFailsWith<OAuthRefreshFailedException> { f.refresh() } }

        assertEquals(3, f.tokenCalls.get())
    }

    /** The device case, through [XrpcClient]: one screen's worth of requests, all answered 401. */
    @Test
    fun aBurstOfRejectedRequestsCostsOneTokenRequest() = runTest {
        val f = Fixture { rejected() }
        val pdsRequests = AtomicInteger()
        val pds = MockEngine { _ ->
            pdsRequests.incrementAndGet()
            respond(
                ByteReadChannel("""{"error":"InvalidToken","message":"Invalid token"}"""),
                HttpStatusCode.Unauthorized,
                headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.WWWAuthenticate to listOf("""DPoP error="invalid_token", error_description="Invalid token""""),
                ),
            )
        }
        val client = XrpcClient(baseUrl = "https://pds.test", httpClient = HttpClient(pds), authProvider = f.provider)

        val outcomes = List(18) { n ->
            async {
                runCatching {
                    client.query(
                        nsid = "app.bsky.test.query$n",
                        params = Unit,
                        paramsSerializer = Unit.serializer(),
                        responseSerializer = JsonObject.serializer(),
                    )
                }
            }
        }.awaitAll()

        assertEquals(1, f.tokenCalls.get(), "18 rejected requests, one refresh attempt")
        assertEquals(18, pdsRequests.get(), "no request is re-sent without a new token")
        outcomes.forEach { assertIs<OAuthRefreshFailedException>(it.exceptionOrNull()) }
    }

    private companion object {
        val fixtures = AtomicInteger()
    }
}
