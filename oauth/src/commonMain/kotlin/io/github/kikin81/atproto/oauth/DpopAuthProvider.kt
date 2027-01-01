package io.github.kikin81.atproto.oauth

import io.github.kikin81.atproto.runtime.AuthProvider
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.TimeMark

internal expect fun Throwable.isPlatformPreSendFailure(): Boolean

/**
 * [AuthProvider] implementation that attaches DPoP proof-of-possession
 * headers on every XRPC request and handles token refresh transparently.
 *
 * On each request, produces:
 * - `Authorization: DPoP <access_token>`
 * - `DPoP: <signed-jwt-proof>` (with `ath`, `htm`, `htu`, `nonce`)
 *
 * When the PDS responds with HTTP 401:
 * - If `DPoP-Nonce` header is present → stores the nonce, retries
 * - If the access token is expired, or the 401 challenges it with
 *   `WWW-Authenticate: DPoP error="invalid_token"` → refreshes via the token
 *   endpoint with the DPoP-bound refresh token, retries. Any other 401 does
 *   not refresh: every rotation spends a single-use token, and a rotation
 *   whose response is lost ends the session on the next replay
 * - If the request was sent with an access token the session has since
 *   replaced (a refresh finished while it was in flight) → retries with the
 *   current token and does not refresh again
 * - If the refresh token is revoked (`error=invalid_grant`) → clears the
 *   session, throws [OAuthSessionExpiredException]
 * - If a successful refresh names a different account → clears the linked
 *   session, throws [OAuthAccountMismatchException]
 * - Otherwise (network error, 5xx/429, unparseable/captive-portal body, or any
 *   non-`invalid_grant` error) → throws the retryable
 *   [OAuthRefreshFailedException] and LEAVES THE SESSION INTACT, so a flaky
 *   connection can't sign the user out. The next refresh then waits for a
 *   [RefreshCooldown]; a 401 that asks for one meanwhile throws the same
 *   exception without sending anything, so a burst of rejected requests
 *   costs one token request and not one each
 *
 * Refresh operations are serialized with one [Mutex] per account (DID),
 * shared by every provider in the process, so two clients built from the
 * same session cannot spend the same refresh token at once.
 */
