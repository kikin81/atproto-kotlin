package io.github.kikin81.atproto.oauth

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.appendPathSegments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Resolved authorization server metadata — everything the OAuth flow
 * needs to construct PAR requests, authorization URLs, and token
 * exchange calls.
 *
 * [did], [handle], and [pdsUrl] are nullable to support the signup flow,
 * which discovers only the auth-server endpoints up front and hydrates
 * identity post-token-exchange. The login flow always populates all
 * three eagerly via [DiscoveryChain.resolve].
 */
data class AuthServerMetadata(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val parEndpoint: String,
    val revocationEndpoint: String?,
    val pdsUrl: String?,
    val did: String?,
    val handle: String?,
    val promptValuesSupported: List<String> = emptyList(),
)

/**
 * Implements the AT Protocol discovery chain:
 *
 * 1. **Handle → DID**: HTTP fallback via `/.well-known/atproto-did`
 *    on the handle's domain. (DNS `_atproto.<handle>` TXT is preferred
 *    but requires a DNS library; HTTP fallback covers all cases.)
 * 2. **DID → PDS**: Fetch the DID document from `plc.directory` (for
 *    `did:plc`) or the DID method's resolution endpoint, extract the
 *    `#atproto_pds` service endpoint.
 * 3. **PDS → Auth Server**: Fetch `/.well-known/oauth-protected-resource`
 *    → `authorization_servers[0]`, then `/.well-known/oauth-authorization-server`
 *    → extract all OAuth endpoint URLs.
 * 4. **Bidirectional handle verification**: verify the DID document's
 *    `alsoKnownAs` field claims the original handle.
 *
 * For signup flows where no handle/DID is known up front, use
 * [resolveKnownAuthServer] to short-circuit the chain and fetch only the
 * auth-server metadata; identity is hydrated post-token-exchange via
 * [hydrateIdentityFromDid].
 */
