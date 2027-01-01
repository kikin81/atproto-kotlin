package io.github.kikin81.atproto.oauth

import io.github.kikin81.atproto.runtime.XrpcClient
import io.github.kikin81.atproto.runtime.XrpcErrorListener
import io.ktor.client.HttpClient
import io.ktor.http.URLBuilder
import io.ktor.http.parseQueryString
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock

// Different clients (even different store wrappers) can share a persistence slot.
// Serialize SDK read/modify/write operations, never discovery or network requests.
internal val sessionMutationMutex = Mutex()

// Keep pending saves and load-and-clear atomic across clients in this process,
// including clients with separate wrappers around the same pending login.
private val pendingMutex = Mutex()

/**
 * AT Protocol OAuth 2.0 flow orchestrator for public clients.
 *
 * Implements the full authorization flow: handle → DID → PDS →
 * authorization server discovery, PAR with PKCE + DPoP, browser-based
 * authorization, token exchange, and session management with transparent
 * refresh.
 *
 * Supports two entry points:
 *
 * - [beginLogin] — keyed on a user's handle/DID; full discovery chain.
 * - [beginSignup] — keyed on a known auth server (default `bsky.social`);
 *   short-circuits discovery and sends OIDC `prompt=create` so the auth
 *   server renders its signup UI. Identity is hydrated post-token-exchange.
 *
 * Both flows complete via [completeLogin] — the redirect handling is shared.
 *
 * ## Consumer usage
 *
 * ```kotlin
 * val oauth = AtOAuth(
 *     clientMetadataUrl = "https://example.app/oauth/client-metadata.json",
 *     redirectUri = "app.example:/oauth-redirect",
 *     sessionStore = mySessionStore,
 *     httpClient = myKtorClient,
 * )
 * // Login path:
 * val authUrl = oauth.beginLogin("alice.bsky.social")
 * // Signup path:
 * val signupUrl = oauth.beginSignup() // defaults to bsky.social
 * // Both paths: open the URL in a browser, then call:
 * oauth.completeLogin(redirectUri)
 * val client = oauth.createClient()
 * ```
 *
 * ## Requesting additional scopes
 *
 * To request umbrella scopes beyond the default `atproto transition:generic`
 * (e.g. `transition:chat.bsky` for Bluesky chat, `transition:email` for
 * email), pass them via [scope]. The value must be a subset of the `scope`
 * field declared in the hosted `client-metadata.json` document.
 *
 * ```kotlin
 * val oauth = AtOAuth(
 *     clientMetadataUrl = "...",
 *     redirectUri = "app.example:/oauth-redirect",
 *     sessionStore = ...,
 *     httpClient = ...,
 *     scope = "atproto transition:generic transition:chat.bsky",
 * )
 * ```
 *
 * The value must be a subset of the `scope` field declared in the hosted
 * client metadata document.
 */