class DpopAuthProvider(
    // Written under refreshMutex, but read without it (authHeaders,
    // isAccessTokenExpired, snapshotting) — @Volatile guarantees those
    // unlocked reads observe the latest rotation across threads.
    @Volatile private var session: OAuthSession,
    private val signer: DpopSigner,
    private val sessionStore: OAuthSessionStore,
    /**
     * How the refresh request reaches the token endpoint. See
     * [TokenEndpointTransport].
     *
     * Whatever sends the request should not silently re-send one whose
     * connection dropped (OkHttp: `retryOnConnectionFailure(false)`): a
     * re-sent refresh replays a token the server may already have consumed.
     *
     * It should also be bounded by a request timeout — Ktor's `HttpTimeout`
     * plugin, or timeouts configured on the engine. This library installs
     * neither and cannot enforce it, so it is the caller's responsibility.
     *
     * It matters more here than for an ordinary request: the refresh runs under
     * `NonCancellable`, because once the token endpoint has been POSTed the
     * refresh token is consumed server-side and abandoning the call would
     * strand the rotation. That removes cancellation as an escape hatch, so a
     * timeout is what bounds a hung socket. An unbounded transport will hold
     * the calling coroutine until the socket resolves on its own.
     */
    private val refreshTransport: TokenEndpointTransport,
    private val json: Json = Json { ignoreUnknownKeys = true },
    /**
     * Invoked when persisting a rotated session fails even after one retry.
     * By then the server has already consumed the old refresh token, so the
     * in-memory session is the only valid copy: the provider keeps serving it
     * and reports the durability gap here (e.g. to a crash reporter) instead
     * of throwing. If the process dies before a later save succeeds, the
     * persisted refresh token is stale and the next cold-start refresh will
     * be rejected as reuse (`invalid_grant`).
     */
    private val onPersistFailure: (Throwable) -> Unit = {},
    /**
     * How long to hold back the next refresh after one failed without ending
     * the session. Requests answered 401 meanwhile fail at once with
     * [OAuthRefreshFailedException]. See [RefreshCooldown].
     */
    private val refreshCooldown: RefreshCooldown = RefreshCooldown(),
) : AuthProvider {

    /**
     * Refreshes by posting directly to the token endpoint with [refreshClient]
     * — the behaviour of a public client. Equivalent to passing a
     * [DirectTokenEndpointTransport] built from that client, so the same
     * requirements apply to it: no silent re-sends, and a request timeout.
     */
    constructor(
        session: OAuthSession,
        signer: DpopSigner,
        sessionStore: OAuthSessionStore,
        refreshClient: HttpClient,
        json: Json = Json { ignoreUnknownKeys = true },
        onPersistFailure: (Throwable) -> Unit = {},
        refreshCooldown: RefreshCooldown = RefreshCooldown(),
    ) : this(
        session = session,
        signer = signer,
        sessionStore = sessionStore,
        refreshTransport = DirectTokenEndpointTransport(refreshClient),
        json = json,
        onPersistFailure = onPersistFailure,
        refreshCooldown = refreshCooldown,
    )

    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
        session: OAuthSession,
        signer: DpopSigner,
        sessionStore: OAuthSessionStore,
        refreshTransport: TokenEndpointTransport,
        json: Json = Json { ignoreUnknownKeys = true },
        onPersistFailure: (Throwable) -> Unit = {},
    ) : this(session, signer, sessionStore, refreshTransport, json, onPersistFailure, RefreshCooldown())

    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
        session: OAuthSession,
        signer: DpopSigner,
        sessionStore: OAuthSessionStore,
        refreshClient: HttpClient,
        json: Json = Json { ignoreUnknownKeys = true },
        onPersistFailure: (Throwable) -> Unit = {},
    ) : this(session, signer, sessionStore, refreshClient, json, onPersistFailure, RefreshCooldown())

    private val refreshState = RefreshLocks.forDid(session.did)
    private val refreshMutex = refreshState.mutex
    private val loginKey = LoginKey(session.clientId, session.issuer, session.pdsUrl, session.tokenEndpoint, sha256(session.dpopPublicKey).base64Url())

    /**
     * Latches before clearing a revoked or mismatched session.
     * Written and read under [refreshMutex].
     *
     * The in-memory [session] is deliberately NOT mutated on failure, so
     * neither dedup check in [refreshTokensSingleFlight] can tell a terminal
     * failure apart from "nothing has happened yet": `rotatedWhileWaiting`
     * sees unchanged tokens, and [adoptStoredSessionIfRotated] sees an empty
     * store and reports "no rotation". Without this latch every coalesced
     * waiter re-POSTs the dead refresh token and duplicate-clears, and any
     * later nonce rotation re-saves the dead session over the cleared store.
     */
    private var sessionTerminallyExpired = false

    /**
     * The last refresh that failed without ending the session, until a refresh
     * succeeds. `null` when there is none. Written and read under
     * [refreshMutex].
     */
    private var failedRefresh: FailedRefresh? = null

    @Volatile
    private var pdsNonce: String? = session.pdsNonce

    @Volatile
    private var authServerNonce: String? = session.authServerNonce

    /**
     * `true` when an earlier attempt with the current refresh token ended
     * without a definitive answer. Starts from what was persisted, so it
     * survives a process restart. Written and read under [refreshMutex].
     */
    private var priorRefreshOutcomeUnknown = session.refreshInDoubt

    // Direct callers may supply the first session before anything has been stored.
    // AtOAuth clients always have an established login, even before their first 401.
    internal var requireStoredLogin = false

    override suspend fun authHeaders(method: String, url: String): Map<String, String> {
        val accessToken = session.accessToken
        val ath = DpopSigner.accessTokenHash(accessToken)
        val proof = signer.sign(
            method = method,
            url = url,
            accessTokenHash = ath,
            nonce = pdsNonce,
        )
        return mapOf(
            "Authorization" to "DPoP $accessToken",
            "DPoP" to proof,
        )
    }

    /**
     * A 401 reported without the headers its request carried. The token that
     * was rejected is then unknown and taken to be the session's current one.
     * [XrpcClient] calls the two-argument overload; prefer it.
     */
    override suspend fun onUnauthorized(responseHeaders: Map<String, String>): Boolean = onUnauthorized(responseHeaders, emptyMap())

    /**
     * Called by [XrpcClient] on HTTP 401. Recovers every recoverable cause in
     * one call so the single retry that [XrpcClient] performs always carries
     * fresh state. Control flow:
     *
     * 1. If the server rotated `DPoP-Nonce`, store and persist it eagerly.
     *    Persisting before any refresh attempt means a refresh that throws
     *    (e.g. transient network failure) won't lose the rotated nonce.
     * 2. Refresh if the session's current token is a JWT whose `exp` is past
     *    (or within a small skew window).
     * 3. If the request was sent with an access token the session no longer
     *    holds, a refresh finished while it was in flight. The 401 is about
     *    the old token: return `true` so the request is re-sent with the
     *    current one, and keep the refresh token unspent.
     * 4. Refresh on an explicit
     *    `WWW-Authenticate: ... error="invalid_token"` challenge.
     * 5. If only the nonce was recoverable (new nonce already persisted in
     *    step 1), return `true`.
     *    Also return `true` for a `use_dpop_nonce` challenge whose nonce is
     *    unchanged: a concurrent request stored it first, and this one was
     *    still sent with the stale nonce.
     * 6. With no challenge header and an opaque token there is no evidence
     *    either way, so refresh, as before. Any other challenge
     *    (`use_dpop_nonce` without a nonce, a rejected proof, scope),
     *    or a bare 401 against a JWT that has not expired, says nothing
     *    about the token: return `false` and keep the refresh token unspent.
     *
     * @param requestAuthHeaders What [authHeaders] returned for the rejected
     *   request. When it carries no `Authorization: DPoP <token>`, the
     *   rejected token is taken to be the session's current one.
     */
    override suspend fun onUnauthorized(
        responseHeaders: Map<String, String>,
        requestAuthHeaders: Map<String, String>,
    ): Boolean {
        // Snapshot the tokens this 401 was (at the latest) issued against,
        // before any suspension below — the single-flight check compares
        // against them to detect a rotation that lands while this call waits.
        val observed = session
        val observedAccessToken = observed.accessToken
        val observedRefreshToken = observed.refreshToken

        // The snapshot only catches a rotation that lands from here on. One
        // that finished while the request was in flight is already in it, so
        // that case needs the token the request actually carried.
        val rejectedAccessToken = requestAuthHeaders.header("Authorization")?.dpopAccessToken()
        val rotatedSinceRequestWasSent = rejectedAccessToken != null && rejectedAccessToken != observedAccessToken

        val newNonce = responseHeaders.header("DPoP-Nonce")?.takeIf { it.isNotBlank() }
        val dateHeader = responseHeaders.header("Date")
        val challenge = responseHeaders.header("WWW-Authenticate")
        if (dateHeader != null) signer.calibrateClockFromHeader(dateHeader)

        val nonceChanged = newNonce != null && newNonce != pdsNonce
        if (nonceChanged) {
            pdsNonce = newNonce
            persistNonces()
        }

        // Expiry is read from the token the session holds now, so it is a
        // reason to refresh whichever token this request carried.
        if (isAccessTokenExpired()) {
            return refreshTokensSingleFlight(observedAccessToken, observedRefreshToken)
        }

        // Every rotation spends the single-use refresh token, and the one this
        // 401 could ask for has already happened.
        if (rotatedSinceRequestWasSent) return true

        if (challenge?.hasChallengeError(INVALID_TOKEN) == true) {
            return refreshTokensSingleFlight(observedAccessToken, observedRefreshToken)
        }

        if (nonceChanged) return true

        // Requests sent together with a stale nonce all get a 401 with the same
        // new nonce. Only the first sees it as changed, so the rest must still
        // retry. This retries the request only and never spends the refresh token.
        if (newNonce != null && challenge?.hasChallengeError(USE_DPOP_NONCE) == true) return true

        val noEvidenceEitherWay = challenge == null && accessTokenExpiry() == null
        if (noEvidenceEitherWay) {
            return refreshTokensSingleFlight(observedAccessToken, observedRefreshToken)
        }
        return false
    }

    private fun Map<String, String>.header(name: String): String? = entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    /**
     * The token of an `Authorization: DPoP <token>` value, as [authHeaders]
     * writes it. `null` for any other scheme or an empty token, so a header
     * this provider did not produce is never read as a replaced token.
     */
    private fun String.dpopAccessToken(): String? {
        val scheme = substringBefore(' ')
        val token = substringAfter(' ', missingDelimiterValue = "").trim()
        return token.takeIf { scheme.equals(DPOP_SCHEME, ignoreCase = true) && it.isNotEmpty() }
    }

    /**
     * Whether any challenge in a `WWW-Authenticate` value carries this `error`
     * auth-param (RFC 6750 §3). A header can list several challenges, so every
     * `error` counts, not only the first.
     */
    private fun String.hasChallengeError(error: String): Boolean = CHALLENGE_ERROR.findAll(this).any { match ->
        val (quoted, token) = match.destructured
        quoted.ifEmpty { token } == error
    }

    /**
     * Serializes refreshes AND coalesces redundant ones. AT Proto refresh
     * tokens are single-use: replaying an already-consumed token trips the
     * auth server's reuse detection and revokes the entire session
     * (`invalid_grant`), so every avoidable rotation is a logout risk avoided.
     *
     * Inside the lock, three checks run before any network call:
     * 1. **In-flight dedup** — if the in-memory tokens changed while this
     *    caller waited on the mutex, a prior waiter already rotated; adopt
     *    that result and skip the redundant POST.
     * 2. **Cross-instance dedup** — if the shared [sessionStore] holds a
     *    session (same DID) with a different refresh token, another provider
     *    instance already rotated. Adopt the stored session instead of
     *    replaying this instance's now-consumed token.
     * 3. **Cooldown** — if the last attempt with this refresh token failed
     *    and its [RefreshCooldown] is still running, fail the same way
     *    without sending. See [throwIfCoolingDown].
     */
    private suspend fun refreshTokensSingleFlight(
        observedAccessToken: String,
        observedRefreshToken: String,
    ): Boolean {
        refreshMutex.withLock {
            // A prior waiter already proved this refresh token dead. Replaying
            // it would re-trip reuse detection and duplicate the clear; the
            // terminal outcome is shared across the coalesced set, exactly as
            // a successful rotation is.
            if (sessionTerminallyExpired) throw OAuthSessionExpiredException(TERMINAL_MESSAGE)

            val rotatedWhileWaiting =
                session.accessToken != observedAccessToken ||
                    session.refreshToken != observedRefreshToken
            if (rotatedWhileWaiting) return true

            val stored = linkedSession() ?: return false
            if (adoptStoredSessionIfRotated(stored)) {
                pdsNonce = session.pdsNonce
                return true
            }

            throwIfCoolingDown()

            // NonCancellable from here down, and NOT a line earlier. Everything
            // above is either a cheap local check or a wait on the mutex, where
            // a cancelled caller has caused no server-side effect and should be
            // free to give up. Once the token endpoint is POSTed the refresh
            // token is CONSUMED and a new one issued, so abandoning the call
            // does not undo anything — it only loses the replacement, leaving
            // the store holding a token the server will reject as reuse
            // (RFC 9700) on the next attempt. In the field the canceller was a
            // WorkManager CoroutineWorker being stopped mid-poll, and the user
            // was silently signed out minutes later.
            //
            // Bounded by the refresh client's request timeout, not by
            // withTimeout: a timeout wrapper here would reintroduce the very
            // cancellation this exists to prevent. See [refreshTransport].
            return withContext(NonCancellable) { refreshTokensOrStartCooldown() }
        }
    }

    /**
     * MUST be called with [refreshMutex] held. Throws the retryable error
     * without sending anything while the cooldown that followed a failed
     * refresh is running. The requests that waited on the mutex behind that
     * refresh arrive here too, so they share its failure, as they would have
     * shared a rotation.
     *
     * The cooldown belongs to the refresh token that failed. A session with a
     * different one (adopted from the store, or signed in again) is not held
     * back by it.
     */
    private fun throwIfCoolingDown() {
        val failed = failedRefresh?.takeIf { it.refreshToken == session.refreshToken } ?: return
        val remaining = failed.cooldown - failed.at.elapsedNow()
        if (!remaining.isPositive()) return
        throw OAuthRefreshFailedException(
            "Refresh not retried for another $remaining, because the last attempt failed: ${failed.cause.message}",
            failed.cause,
        )
    }

    /**
     * MUST be called with [refreshMutex] held. Runs [refreshTokens] and
     * remembers a failure that leaves the session intact, so the next attempt
     * waits for [refreshCooldown]. Terminal failures bypass this cooldown.
     */
    private suspend fun refreshTokensOrStartCooldown(): Boolean {
        val refreshToken = session.refreshToken
        val refreshed = try {
            refreshTokens()
        } catch (e: OAuthRefreshFailedException) {
            val failuresInARow = 1 + (failedRefresh?.takeIf { it.refreshToken == refreshToken }?.failuresInARow ?: 0)
            failedRefresh = FailedRefresh(
                refreshToken = refreshToken,
                cause = e,
                at = refreshCooldown.timeSource.markNow(),
                cooldown = refreshCooldown.after(failuresInARow),
                failuresInARow = failuresInARow,
            )
            throw e
        }
        failedRefresh = null
        return refreshed
    }

    /**
     * MUST be called with [refreshMutex] held. If the shared [sessionStore]
     * holds a same-DID session whose refresh token differs from the in-memory
     * one, another provider instance already rotated — adopt its tokens (and
     * its auth-server nonce) instead of ever re-using this instance's
     * now-consumed refresh token. The caller decides what happens to
     * [pdsNonce], which may be fresher locally than in the store.
     */
    private fun adoptStoredSessionIfRotated(stored: OAuthSession): Boolean {
        refreshState.pending[loginKey]?.let { rotation ->
            // A save may have committed before throwing. Keep only the stale pair
            // still visible in the store, even across consecutive failed saves.
            val observed = stored.tokenFingerprint()
            rotation.replaced.removeAll { it != observed }
            if (rotation.replaced.isNotEmpty()) {
                // Only the holder of the replacement can repair this login. A
                // stale peer must neither spend the token nor write its nonces.
                if (session.tokenFingerprint() != rotation.replacement) {
                    throw OAuthRefreshFailedException("Waiting for the rotated session to be saved")
                }
                return false
            }
            refreshState.pending.remove(loginKey)
        }
        if (stored.refreshToken == session.refreshToken && stored.accessToken == session.accessToken) {
            // Another provider may have lost a response without changing tokens.
            if (stored.refreshInDoubt) {
                priorRefreshOutcomeUnknown = true
                if (!session.refreshInDoubt) session = session.copy(refreshInDoubt = true)
            }
            return false
        }
        session = stored
        authServerNonce = stored.authServerNonce
        signer.clockOffsetSeconds = stored.clockOffsetSeconds
        priorRefreshOutcomeUnknown = stored.refreshInDoubt
        return true
    }

    // A relink may have the same DID but a different signing key. Never save a late
    // nonce or refresh response over that login, or resurrect a cleared session.
    private suspend fun linkedSession(): OAuthSession? {
        val stored = sessionStore.load() ?: return if (requireStoredLogin) null else session
        requireStoredLogin = true
        return stored.takeIf(session::sameLogin)
    }

    // A provider's DID lock does not protect the slot from another account's
    // login or from logout. Recheck inside every write, including retries.
    private suspend fun saveIfLinked(): Boolean = sessionMutationMutex.withLock {
        if (linkedSession() == null) return false
        sessionStore.save(session)
        refreshState.pending.remove(loginKey)
        requireStoredLogin = true
        true
    }

    /**
     * An expires_in lifetime uses the device clock; an older JWT's exp uses the server clock.
     * Without either hint, avoid spending a refresh token on a nonce challenge.
     */
    private fun isAccessTokenExpired(skewSeconds: Long = 30): Boolean {
        val exp = accessTokenExpiry() ?: return false
        val now = Clock.System.now().epochSeconds + if (session.accessTokenExpiresAt != null) 0L else signer.clockOffsetSeconds
        return exp <= now + skewSeconds
    }

    /** Prefer the authorization server's lifetime, falling back to exp for old sessions. */
    @OptIn(ExperimentalEncodingApi::class)
    private fun accessTokenExpiry(): Long? = session.accessTokenExpiresAt ?: try {
        val parts = session.accessToken.split('.')
        if (parts.size != 3) {
            null
        } else {
            val payload = Base64.UrlSafe.decode(parts[1].padBase64()).decodeToString()
            json.parseToJsonElement(payload).jsonObject["exp"]?.jsonPrimitive?.long
        }
    } catch (_: Exception) {
        null
    }

    private fun String.padBase64(): String = when (length % 4) {
        0 -> this
        2 -> "$this=="
        3 -> "$this="
        else -> this
    }

    private suspend fun refreshTokens(): Boolean {
        val response = sendRefresh(failureContext = "") ?: return false
        if (response.isSuccess()) return applyRefreshResponse(response)
        if (linkedSession() == null) return false

        // Classify before deciding to retry: both the nonce-retry decision and
        // the terminal split need the `error` field.
        val error = parseErrorField(response)

        // A nonce may rotate on any response; only a use_dpop_nonce error
        // warrants resending a single-use refresh token.
        //
        // An explicit `invalid_grant` is terminal even when the server ALSO
        // rotated a nonce: retrying would re-POST the refresh token the server
        // just rejected, and replaying a single-use refresh token is precisely
        // what trips AT Proto reuse detection. Classify first, retry second.
        //
        // Only the authorization server issues nonce challenges. A nonce on an
        // answer from anything in between is not one to sign with.
        val nonceHeader = response.dpopNonce
        val isNonceRetryStatus = response.status == HTTP_UNAUTHORIZED || response.status == HTTP_BAD_REQUEST
        val canRetryWithNonce =
            response.isFromAuthorizationServer() && error == USE_DPOP_NONCE && isNonceRetryStatus && !nonceHeader.isNullOrBlank()
        if (canRetryWithNonce) {
            signer.calibrateClockFromHeader(response.serverDate)
            authServerNonce = nonceHeader
            return refreshTokensWithNonce()
        }

        failRefresh(response, error)
    }

    private suspend fun refreshTokensWithNonce(): Boolean {
        val response = sendRefresh(failureContext = " (nonce retry)") ?: return false
        if (response.isSuccess()) return applyRefreshResponse(response)
        if (linkedSession() == null) return false
        failRefresh(response, parseErrorField(response))
    }

    /** Tokens only ever come from the authorization server, whatever a status says. */
    private fun TokenEndpointResponse.isSuccess(): Boolean = status == HTTP_OK && isFromAuthorizationServer()

    private fun TokenEndpointResponse.isFromAuthorizationServer(): Boolean = origin == TokenEndpointResponseOrigin.AuthorizationServer

    /**
     * Extracts the OAuth `error` field (RFC 6749 §5.2) from a response body.
     * Returns `null` for an unparseable body (proxy/captive-portal HTML),
     * which the caller must treat as transient rather than as a rejection.
     */
    private fun parseErrorField(response: TokenEndpointResponse): String? = runCatching {
        json.parseToJsonElement(response.body).jsonObject["error"]?.jsonPrimitive?.content
    }.getOrNull()

    private suspend fun sendRefresh(failureContext: String): TokenEndpointResponse? {
        val proof = signer.sign(
            method = "POST",
            url = session.tokenEndpoint,
            nonce = authServerNonce,
        )
        val outcomeInDoubt = priorRefreshOutcomeUnknown
        if (!markRefreshInDoubt()) return null
        val response = try {
            refreshTransport.send(
                TokenEndpointRequest(
                    kind = TokenEndpointRequestKind.Refresh,
                    endpointUrl = session.tokenEndpoint,
                    issuer = session.issuer ?: issuerFromEndpoint(session.tokenEndpoint),
                    formParameters = mapOf(
                        "grant_type" to "refresh_token",
                        "refresh_token" to session.refreshToken,
                        "client_id" to (session.clientId ?: ""),
                    ),
                    dpopProof = proof,
                    clientAuthKid = session.clientAuthKid,
                    outcomeInDoubt = outcomeInDoubt,
                ),
            )
        } catch (e: CancellationException) {
            throw e // never swallow cooperative cancellation
        } catch (e: Exception) {
            // Transient network failure — the refresh token isn't necessarily
            // invalid. Retryable; do NOT clear the session. Pre-send failures
            // (DNS, connect) are flagged: the request never reached the server,
            // so the single-use refresh token was provably NOT consumed and a
            // retry with the same token is safe. Post-send failures (response
            // lost) stay ambiguous — the server may have already rotated.
            val notSent = e is TokenRequestNotSentException || isPreSendFailure(e)
            // A request that never left adds no doubt of its own: whatever was
            // known about this token before the attempt still holds. If this
            // attempt wrote the mark, take it back, or a restart would find a
            // doubt on disk that nothing justifies and keep the token off
            // routes that are perfectly safe for it.
            if (notSent) {
                priorRefreshOutcomeUnknown = outcomeInDoubt
                if (!outcomeInDoubt) clearRefreshInDoubt()
            }
            val notConsumed = if (notSent) " (request not sent; refresh token not consumed)" else ""
            throw OAuthRefreshFailedException("Refresh request failed$failureContext$notConsumed", e)
        }
        // The authorization server answered, so this token's state is known
        // again: either it was rotated (success) or it was not consumed.
        if (response.isFromAuthorizationServer()) priorRefreshOutcomeUnknown = false
        return response
    }

    /**
     * Records, durably and BEFORE the request leaves, that this refresh
     * token's outcome is about to become unknown. If the response is then
     * lost — or the process dies waiting for it — the next attempt can tell
     * the transport the token may already be spent, so it is not sent by a
     * route that would replay it. A no-op for a transport that does not ask
     * for this, and when the mark is already on disk (a nonce retry).
     */
    private suspend fun markRefreshInDoubt(): Boolean {
        if (!refreshTransport.tracksRefreshOutcome) return true
        priorRefreshOutcomeUnknown = true
        if (session.refreshInDoubt) return true
        session = session.copy(refreshInDoubt = true, authServerNonce = authServerNonce, pdsNonce = pdsNonce)
        try {
            return saveIfLinked()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The refresh itself is still worth attempting: a store that
            // cannot take this write is reported, not allowed to strand the
            // session on an expired access token.
            onPersistFailure(e)
            return true
        }
    }

    /**
     * Pre-send only when every attempt failed before reaching the server.
     * OkHttp re-sends a request whose connection dropped mid-flight and keeps
     * the earlier failure as suppressed; a DNS failure on that retry says
     * nothing about the first POST, which may already have consumed the token.
     * kotlinx.coroutines can re-create an exception with the original as its
     * cause, so a same-type cause's suppressed list counts too, but not the
     * rest of the chain: a genuine DNS failure has a platform cause of its own.
     */
    private fun isPreSendFailure(e: Exception): Boolean {
        val original = e.cause?.takeIf { it::class == e::class }
        val earlier = e.suppressedExceptions + original?.suppressedExceptions.orEmpty()
        return e.isPreSendType() && earlier.all { it.isPreSendType() }
    }

    private fun Throwable.isPreSendType(): Boolean = this is ConnectTimeoutException || isPlatformPreSendFailure()

    /** Callers guarantee [response] is a success from the authorization server; anything else goes to [failRefresh]. */
    private suspend fun applyRefreshResponse(response: TokenEndpointResponse): Boolean {
        val tokenResponse = try {
            json.decodeFromString(TokenResponse.serializer(), response.body)
        } catch (_: SerializationException) {
            if (refreshTransport.tracksRefreshOutcome) priorRefreshOutcomeUnknown = true
            throw OAuthRefreshFailedException("Invalid token response")
        }
        if (session.did != null && tokenResponse.sub != null && tokenResponse.sub != session.did) {
            // The old token may be spent, but its replacement belongs to another account.
            val mismatch = OAuthAccountMismatchException("Refresh token subject does not match the linked account")
            try {
                expireLinkedSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mismatch.addSuppressed(e)
            }
            throw mismatch
        }
        if (!response.replayed) signer.calibrateClockFromHeader(response.serverDate)
        response.dpopNonce?.takeIf { it.isNotBlank() }?.let { authServerNonce = it }
        // A successful response spent the previous token. Keep the replacement
        // before even reading the store: the identity check itself can fail.
        val previous = session.tokenFingerprint()
        session = session.copy(
            accessToken = tokenResponse.access_token,
            refreshToken = tokenResponse.refresh_token ?: session.refreshToken,
            authServerNonce = authServerNonce,
            pdsNonce = pdsNonce,
            clockOffsetSeconds = signer.clockOffsetSeconds,
            refreshInDoubt = false,
            clientAuthMethod = response.clientAuthMethod ?: session.clientAuthMethod,
            // Recorded once, and only when the client is reported confidential:
            // while it is public the server binds the session to nothing. Never
            // replaced, because the server deletes a session refreshed with a
            // different key.
            clientAuthKid = session.clientAuthKid
                ?: response.clientAuthKid.takeIf { response.clientAuthMethod == CLIENT_AUTH_PRIVATE_KEY_JWT },
            accessTokenExpiresAt = if (response.replayed) null else tokenResponse.expiresAt(),
        )
        val replaced = refreshState.pending[loginKey]?.replaced ?: mutableSetOf()
        replaced += previous
        refreshState.pending[loginKey] = PendingRotation(replaced, session.tokenFingerprint())
        return persistRotatedSession()
    }

    /**
     * Persists the rotated session, retrying once. A rotation the server has
     * already performed must never be failed client-side: throwing here would
     * fail a request that holds a perfectly good token and push callers toward
     * replaying the consumed refresh token (reuse detection → session
     * revocation). A persist that fails both attempts is reported through
     * [onPersistFailure] and otherwise swallowed — the in-memory session
     * stays authoritative until a newer stored rotation is observed.
     */
    private suspend fun persistRotatedSession(): Boolean {
        try {
            if (!saveIfLinked()) return false
        } catch (e: CancellationException) {
            throw e
        } catch (firstFailure: Exception) {
            try {
                if (!saveIfLinked()) return false
            } catch (e: CancellationException) {
                throw e
            } catch (retryFailure: Exception) {
                retryFailure.addSuppressed(firstFailure)
                onPersistFailure(retryFailure)
                return true
            }
        }
        return true
    }

    private suspend fun expireLinkedSession() {
        // Latch before any store operation: even a failed read or clear must not
        // let a waiter replay the token or a later nonce write restore it.
        sessionTerminallyExpired = true
        sessionMutationMutex.withLock {
            if (linkedSession() != null) sessionStore.clear()
            refreshState.pending.remove(loginKey)
        }
    }

    /**
     * Terminates a refresh that did not succeed. Clears the session and throws
     * [OAuthSessionExpiredException] ONLY when the authorization server itself
     * reports the refresh token is revoked/expired (`error=invalid_grant`,
     * RFC 6749 §5.2).
     *
     * Every other failure — 5xx, 429, 408, a proxy/captive-portal body, any
     * non-`invalid_grant` error, or ANY answer that did not come from the
     * authorization server — is treated as transient: throw the retryable
     * [OAuthRefreshFailedException] and leave the session intact so a later
     * request can refresh cleanly. This is what keeps a flaky connection, or
     * a misbehaving backend in front of the server, from silently signing the
     * user out.
     */
    private suspend fun failRefresh(response: TokenEndpointResponse, error: String?): Nothing {
        val status = response.status
        if (!response.isFromAuthorizationServer()) {
            throw OAuthRefreshFailedException(
                "Refresh not answered by the authorization server (HTTP $status${error?.let { ", error=$it" } ?: ""})",
            )
        }
        if (error == INVALID_GRANT && (status == HTTP_BAD_REQUEST || status == HTTP_UNAUTHORIZED)) {
            expireLinkedSession()
            throw OAuthSessionExpiredException("Refresh token revoked (invalid_grant, HTTP $status)")
        }
        clearRefreshInDoubt()
        throw OAuthRefreshFailedException(
            "Refresh failed (HTTP $status${error?.let { ", error=$it" } ?: ""})",
        )
    }

    /**
     * The authorization server rejected the request without consuming the
     * refresh token, so the doubt recorded by [markRefreshInDoubt] is over.
     * Best effort: a mark left on disk only makes the next attempt more
     * cautious than it needs to be.
     */
    private suspend fun clearRefreshInDoubt() {
        if (!session.refreshInDoubt) return
        session = session.copy(refreshInDoubt = false)
        try {
            saveIfLinked()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onPersistFailure(e)
        }
    }

    /**
     * Persists the freshly-rotated nonces under [refreshMutex]. Adoption runs
     * first: if another instance sharing the [sessionStore] already rotated
     * the tokens, saving this instance's in-memory session verbatim would
     * overwrite the store's only valid refresh token with a consumed one —
     * re-arming the replay → reuse-detection → `invalid_grant` logout. After
     * adoption the save is a pure nonce update on top of the latest tokens
     * ([pdsNonce] stays local: the nonce from this 401 is the freshest).
     */
    private suspend fun persistNonces() {
        refreshMutex.withLock {
            // Once the session is terminally expired the store has been cleared
            // and this instance's in-memory copy holds a dead refresh token.
            // Saving it would resurrect the cleared session — and because every
            // request 401s with a rotated nonce after a logout, that happens on
            // the very next request, re-arming the reuse-detection loop.
            if (sessionTerminallyExpired) return
            adoptStoredSessionIfRotated(linkedSession() ?: return)
            session = session.copy(authServerNonce = authServerNonce, pdsNonce = pdsNonce, clockOffsetSeconds = signer.clockOffsetSeconds)
            persistRotatedSession()
        }
    }
}