class DiscoveryChain(
    private val httpClient: HttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {

    /**
     * Resolves a handle or DID all the way to a fully-populated
     * [AuthServerMetadata] ready for the OAuth flow.
     */
    suspend fun resolve(handleOrDid: String): AuthServerMetadata = resolve(handleOrDid, forLogin = false)

    internal suspend fun resolve(handleOrDid: String, forLogin: Boolean): AuthServerMetadata {
        val isDid = handleOrDid.startsWith("did:")
        val did = discoveryStage(forLogin, OAuthStartException.Stage.Handle) {
            if (isDid) handleOrDid else resolveHandle(handleOrDid)
        }
        val (handle, pdsUrl) = discoveryStage(forLogin, OAuthStartException.Stage.Identity) {
            val doc = resolveDid(did)
            val handle = if (isDid) {
                extractHandleFromDidDoc(doc, did)
            } else {
                verifyBidirectionalHandle(doc, handleOrDid, did)
                handleOrDid
            }
            handle to extractPdsFromDidDoc(doc, did)
        }

        return discoveryStage(forLogin, OAuthStartException.Stage.Authorization) {
            val authServerUrl = resolveAuthServer(pdsUrl)
            val metadata = fetchAuthServerMetadata(authServerUrl)

            AuthServerMetadata(
                issuer = metadata.issuer ?: authServerUrl,
                authorizationEndpoint = metadata.authorizationEndpoint
                    ?: throw OAuthDiscoveryException("authorization_endpoint missing from auth server metadata at $authServerUrl"),
                tokenEndpoint = metadata.tokenEndpoint
                    ?: throw OAuthDiscoveryException("token_endpoint missing from auth server metadata at $authServerUrl"),
                parEndpoint = metadata.pushedAuthorizationRequestEndpoint
                    ?: throw OAuthDiscoveryException("pushed_authorization_request_endpoint missing from auth server metadata at $authServerUrl"),
                revocationEndpoint = metadata.revocationEndpoint,
                pdsUrl = pdsUrl,
                did = did,
                handle = handle,
                promptValuesSupported = metadata.promptValuesSupported ?: emptyList(),
            )
        }
    }

    private inline fun <T> discoveryStage(forLogin: Boolean, stage: OAuthStartException.Stage, block: () -> T): T = try {
        block()
    } catch (e: OAuthDiscoveryException) {
        if (!forLogin) throw e
        throw OAuthStartException(stage)
    }

    /**
     * Short-circuits the discovery chain for flows where the auth server
     * is already known (e.g. signup, where the user has no handle/DID yet).
     * Fetches only the auth-server metadata; [AuthServerMetadata.did],
     * [AuthServerMetadata.handle], and [AuthServerMetadata.pdsUrl] are
     * left null — populate them post-token-exchange via
     * [hydrateIdentityFromDid].
     *
     * Accepts either a bare hostname (`"bsky.social"`) or an `https://`
     * URL (`"https://bsky.social"`); both are normalized. Plain `http://`
     * URLs are rejected because OAuth 2.0 requires the authorization
     * server be reached over TLS.
     */
    suspend fun resolveKnownAuthServer(authServerUrl: String): AuthServerMetadata {
        val normalized = when {
            authServerUrl.startsWith("https://") -> authServerUrl
            authServerUrl.startsWith("http://") ->
                throw OAuthDiscoveryException(
                    "Authorization server URL must use HTTPS, got: $authServerUrl",
                )
            else -> "https://$authServerUrl"
        }
        val metadata = fetchAuthServerMetadata(normalized)
        return AuthServerMetadata(
            issuer = metadata.issuer ?: normalized,
            authorizationEndpoint = metadata.authorizationEndpoint
                ?: throw OAuthDiscoveryException("authorization_endpoint missing from auth server metadata at $normalized"),
            tokenEndpoint = metadata.tokenEndpoint
                ?: throw OAuthDiscoveryException("token_endpoint missing from auth server metadata at $normalized"),
            parEndpoint = metadata.pushedAuthorizationRequestEndpoint
                ?: throw OAuthDiscoveryException("pushed_authorization_request_endpoint missing from auth server metadata at $normalized"),
            revocationEndpoint = metadata.revocationEndpoint,
            pdsUrl = null,
            did = null,
            handle = null,
            promptValuesSupported = metadata.promptValuesSupported ?: emptyList(),
        )
    }

    /**
     * Resolves a DID to a (`handle`, `pdsUrl`) pair using the same logic
     * the eager chain uses for the second half of `resolve`. Used by the
     * signup path post-token-exchange, where the token response carries
     * a freshly-minted `sub` DID that the consumer has no handle for.
     *
     * Retries with bounded exponential backoff in two failure modes:
     * - the DID document fetch itself throws (PLC not yet aware of the DID),
     * - the document was fetched but is missing the `#atproto_pds` service
     *   or the `at://` handle in `alsoKnownAs` (PLC has the record but the
     *   PDS hasn't published yet).
     *
     * Across attempts, the best-resolved value of each field is retained —
     * so if attempt 2 returns a handle but no PDS and attempt 3 throws,
     * the caller still gets the handle. Early-exits as soon as both fields
     * are populated; otherwise returns the best-known pair when the budget
     * exhausts. The access token remains usable for DID-keyed calls even
     * if `pdsUrl` is never resolved.
     */
    internal suspend fun hydrateIdentityFromDid(did: String): HydratedIdentity {
        var lastError: OAuthDiscoveryException? = null
        var bestHandle: String? = null
        var bestPdsUrl: String? = null
        val delaysMs = longArrayOf(0, 100, 400, 1200)
        for (attemptDelay in delaysMs) {
            if (attemptDelay > 0) delay(attemptDelay)
            try {
                val doc = resolveDid(did)
                val pdsUrl = doc.service?.firstOrNull { it.id == "#atproto_pds" }?.serviceEndpoint
                val handle = doc.alsoKnownAs?.firstOrNull { it.startsWith("at://") }?.removePrefix("at://")
                if (handle != null) bestHandle = handle
                if (pdsUrl != null) bestPdsUrl = pdsUrl
                if (bestHandle != null && bestPdsUrl != null) {
                    return HydratedIdentity(handle = bestHandle, pdsUrl = bestPdsUrl)
                }
                // Partial doc — retry; another attempt may publish the missing fields.
            } catch (e: OAuthDiscoveryException) {
                lastError = e
            }
        }
        // Budget exhausted: persist whatever resolved (possibly partial / both null).
        return HydratedIdentity(handle = bestHandle, pdsUrl = bestPdsUrl, lastError = lastError)
    }

    internal data class HydratedIdentity(
        val handle: String?,
        val pdsUrl: String?,
        val lastError: OAuthDiscoveryException? = null,
    )

    /**
     * Handle → DID resolution. Tries two methods in order:
     *
     * 1. **DNS-over-HTTPS**: queries `_atproto.<handle>` TXT record via
     *    Cloudflare's DoH endpoint. Most custom-domain Bluesky handles
     *    (e.g. `franciscovelazquez.com`) use a DNS TXT record like
     *    `did=did:plc:abc123` for handle verification.
     *
     * 2. **HTTP fallback**: fetches `https://<handle>/.well-known/atproto-did`.
     *    Used by handles that host the DID at their domain directly
     *    (less common but supported by the spec).
     */
    internal suspend fun resolveHandle(handle: String): String {
        // Try DNS-over-HTTPS first (most common for custom domains)
        val dnsDid = tryResolveDns(handle)
        if (dnsDid != null) return dnsDid

        // Fallback to HTTP /.well-known/atproto-did
        val httpDid = tryResolveHttp(handle)
        if (httpDid != null) return httpDid

        throw OAuthDiscoveryException(
            "Failed to resolve handle '$handle': neither DNS TXT record " +
                "(_atproto.$handle) nor HTTP (https://$handle/.well-known/atproto-did) returned a valid DID",
        )
    }

    private suspend fun tryResolveDns(handle: String): String? {
        return try {
            val response = httpClient.get("https://cloudflare-dns.com/dns-query") {
                // `parameter` percent-encodes, so a handle can't add query params.
                parameter("name", "_atproto.$handle")
                parameter("type", "TXT")
                header("Accept", "application/dns-json")
            }
            if (response.status != HttpStatusCode.OK) return null
            val body = response.bodyAsText()
            val dnsResponse = json.decodeFromString(DnsResponse.serializer(), body)
            val txtData = dnsResponse.Answer?.firstOrNull { it.type == 16 }?.data ?: return null
            // TXT record data is quoted: "did=did:plc:abc123" → strip quotes + prefix
            val cleaned = txtData.trim('"').trim()
            if (cleaned.startsWith("did=")) {
                val did = cleaned.removePrefix("did=")
                if (did.startsWith("did:")) did else null
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun tryResolveHttp(handle: String): String? {
        // The handle is the host here. URLBuilder doesn't encode hosts, so
        // anything that isn't a plain hostname can't resolve this way.
        if (!isHostname(handle)) return null
        val url = httpsUrl(host = handle, ".well-known", "atproto-did")
        return try {
            val response = httpClient.get(url)
            if (response.status != HttpStatusCode.OK) return null
            val did = response.bodyAsText().trim()
            if (did.startsWith("did:")) did else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * DID → DID document via `plc.directory` (for `did:plc`) or
     * the DID method's resolution endpoint.
     */
    internal suspend fun resolveDid(did: String): DidDocument {
        val url = when {
            did.startsWith("did:plc:") -> httpsUrl(host = "plc.directory", did)
            did.startsWith("did:web:") -> didWebDocumentUrl(did)
            else -> throw OAuthDiscoveryException("Unsupported DID method: $did")
        }
        val response = try {
            httpClient.get(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthDiscoveryException("Failed to fetch DID document for '$did' from $url", e)
        }
        if (response.status != HttpStatusCode.OK) {
            throw OAuthDiscoveryException("DID document fetch for '$did' returned ${response.status}")
        }
        return try {
            json.decodeFromString(DidDocument.serializer(), response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthDiscoveryException("Failed to parse DID document for '$did'", e)
        }
    }

    /**
     * Resolves a DID to the URL of the PDS hosting it, by fetching the DID
     * document and reading its `#atproto_pds` service entry.
     *
     * Public because callers routinely have a DID already — `searchActorsTypeahead`
     * and `getProfile` both return one — and want only this one hop. [resolve]
     * would work but runs the whole chain (handle → DID → PDS → auth server →
     * metadata), including two extra requests for authorization metadata.
     *
     * Handles `did:plc` (via `plc.directory`) and `did:web` (via the host's
     * `/.well-known/did.json`). Throws [OAuthDiscoveryException] for an
     * unsupported DID method, an unreachable or malformed document, or a
     * document with no PDS service entry.
     */
    suspend fun resolvePds(did: String): String = extractPdsFromDidDoc(resolveDid(did), did)

    private fun extractPdsFromDidDoc(doc: DidDocument, did: String): String {
        val pdsService = doc.service?.firstOrNull { it.id == "#atproto_pds" }
            ?: throw OAuthDiscoveryException("DID document for '$did' has no #atproto_pds service")
        return pdsService.serviceEndpoint
    }

    /**
     * PDS → authorization server via `/.well-known/oauth-protected-resource`.
     */
    internal suspend fun resolveAuthServer(pdsUrl: String): String {
        val url = "${pdsUrl.trimEnd('/')}/.well-known/oauth-protected-resource"
        val response = try {
            httpClient.get(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthDiscoveryException("Failed to fetch resource server metadata from $url", e)
        }
        if (response.status != HttpStatusCode.OK) {
            throw OAuthDiscoveryException("Resource server metadata at $url returned ${response.status}")
        }
        val metadata = try {
            json.decodeFromString(ResourceServerMetadata.serializer(), response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthDiscoveryException("Failed to parse resource server metadata from $url", e)
        }
        return metadata.authorizationServers.firstOrNull()
            ?: throw OAuthDiscoveryException("Resource server metadata at $url has empty authorization_servers array")
    }

    /**
     * Fetches the authorization server's OAuth metadata.
     */
    internal suspend fun fetchAuthServerMetadata(authServerUrl: String): AuthorizationServerMetadata {
        val url = "${authServerUrl.trimEnd('/')}/.well-known/oauth-authorization-server"
        val response = try {
            httpClient.get(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthDiscoveryException("Failed to fetch auth server metadata from $url", e)
        }
        if (response.status != HttpStatusCode.OK) {
            throw OAuthDiscoveryException("Auth server metadata at $url returned ${response.status}")
        }
        return try {
            json.decodeFromString(AuthorizationServerMetadata.serializer(), response.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw OAuthDiscoveryException("Failed to parse auth server metadata from $url", e)
        }
    }

    private fun verifyBidirectionalHandle(doc: DidDocument, handle: String, did: String) {
        val expectedUri = "at://$handle"
        val alsoKnownAs = doc.alsoKnownAs ?: emptyList()
        if (alsoKnownAs.none { it == expectedUri }) {
            throw OAuthDiscoveryException(
                "Bidirectional handle verification failed: DID document for '$did' does not claim handle '$handle' " +
                    "(expected 'at://$handle' in alsoKnownAs, found: $alsoKnownAs)",
            )
        }
    }

    private fun extractHandleFromDidDoc(doc: DidDocument, did: String): String {
        val atUri = doc.alsoKnownAs?.firstOrNull { it.startsWith("at://") }
            ?: throw OAuthDiscoveryException("DID document for '$did' has no at:// handle in alsoKnownAs")
        return atUri.removePrefix("at://")
    }
}

// --- Internal data classes for JSON parsing ---

@Serializable
internal data class DidDocument(
    val id: String? = null,
    val alsoKnownAs: List<String>? = null,
    val service: List<DidService>? = null,
)

@Serializable
internal data class DidService(
    val id: String,
    val type: String? = null,
    val serviceEndpoint: String,
)

@Serializable
internal data class ResourceServerMetadata(
    val resource: String? = null,
    val authorization_servers: List<String> = emptyList(),
) {
    val authorizationServers: List<String> get() = authorization_servers
}

@Serializable
internal data class AuthorizationServerMetadata(
    val issuer: String? = null,
    val authorization_endpoint: String? = null,
    val token_endpoint: String? = null,
    val pushed_authorization_request_endpoint: String? = null,
    val revocation_endpoint: String? = null,
    val dpop_signing_alg_values_supported: List<String>? = null,
    val scopes_supported: List<String>? = null,
    val prompt_values_supported: List<String>? = null,
) {
    val authorizationEndpoint: String? get() = authorization_endpoint
    val tokenEndpoint: String? get() = token_endpoint
    val pushedAuthorizationRequestEndpoint: String? get() = pushed_authorization_request_endpoint
    val revocationEndpoint: String? get() = revocation_endpoint
    val promptValuesSupported: List<String>? get() = prompt_values_supported
}

@Serializable
internal data class DnsResponse(
    val Answer: List<DnsAnswer>? = null,
)

@Serializable
internal data class DnsAnswer(
    val type: Int = 0,
    val data: String? = null,
)

/** `https://<host>[:port]/<segments…>`, with each path segment percent-encoded. */
private fun httpsUrl(host: String, vararg pathSegments: String, port: Int = 0): String = URLBuilder(protocol = URLProtocol.HTTPS, host = host, port = port)
    .appendPathSegments(*pathSegments)
    .buildString()

private val DID_WEB_LOCALHOST_PORT = Regex("^localhost%3[Aa]([0-9]{1,5})$")

/**
 * `did:web:<host>` → `https://<host>/.well-known/did.json`.
 *
 * AT Protocol only supports hostname-level did:web (https://atproto.com/specs/did):
 * path-based DIDs (`did:web:example.com:user:alice`) are rejected, and a port
 * (colon hex-encoded as `%3A`) is only accepted on `localhost`, for testing
 * and development.
 */
internal fun didWebDocumentUrl(did: String): String {
    val id = did.removePrefix("did:web:")
    DID_WEB_LOCALHOST_PORT.matchEntire(id)?.let { match ->
        val port = match.groupValues[1].toInt()
        if (port in 1..65535) return httpsUrl(host = "localhost", ".well-known", "did.json", port = port)
    }
    if (':' in id) {
        throw OAuthDiscoveryException("Path-based did:web is not supported by AT Protocol: $did")
    }
    if (!isHostname(id)) {
        throw OAuthDiscoveryException("Unsupported did:web host '$id' in $did")
    }
    return httpsUrl(host = id, ".well-known", "did.json")
}

private val HOSTNAME = Regex("^(?=.{1,253}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$")

/** True for a plain DNS hostname: letters, digits, hyphens and dots only. */
internal fun isHostname(value: String): Boolean = HOSTNAME.matches(value)