class AtOAuth(
    private val clientMetadataUrl: String,
    private val redirectUri: String,
    private val sessionStore: OAuthSessionStore,
    private val httpClient: HttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val scope: String = "atproto transition:generic",
    /**
     * Forwarded to every [DpopAuthProvider] built by [createClient]: invoked
     * when persisting a rotated session fails even after a retry. See
     * [DpopAuthProvider]'s `onPersistFailure` for the durability implications.
     */
    private val onSessionPersistFailure: (Throwable) -> Unit = {},
    /**
     * Where the in-flight login lives between `beginLogin` / `beginSignup` and
     * [completeLogin].
     *
     * Defaults to memory, preserving this module's historical behaviour.
     * **Android consumers should supply a durable, encrypted store**: the
     * authorization step runs in a browser, and an OS kill during it otherwise
     * strands the login permanently — the callback returns to a process that
     * has no record of it. See [PendingAuthStore].
     */
    private val pendingStore: PendingAuthStore = InMemoryPendingAuthStore(),
    /** Injection seam for [PENDING_AUTH_TTL_MILLIS] expiry; overridden in tests. */
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /**
     * The client for the two token-endpoint POSTs that spend something
     * single-use: the token refresh and the authorization-code exchange.
     * Defaults to [httpClient].
     *
     * **Pass a client that never silently re-sends a request.** OkHttp's
     * `retryOnConnectionFailure` (on by default) re-sends a POST whose
     * connection dropped mid-flight. If the first one reached the server, the
     * refresh token or code is already spent: a re-sent refresh is a replay,
     * which AT Proto answers by deleting the whole session, and a re-sent code
     * exchange fails the login. With OkHttp, build it with
     * `retryOnConnectionFailure(false)`. Bound it with a request timeout too:
     * the refresh runs non-cancellably (see [DpopAuthProvider]).
     */
    private val tokenHttpClient: HttpClient = httpClient,
    /**
     * How the four client-authenticated requests (pushed authorization
     * request, code exchange, refresh, revocation) reach the authorization
     * server. Defaults to posting directly, with [httpClient] and
     * [tokenHttpClient] used as described above — the behaviour of a public
     * client.
     *
     * Supply a transport to send them through a token-mediating backend that
     * adds a client assertion, making the client confidential. Discovery and
     * every XRPC call still use [httpClient] directly. See
     * [TokenEndpointTransport].
     */
    tokenTransport: TokenEndpointTransport? = null,
) {

    // Keeps the pre-10.3 JVM constructors for binaries compiled against them;
    // source callers resolve to the primary constructor.
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
        clientMetadataUrl: String,
        redirectUri: String,
        sessionStore: OAuthSessionStore,
        httpClient: HttpClient,
        json: Json = Json { ignoreUnknownKeys = true },
        scope: String = "atproto transition:generic",
        onSessionPersistFailure: (Throwable) -> Unit = {},
        pendingStore: PendingAuthStore = InMemoryPendingAuthStore(),
        nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        tokenHttpClient: HttpClient = httpClient,
    ) : this(
        clientMetadataUrl = clientMetadataUrl,
        redirectUri = redirectUri,
        sessionStore = sessionStore,
        httpClient = httpClient,
        json = json,
        scope = scope,
        onSessionPersistFailure = onSessionPersistFailure,
        pendingStore = pendingStore,
        nowMillis = nowMillis,
        tokenHttpClient = tokenHttpClient,
        tokenTransport = null,
    )

    private val transport: TokenEndpointTransport =
        tokenTransport ?: DirectTokenEndpointTransport(httpClient = httpClient, singleUseHttpClient = tokenHttpClient)

    /**
     * Starts the OAuth login flow.
     *
     * 1. Resolves the handle/DID to an authorization server via the
     *    AT Protocol discovery chain.
     * 2. Generates PKCE verifier + challenge (S256).
     * 3. Generates a fresh DPoP EC P-256 keypair.
     * 4. Pushes a PAR request (handling the expected `use_dpop_nonce`
     *    401 → retry cycle transparently).
     * 5. Returns the authorization URL to open in a browser.
     *
     * @param handleOrDid The user's handle (e.g. "alice.bsky.social") or DID.
     * @return The authorization URL to open in a Custom Tab or system browser.
     */
    suspend fun beginLogin(handleOrDid: String): String {
        val discovery = DiscoveryChain(httpClient, json)
        val metadata = discovery.resolve(handleOrDid, forLogin = true)
        return startAuthFlow(
            metadata = metadata,
            loginHint = handleOrDid,
            prompt = null,
            flowOrigin = FlowOrigin.Login,
        )
    }

    /**
     * Starts the OAuth signup flow against a known authorization server.
     *
     * Unlike [beginLogin], no handle or DID is required: the auth server
     * is named directly, the discovery chain is short-circuited to fetch
     * only its metadata, and PAR carries OIDC `prompt=create` so the
     * server renders its signup UI. After the user signs up in the
     * browser and the redirect lands, [completeLogin] derives the new
     * account's DID from the token-response `sub`, then resolves the
     * handle and PDS URL from the DID document.
     *
     * @param authServer The authorization server hostname or URL.
     *   Defaults to `bsky.social`. Accepts either a bare hostname or a
     *   full `https://` URL.
     * @param requirePromptCreateSupport When `true` (the default), the
     *   module verifies that the auth server's metadata advertises
     *   `"create"` in `prompt_values_supported` and throws
     *   [OAuthSignupNotSupportedException] otherwise. Pass `false` to
     *   bypass the check for non-conformant entryways.
     * @return The authorization URL to open in a Custom Tab or system browser.
     */
    suspend fun beginSignup(
        authServer: String = "bsky.social",
        requirePromptCreateSupport: Boolean = true,
    ): String {
        val discovery = DiscoveryChain(httpClient, json)
        val metadata = discovery.resolveKnownAuthServer(authServer)
        if (requirePromptCreateSupport && !metadata.promptValuesSupported.contains("create")) {
            throw OAuthSignupNotSupportedException(
                authServerUrl = metadata.issuer,
                advertisedPromptValues = metadata.promptValuesSupported,
            )
        }
        return startAuthFlow(
            metadata = metadata,
            loginHint = null,
            prompt = "create",
            flowOrigin = FlowOrigin.Signup,
        )
    }

    private suspend fun startAuthFlow(
        metadata: AuthServerMetadata,
        loginHint: String?,
        prompt: String?,
        flowOrigin: FlowOrigin,
    ): String {
        val signer = DpopSigner.generate()
        val codeVerifier = Pkce.generateVerifier()
        val codeChallenge = Pkce.computeChallenge(codeVerifier)
        val state = randomBytes(32).base64Url()

        val parResult = pushAuthorizationRequest(
            metadata = metadata,
            signer = signer,
            codeChallenge = codeChallenge,
            state = state,
            redirectUri = redirectUri,
            loginHint = loginHint,
            prompt = prompt,
        )

        // Persisted BEFORE the caller gets the URL to open: once the browser is
        // foregrounded this process may be killed at any moment, and anything
        // written after that point is a race we would lose.
        val exported = signer.exportKeyPair()
        val pending = PendingAuth(
            state = state,
            codeVerifier = codeVerifier,
            redirectUri = redirectUri,
            flowOrigin = flowOrigin.name,
            authServerNonce = parResult.dpopNonce,
            dpopPrivateKey = exported.privateKeyEncoded,
            dpopPublicKey = exported.publicKeyEncoded,
            issuer = metadata.issuer,
            authorizationEndpoint = metadata.authorizationEndpoint,
            tokenEndpoint = metadata.tokenEndpoint,
            parEndpoint = metadata.parEndpoint,
            revocationEndpoint = metadata.revocationEndpoint,
            pdsUrl = metadata.pdsUrl,
            did = metadata.did,
            handle = metadata.handle,
            promptValuesSupported = metadata.promptValuesSupported,
            createdAtEpochMillis = nowMillis(),
            clientAuthKid = parResult.clientAuthKid,
            clockOffsetSeconds = signer.clockOffsetSeconds,
        )
        pendingMutex.withLock { pendingStore.save(pending) }

        // URLBuilder keeps any query the endpoint already carries and
        // percent-encodes both values.
        return URLBuilder(metadata.authorizationEndpoint).apply {
            parameters.append("client_id", clientMetadataUrl)
            parameters.append("request_uri", parResult.requestUri)
        }.buildString()
    }

    /**
     * Completes the OAuth login flow after the browser redirects back.
     *
     * 1. Validates the `state` parameter matches.
     * 2. Validates the `iss` parameter matches the discovered auth server.
     * 3. Exchanges the authorization code for tokens with PKCE + DPoP.
     * 4. For the login flow, verifies the `sub` (DID) in the token
     *    response matches the resolved DID from discovery. For the signup
     *    flow, accepts `sub` as authoritative and hydrates handle + PDS
     *    URL from the new DID document.
     * 5. Persists the session.
     *
     * @param redirectUri The full redirect URI from the browser callback
     *   (e.g. `myapp://oauth/callback?code=...&state=...&iss=...`).
     */
    suspend fun completeLogin(redirectUri: String) {
        // Consume before validating: the record is single-use, and clearing it
        // up front means a malformed or replayed callback cannot be retried
        // against the same PKCE verifier. Matches the pre-persistence behaviour.
        val stored = pendingMutex.withLock {
            val pending = pendingStore.load()
                ?: throw OAuthException("No pending login — call beginLogin or beginSignup first")
            pendingStore.clear()
            pending
        }

        // A persisted record outlives the process, so it can also outlive the
        // authorization code's server-side lifetime. Past the TTL there is
        // nothing to complete — fail with a distinguishable message rather than
        // letting the token endpoint reject it as an opaque invalid_grant.
        val age = nowMillis() - stored.createdAtEpochMillis
        if (age > PENDING_AUTH_TTL_MILLIS) {
            throw OAuthException(
                "Pending login expired after ${age}ms (limit ${PENDING_AUTH_TTL_MILLIS}ms) — start the login again",
            )
        }

        val pending = stored.toPendingAuthState()

        val params = parseRedirectParams(redirectUri)
        val code = params["code"] ?: throw OAuthException("Missing 'code' in redirect URI")
        val returnedState = params["state"] ?: throw OAuthException("Missing 'state' in redirect URI")
        val returnedIss = params["iss"]

        if (returnedState != pending.state) {
            throw OAuthException("State mismatch")
        }
        if (returnedIss != null && returnedIss != pending.metadata.issuer) {
            throw OAuthException(
                "Issuer mismatch: expected '${pending.metadata.issuer}', got '$returnedIss'. " +
                    "This may indicate a mix-up attack.",
            )
        }

        val exchange = exchangeCode(
            metadata = pending.metadata,
            signer = pending.signer,
            code = code,
            codeVerifier = pending.codeVerifier,
            redirectUri = pending.redirectUri,
            initialNonce = pending.authServerNonce,
            clientAuthKid = pending.clientAuthKid,
        )
        val tokenResponse = exchange.tokens

        val exported = pending.signer.exportKeyPair()
        val refreshToken = tokenResponse.refresh_token
            ?: throw OAuthException("No refresh_token in token response")

        val expiresAt = tokenResponse.expiresAt()
        fun buildSession(did: String?, handle: String?, pdsUrl: String?): OAuthSession = OAuthSession(
            accessToken = tokenResponse.access_token,
            refreshToken = refreshToken,
            did = did,
            handle = handle,
            pdsUrl = pdsUrl,
            tokenEndpoint = pending.metadata.tokenEndpoint,
            revocationEndpoint = pending.metadata.revocationEndpoint,
            clientId = clientMetadataUrl,
            dpopPrivateKey = exported.privateKeyEncoded,
            dpopPublicKey = exported.publicKeyEncoded,
            authServerNonce = exchange.dpopNonce,
            clockOffsetSeconds = pending.signer.clockOffsetSeconds,
            issuer = pending.metadata.issuer,
            // A key is recorded only once the client is reported confidential:
            // while it is public the server binds the session to nothing, and
            // pinning a key then could outlive that key.
            clientAuthKid = exchange.clientAuthKid.takeIf { exchange.clientAuthMethod == CLIENT_AUTH_PRIVATE_KEY_JWT },
            clientAuthMethod = exchange.clientAuthMethod,
            accessTokenExpiresAt = expiresAt,
        )

        // The single-use code is spent. Finish the first save even if the callback
        // is cancelled while waiting for the lock, then honour cancellation.
        suspend fun saveInitialSession(session: OAuthSession) {
            withContext(NonCancellable) {
                sessionMutationMutex.withLock { sessionStore.save(session) }
            }
            currentCoroutineContext().ensureActive()
        }

        when (pending.flowOrigin) {
            FlowOrigin.Login -> {
                if (tokenResponse.sub != null && tokenResponse.sub != pending.metadata.did) {
                    throw OAuthAccountMismatchException(
                        "Token response sub '${tokenResponse.sub}' does not match resolved DID '${pending.metadata.did}'",
                    )
                }
                // Login already has fully resolved identity — one write is enough.
                val login = buildSession(pending.metadata.did, pending.metadata.handle, pending.metadata.pdsUrl)
                saveInitialSession(login)
            }
            FlowOrigin.Signup -> {
                val signupDid = tokenResponse.sub
                    ?: throw OAuthException("Token response from signup flow has no 'sub' field")
                // Crash-resilience: persist tokens + DID before hydration runs. If
                // the process dies during the bounded backoff below, the session is
                // recoverable (the consumer can re-resolve identity off the DID).
                val signup = buildSession(did = signupDid, handle = null, pdsUrl = null)
                saveInitialSession(signup)

                val hydrated = DiscoveryChain(httpClient, json).hydrateIdentityFromDid(signupDid)
                sessionMutationMutex.withLock {
                    // Do not undo logout or replace a newer login while hydration was in flight.
                    val stored = sessionStore.load() ?: return
                    if (!signup.sameLogin(stored)) return
                    sessionStore.save(stored.copy(handle = hydrated.handle, pdsUrl = hydrated.pdsUrl))
                }
            }
        }
    }

    // Keeps the pre-9.17 JVM signature for binaries compiled against it;
    // source callers resolve to the overload below.
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    suspend fun createClient(): XrpcClient = createClient(errorListener = null)

    /**
     * Creates an authenticated [XrpcClient] from the persisted session.
     * The client uses [DpopAuthProvider] for DPoP proof-of-possession
     * on every request.
     *
     * @param errorListener Passed to the client: told about every call that
     *   finally fails, after any DPoP retry. See [XrpcErrorListener].
     */
    suspend fun createClient(errorListener: XrpcErrorListener? = null): XrpcClient {
        val session = sessionStore.load()
            ?: throw OAuthException("No session — call beginLogin/completeLogin first or restore a persisted session")
        return createClient(session, errorListener)
    }

    /** Bind the client to an already loaded login instead of reading a potentially different one. */
    suspend fun createClient(session: OAuthSession, errorListener: XrpcErrorListener? = null): XrpcClient {
        val pdsUrl = session.pdsUrl
            ?: throw OAuthException(
                "Session has no pdsUrl. This usually means a signup-flow session whose " +
                    "post-signup DID resolution did not complete; the PDS endpoint is unknown.",
            )
        val signer = DpopSigner.fromExported(
            DpopSigner.ExportedKeyPair(session.dpopPrivateKey, session.dpopPublicKey),
        )
        signer.clockOffsetSeconds = session.clockOffsetSeconds
        val authProvider = DpopAuthProvider(
            session = session,
            signer = signer,
            sessionStore = sessionStore,
            refreshTransport = transport,
            onPersistFailure = onSessionPersistFailure,
        ).apply { requireStoredLogin = true }
        return XrpcClient(
            baseUrl = pdsUrl,
            httpClient = httpClient,
            authProvider = authProvider,
            errorListener = errorListener,
        )
    }

    /**
     * Revokes the current tokens on the authorization server, then clears
     * the persisted session. If revocation fails (network error, missing
     * endpoint), the local session is still cleared.
     */
    suspend fun logout() {
        val session = sessionMutationMutex.withLock { sessionStore.load() } ?: return
        try {
            revokeToken(session)
        } finally {
            sessionMutationMutex.withLock {
                val current = sessionStore.load() ?: return@withLock
                // Signup can resolve the PDS during revocation. A new login, even
                // for the same DID, has its own proof-of-possession key.
                if (current.did == session.did &&
                    current.clientId == session.clientId &&
                    current.issuer == session.issuer &&
                    current.dpopPublicKey.contentEquals(session.dpopPublicKey)
                ) {
                    sessionStore.clear()
                }
            }
        }
    }

    private suspend fun revokeToken(session: OAuthSession) {
        val endpoint = session.revocationEndpoint ?: return
        val clientId = session.clientId ?: return
        val signer = DpopSigner.fromExported(
            DpopSigner.ExportedKeyPair(session.dpopPrivateKey, session.dpopPublicKey),
        )
        signer.clockOffsetSeconds = session.clockOffsetSeconds
        val form = mapOf(
            "token" to session.refreshToken,
            "token_type_hint" to "refresh_token",
            "client_id" to clientId,
        )
        suspend fun send(nonce: String?): TokenEndpointResponse = transport.send(
            TokenEndpointRequest(
                kind = TokenEndpointRequestKind.Revoke,
                endpointUrl = endpoint,
                issuer = session.issuer ?: issuerFromEndpoint(session.tokenEndpoint),
                formParameters = form,
                dpopProof = signer.sign(method = "POST", url = endpoint, nonce = nonce),
                clientAuthKid = session.clientAuthKid,
            ),
        )
        try {
            val response = send(session.authServerNonce)
            // Revocation may require a nonce retry
            val nonce = response.dpopNonce
            if (response.isNonceChallenge() && nonce != null) {
                signer.calibrateClockFromHeader(response.serverDate)
                send(nonce)
            }
        } catch (_: Exception) {
            // Best-effort: if revocation fails, we still clear locally
        }
    }

    // --- Internal helpers ---

    private suspend fun pushAuthorizationRequest(
        metadata: AuthServerMetadata,
        signer: DpopSigner,
        codeChallenge: String,
        state: String,
        redirectUri: String,
        loginHint: String?,
        prompt: String?,
    ): ParResult {
        val form = parParams(codeChallenge, state, redirectUri, loginHint, prompt)
        suspend fun send(nonce: String?, clientAuthKid: String?): TokenEndpointResponse = transport.send(
            TokenEndpointRequest(
                kind = TokenEndpointRequestKind.PushedAuthorization,
                endpointUrl = metadata.parEndpoint,
                issuer = metadata.issuer,
                formParameters = form,
                dpopProof = signer.sign(method = "POST", url = metadata.parEndpoint, nonce = nonce),
                clientAuthKid = clientAuthKid,
            ),
        )

        // PAR is repeatable. Keep the relay's first signing key across challenges
        // and carry the latest nonce through the browser redirect.
        var nonce: String? = null
        var kid: String? = null
        var retries = 0
        while (true) {
            val response = send(nonce, kid)
            if (!response.isFromAuthorizationServer()) throw response.authorizationFailure()
            signer.calibrateClockFromHeader(response.serverDate)
            kid = kid ?: response.clientAuthKid
            nonce = response.dpopNonce?.takeIf { it.isNotBlank() } ?: nonce
            if (response.status == HTTP_OK || response.status == HTTP_CREATED) {
                return ParResult(response.parseParResponse().request_uri, nonce, kid)
            }
            if (!response.isNonceChallenge() || retries >= 3) throw response.authorizationFailure()
            retries++
        }
    }

    private fun TokenEndpointResponse.parseParResponse(): ParResponse = try {
        json.decodeFromString(ParResponse.serializer(), body)
    } catch (_: SerializationException) {
        throw authorizationFailure()
    }

    private fun TokenEndpointResponse.authorizationFailure(): OAuthStartException = OAuthStartException(OAuthStartException.Stage.Authorization, status, oauthError())

    private fun TokenEndpointResponse.oauthError(): String? = try {
        if (isFromAuthorizationServer()) ((json.parseToJsonElement(body) as? JsonObject)?.get("error") as? JsonPrimitive)?.content else null
    } catch (_: SerializationException) {
        null
    }

    private fun parParams(
        codeChallenge: String,
        state: String,
        redirectUri: String,
        loginHint: String?,
        prompt: String?,
    ): Map<String, String> = buildMap {
        put("client_id", clientMetadataUrl)
        put("response_type", "code")
        put("redirect_uri", redirectUri)
        put("scope", scope)
        put("state", state)
        put("code_challenge", codeChallenge)
        put("code_challenge_method", "S256")
        if (loginHint != null) put("login_hint", loginHint)
        if (prompt != null) put("prompt", prompt)
    }

    private suspend fun exchangeCode(
        metadata: AuthServerMetadata,
        signer: DpopSigner,
        code: String,
        codeVerifier: String,
        redirectUri: String,
        initialNonce: String?,
        clientAuthKid: String?,
    ): CodeExchangeResult {
        val form = mapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "code_verifier" to codeVerifier,
            "redirect_uri" to redirectUri,
            "client_id" to clientMetadataUrl,
        )
        suspend fun send(nonce: String?): TokenEndpointResponse = transport.send(
            TokenEndpointRequest(
                kind = TokenEndpointRequestKind.CodeExchange,
                endpointUrl = metadata.tokenEndpoint,
                issuer = metadata.issuer,
                formParameters = form,
                dpopProof = signer.sign(method = "POST", url = metadata.tokenEndpoint, nonce = nonce),
                // The server binds the pushed request to the key that signed
                // it, so the exchange must name that same key.
                clientAuthKid = clientAuthKid,
            ),
        )
        fun TokenEndpointResponse.toResult(nonce: String?) = CodeExchangeResult(
            tokens = json.decodeFromString(TokenResponse.serializer(), body),
            dpopNonce = dpopNonce?.takeIf { it.isNotBlank() } ?: nonce,
            clientAuthKid = this.clientAuthKid ?: clientAuthKid,
            clientAuthMethod = clientAuthMethod,
        )

        // The authorization code is single-use: bsky.social's auth server
        // consumes it even when it rejects the request for use_dpop_nonce.
        // Sign the first proof with the nonce we captured from PAR so the
        // first attempt succeeds; the retry below still covers the rare
        // case where the nonce has rotated since PAR.
        val response = send(initialNonce)

        // Only the authorization server issues tokens or nonce challenges. An
        // answer produced by anything in between is a failed login, whatever
        // its status says.
        if (!response.isFromAuthorizationServer()) {
            throw OAuthException("Token exchange was not answered by the authorization server (HTTP ${response.status})")
        }

        // Token endpoint returns 400 (not 401) for use_dpop_nonce.
        // Also handle 401 defensively in case the server behavior changes.
        signer.calibrateClockFromHeader(response.serverDate)
        val nonce = response.dpopNonce
        if (nonce != null && response.isNonceChallenge()) {
            val retryResponse = send(nonce)
            if (!retryResponse.isFromAuthorizationServer() || retryResponse.status != HTTP_OK) {
                throw OAuthException("Token exchange retry failed: HTTP ${retryResponse.status}")
            }
            signer.calibrateClockFromHeader(retryResponse.serverDate)
            return retryResponse.toResult(nonce)
        }

        if (response.status != HTTP_OK) {
            throw OAuthException("Token exchange failed: HTTP ${response.status}")
        }

        return response.toResult(initialNonce)
    }

    private fun TokenEndpointResponse.isFromAuthorizationServer(): Boolean = origin == TokenEndpointResponseOrigin.AuthorizationServer

    private fun TokenEndpointResponse.isNonceChallenge(): Boolean = (status == HTTP_BAD_REQUEST || status == HTTP_UNAUTHORIZED) && !dpopNonce.isNullOrBlank() && oauthError() == "use_dpop_nonce"

    private fun parseRedirectParams(uri: String): Map<String, String> {
        val queryStart = uri.indexOf('?')
        if (queryStart < 0) return emptyMap()
        // The query ends at the fragment, if any. On a repeated key the last
        // value wins, as before.
        val query = uri.substring(queryStart + 1).substringBefore('#')
        return parseQueryString(query).entries().associate { (key, values) -> key to values.lastOrNull().orEmpty() }
    }

    /**
     * Rehydrate the in-memory working shape from its persisted form. The DPoP
     * keypair round-trips through PKCS8/X509 encoding, the same path
     * [OAuthSession] uses.
     */
    private fun PendingAuth.toPendingAuthState(): PendingAuthState = PendingAuthState(
        metadata = AuthServerMetadata(
            issuer = issuer,
            authorizationEndpoint = authorizationEndpoint,
            tokenEndpoint = tokenEndpoint,
            parEndpoint = parEndpoint,
            revocationEndpoint = revocationEndpoint,
            pdsUrl = pdsUrl,
            did = did,
            handle = handle,
            promptValuesSupported = promptValuesSupported,
        ),
        signer = DpopSigner.fromExported(
            DpopSigner.ExportedKeyPair(
                privateKeyEncoded = dpopPrivateKey,
                publicKeyEncoded = dpopPublicKey,
            ),
        ).also { it.clockOffsetSeconds = clockOffsetSeconds },
        codeVerifier = codeVerifier,
        state = state,
        redirectUri = redirectUri,
        // Not valueOf directly: this record round-trips through disk and can
        // outlive an app update mid-roundtrip, so a value written by a
        // different library version is reachable. Surface that as the SDK's
        // own error type rather than letting a raw IllegalArgumentException
        // escape past callers' OAuthException handling.
        flowOrigin = FlowOrigin.entries.firstOrNull { it.name == flowOrigin }
            ?: throw OAuthException("Unrecognized pending-login flow origin '$flowOrigin' — start the login again"),
        authServerNonce = authServerNonce,
        clientAuthKid = clientAuthKid,
    )

    companion object {
        /**
         * How long a persisted pending login stays completable.
         *
         * Bounded by the authorization code's own server-side lifetime (minutes
         * in practice), with generous headroom for a slow password entry on a
         * third-party PDS. Past this, the record is dead weight and its PKCE
         * verifier + DPoP private key are needless exposure at rest.
         */
        const val PENDING_AUTH_TTL_MILLIS: Long = 15 * 60 * 1000L
    }

    internal enum class FlowOrigin { Login, Signup }

    private data class PendingAuthState(
        val metadata: AuthServerMetadata,
        val signer: DpopSigner,
        val codeVerifier: String,
        val state: String,
        val redirectUri: String,
        val flowOrigin: FlowOrigin,
        val authServerNonce: String?,
        val clientAuthKid: String?,
    )

    private data class ParResult(
        val requestUri: String,
        val dpopNonce: String?,
        val clientAuthKid: String?,
    )

    private class CodeExchangeResult(
        val tokens: TokenResponse,
        val dpopNonce: String?,
        val clientAuthKid: String?,
        val clientAuthMethod: String?,
    )
}

private const val HTTP_OK = 200
private const val HTTP_CREATED = 201
private const val HTTP_BAD_REQUEST = 400
private const val HTTP_UNAUTHORIZED = 401

@kotlinx.serialization.Serializable
internal data class ParResponse(
    val request_uri: String,
    val expires_in: Long? = null,
)