// File-level rather than a `private companion object`: a `const val` in a
// companion still compiles to a PUBLIC static field on the enclosing class, so
// the companion form leaked both constants into the published ABI and failed
// binary-compatibility-validator. Top-level private consts land on the file
// class as private statics instead.
private const val INVALID_GRANT = "invalid_grant"
private const val INVALID_TOKEN = "invalid_token"
private const val USE_DPOP_NONCE = "use_dpop_nonce"
private const val DPOP_SCHEME = "DPoP"
private const val HTTP_OK = 200
private const val HTTP_BAD_REQUEST = 400
private const val HTTP_UNAUTHORIZED = 401

// RFC 7235 auth-param: a case-insensitive name, optional whitespace around
// `=`, and a quoted-string or token value. `\b` before `error` and `=` after
// it keep `error_description` from matching.
private val CHALLENGE_ERROR = Regex("""\berror\s*=\s*(?:"([^"]*)"|([^\s,"]+))""", RegexOption.IGNORE_CASE)

/**
 * One refresh lock per account for the whole process, keyed by DID as the
 * reference client keys its lock. A lock per provider let two clients built
 * from the same session POST the same single-use refresh token at once.
 */
private object RefreshLocks {
    private val locks = MutableStateFlow<Map<String?, RefreshState>>(emptyMap())

    fun forDid(did: String?): RefreshState = locks.value[did] ?: locks.updateAndGet { current ->
        if (did in current) current else current + (did to RefreshState())
    }.getValue(did)
}

// Access pending only under mutex. A relink uses a new DPoP key, even for
// the same DID. Never keep credentials or references to live providers here.
private class RefreshState {
    val mutex = Mutex()
    val pending = mutableMapOf<LoginKey, PendingRotation>()
}

// Mirrors OAuthSession.sameLogin; the enclosing lock already identifies the DID.
private data class LoginKey(val clientId: String?, val issuer: String?, val pdsUrl: String?, val endpoint: String, val keyHash: String)

private class PendingRotation(val replaced: MutableSet<String>, val replacement: String)

private fun OAuthSession.tokenFingerprint(): String = sha256("${accessToken.length}:$accessToken$refreshToken".encodeToByteArray()).base64Url()

/** A refresh that failed without ending the session, and how long the next one waits because of it. */
private class FailedRefresh(
    val refreshToken: String,
    val cause: OAuthRefreshFailedException,
    val at: TimeMark,
    val cooldown: Duration,
    val failuresInARow: Int,
)

private const val TERMINAL_MESSAGE = "This session can no longer be refreshed"

@Serializable
internal data class TokenResponse(
    val access_token: String,
    val refresh_token: String? = null,
    val token_type: String? = null,
    val expires_in: Long? = null,
    val scope: String? = null,
    val sub: String? = null,
) {
    fun expiresAt(): Long? = expires_in?.let { Clock.System.now().epochSeconds + it }
}
