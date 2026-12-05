package io.github.kikin81.atproto.runtime

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Ktor-backed XRPC client. Wraps a caller-supplied [HttpClient] so consumers
 * control the engine, timeouts, retries, and logging. Generated XRPC bindings
 * call [query] for `GET /xrpc/<nsid>` and [procedure] for `POST /xrpc/<nsid>`.
 *
 * Auth is attached via a pluggable [AuthProvider], never as a field on
 * request DTOs. Override per-call with the `auth` parameter.
 *
 * Every call also takes `headers`: extra request headers for that call only
 * (e.g. Bluesky's `x-atproto-bsky-topics`), sent on the first attempt and on
 * the auth retry. `Authorization`, `DPoP` and `atproto-proxy` are refused
 * there, as the `auth` and `proxy` parameters own them.
 *
 * @param baseUrl Root URL of the PDS / AppView, e.g. `https://bsky.social`.
 *   No trailing `/xrpc` — the client appends it.
 * @param errorListener Told about every call that finally fails with an
 *   [XrpcError], after any auth retry, just before it is thrown. A 401 that a
 *   retry recovers never reaches it. Use it to report failures centrally.
 */
public class XrpcClient(
    baseUrl: String,
    public val httpClient: HttpClient,
    public val json: Json = DefaultJson,
    public val authProvider: AuthProvider = NoAuth,
    public val errorListener: XrpcErrorListener? = null,
) {
    private val baseUrl: String = baseUrl.trimEnd('/')

    public suspend fun <P, R> query(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        responseSerializer: KSerializer<R>,
        errorMapper: XrpcErrorMapper = DefaultXrpcErrorMapper,
        auth: AuthProvider? = null,
        proxy: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): R {
        requireNoReservedHeaders(headers)
        val provider = auth ?: authProvider
        var sentAuthHeaders = emptyMap<String, String>()
        val response = httpClient.get("$baseUrl/xrpc/$nsid") {
            appendQueryParams(params, paramsSerializer)
            sentAuthHeaders = applyAuth(provider)
            applyProxy(proxy)
            applyHeaders(headers)
        }
        // On a 401 the auth provider gets one chance to recover (a new DPoP
        // nonce, a token refresh) before a single retry. It is told what auth
        // this request carried: by now the provider may hold newer credentials
        // than the ones the server rejected.
        if (response.status == HttpStatusCode.Unauthorized) {
            val responseHeaders = response.headers.entries().associate { it.key to it.value.first() }
            if (provider.onUnauthorized(responseHeaders, sentAuthHeaders)) {
                val retry = httpClient.get("$baseUrl/xrpc/$nsid") {
                    appendQueryParams(params, paramsSerializer)
                    applyAuth(provider)
                    applyProxy(proxy)
                    applyHeaders(headers)
                }
                return handle(nsid, retry, responseSerializer, errorMapper)
            }
        }
        return handle(nsid, response, responseSerializer, errorMapper)
    }

    public suspend fun <P, I, R> procedure(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        input: I,
        inputSerializer: KSerializer<I>,
        responseSerializer: KSerializer<R>,
        encoding: String = ContentType.Application.Json.toString(),
        errorMapper: XrpcErrorMapper = DefaultXrpcErrorMapper,
        auth: AuthProvider? = null,
        proxy: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): R = executeProcedure(
        nsid = nsid,
        params = params,
        paramsSerializer = paramsSerializer,
        responseSerializer = responseSerializer,
        errorMapper = errorMapper,
        auth = auth,
        proxy = proxy,
        headers = headers,
    ) {
        contentType(ContentType.parse(encoding))
        setBody(json.encodeToString(inputSerializer, input))
    }

    /**
     * Overload for procedures with no input body (e.g. `deleteSession`).
     */
    public suspend fun <P, R> procedure(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        responseSerializer: KSerializer<R>,
        errorMapper: XrpcErrorMapper = DefaultXrpcErrorMapper,
        auth: AuthProvider? = null,
        proxy: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): R = executeProcedure(
        nsid = nsid,
        params = params,
        paramsSerializer = paramsSerializer,
        responseSerializer = responseSerializer,
        errorMapper = errorMapper,
        auth = auth,
        proxy = proxy,
        headers = headers,
        body = {},
    )

    /**
     * Overload for procedures whose lexicon declares a non-JSON `input.encoding`
     * (e.g. `image/jpeg`, `video/mp4`, or the wildcard `&#42;/&#42;` used by
     * `com.atproto.repo.uploadBlob`). The bytes are posted verbatim with the
     * supplied [inputContentType]. Auth, DPoP, 401 retry, and error mapping
     * behave identically to the JSON-body overload.
     *
     * The full body is held in memory; for very large uploads (e.g. video) a
     * future `ByteReadChannel` overload may be added.
     */
    public suspend fun <P, R> procedure(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        input: ByteArray,
        inputContentType: ContentType,
        responseSerializer: KSerializer<R>,
        errorMapper: XrpcErrorMapper = DefaultXrpcErrorMapper,
        auth: AuthProvider? = null,
        proxy: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): R = executeProcedure(
        nsid = nsid,
        params = params,
        paramsSerializer = paramsSerializer,
        responseSerializer = responseSerializer,
        errorMapper = errorMapper,
        auth = auth,
        proxy = proxy,
        headers = headers,
    ) {
        contentType(inputContentType)
        setBody(input)
    }

    // Binary compatibility: the signatures from before `headers` was added, so
    // code compiled against an older runtime keeps linking. Hidden from source.

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public suspend fun <P, R> query(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        responseSerializer: KSerializer<R>,
        errorMapper: XrpcErrorMapper = DefaultXrpcErrorMapper,
        auth: AuthProvider? = null,
        proxy: String? = null,
    ): R = query(nsid, params, paramsSerializer, responseSerializer, errorMapper, auth, proxy, emptyMap())

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public suspend fun <P, I, R> procedure(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        input: I,
        inputSerializer: KSerializer<I>,
        responseSerializer: KSerializer<R>,
        encoding: String = ContentType.Application.Json.toString(),
        errorMapper: XrpcErrorMapper = DefaultXrpcErrorMapper,
        auth: AuthProvider? = null,
        proxy: String? = null,
    ): R = procedure(
        nsid, params, paramsSerializer, input, inputSerializer, responseSerializer,
        encoding, errorMapper, auth, proxy, emptyMap(),
    )

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public suspend fun <P, R> procedure(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        responseSerializer: KSerializer<R>,
        errorMapper: XrpcErrorMapper = DefaultXrpcErrorMapper,
        auth: AuthProvider? = null,
        proxy: String? = null,
    ): R = procedure(nsid, params, paramsSerializer, responseSerializer, errorMapper, auth, proxy, emptyMap())

    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public suspend fun <P, R> procedure(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        input: ByteArray,
        inputContentType: ContentType,
        responseSerializer: KSerializer<R>,
        errorMapper: XrpcErrorMapper = DefaultXrpcErrorMapper,
        auth: AuthProvider? = null,
        proxy: String? = null,
    ): R = procedure(
        nsid, params, paramsSerializer, input, inputContentType, responseSerializer,
        errorMapper, auth, proxy, emptyMap(),
    )

    private suspend fun <P, R> executeProcedure(
        nsid: String,
        params: P,
        paramsSerializer: KSerializer<P>,
        responseSerializer: KSerializer<R>,
        errorMapper: XrpcErrorMapper,
        auth: AuthProvider?,
        proxy: String?,
        headers: Map<String, String>,
        body: HttpRequestBuilder.() -> Unit,
    ): R {
        requireNoReservedHeaders(headers)
        val provider = auth ?: authProvider
        var sentAuthHeaders = emptyMap<String, String>()
        val response = httpClient.post("$baseUrl/xrpc/$nsid") {
            appendQueryParams(params, paramsSerializer)
            sentAuthHeaders = applyAuth(provider)
            applyProxy(proxy)
            applyHeaders(headers)
            body()
        }
        if (response.status == HttpStatusCode.Unauthorized) {
            val responseHeaders = response.headers.entries().associate { it.key to it.value.first() }
            if (provider.onUnauthorized(responseHeaders, sentAuthHeaders)) {
                val retry = httpClient.post("$baseUrl/xrpc/$nsid") {
                    appendQueryParams(params, paramsSerializer)
                    applyAuth(provider)
                    applyProxy(proxy)
                    applyHeaders(headers)
                    body()
                }
                return handle(nsid, retry, responseSerializer, errorMapper)
            }
        }
        return handle(nsid, response, responseSerializer, errorMapper)
    }

    private fun <P> HttpRequestBuilder.appendQueryParams(
        params: P,
        serializer: KSerializer<P>,
    ) {
        if (params == null || params is Unit) return
        val element = json.encodeToJsonElement(serializer, params)
        if (element !is JsonObject) {
            throw SerializationException(
                "XRPC query params must encode to a JSON object, got ${element::class.simpleName}",
            )
        }
        for ((key, value) in element) {
            when (value) {
                is JsonNull -> Unit // absent means "not set"
                is JsonPrimitive -> parameter(key, value.content)
                is JsonArray -> for (item in value) appendArrayItem(key, item)
                is JsonObject -> throw SerializationException(
                    "XRPC query param '$key' cannot be a nested object",
                )
            }
        }
    }

    private fun HttpRequestBuilder.appendArrayItem(
        key: String,
        item: JsonElement,
    ) {
        when (item) {
            is JsonPrimitive -> parameter(key, item.content)
            is JsonNull -> Unit
            else -> throw SerializationException(
                "XRPC query param '$key' array items must be primitives",
            )
        }
    }

    /** Attaches the provider's auth headers and returns them, for [AuthProvider.onUnauthorized]. */
    private suspend fun HttpRequestBuilder.applyAuth(provider: AuthProvider): Map<String, String> {
        // Build the target URL without query string for the DPoP `htu` claim.
        // Per the DPoP spec, `htu` is scheme + host + path (no query/fragment).
        val targetUrl = url.buildString().substringBefore('?')
        val headers = provider.authHeaders(method.value, targetUrl)
        for ((name, value) in headers) {
            header(name, value)
        }
        return headers
    }

    private fun HttpRequestBuilder.applyHeaders(headers: Map<String, String>) {
        for ((name, value) in headers) {
            header(name, value)
        }
    }

    private fun requireNoReservedHeaders(headers: Map<String, String>) {
        val reserved = headers.keys.filter { it.lowercase() in RESERVED_HEADERS }
        require(reserved.isEmpty()) {
            "Headers $reserved are set by XrpcClient itself; use the auth or proxy parameter instead."
        }
    }

    private fun HttpRequestBuilder.applyProxy(proxy: String?) {
        if (proxy != null) {
            header("atproto-proxy", proxy)
        }
    }

    private suspend fun <R> handle(
        nsid: String,
        response: HttpResponse,
        responseSerializer: KSerializer<R>,
        errorMapper: XrpcErrorMapper,
    ): R {
        val body = response.bodyAsText()
        if (response.status.isSuccess()) {
            // Spec-conforming PDS behavior: procedures whose lexicon declares
            // no `output.schema` return HTTP 2xx with a literally empty body.
            // UnitSerializer expects `{}` and throws on empty input, surfacing
            // a successful call as a non-XrpcError JsonDecodingException. Only
            // short-circuit when the caller is actually expecting Unit — any
            // other typed response still fails loudly on a truncated body.
            if (body.isBlank() && responseSerializer.descriptor == UnitResponseSerializer.descriptor) {
                @Suppress("UNCHECKED_CAST")
                return Unit as R
            }
            return json.decodeFromString(responseSerializer, body)
        }
        val decoded = runCatching {
            json.decodeFromString(XrpcErrorBody.serializer(), body)
        }.getOrNull()
        val name = decoded?.error ?: "Unknown"
        val message = decoded?.message
        val error = errorMapper.map(name, message, response.status.value)
        notifyError(nsid, error)
        throw error
    }

    private fun HttpStatusCode.isSuccess(): Boolean = value in 200..299

    // A listener is for observing only: whatever it does, the caller still
    // gets the original error.
    private fun notifyError(
        nsid: String,
        error: XrpcError,
    ) {
        val listener = errorListener ?: return
        try {
            listener.onError(nsid, error)
        } catch (listenerFailure: Exception) {
            error.addSuppressed(listenerFailure)
        }
    }

    public companion object {
        /** Header names owned by [applyAuth] and [applyProxy]; lower-case. */
        private val RESERVED_HEADERS = setOf("authorization", "dpop", "atproto-proxy")

        /**
         * Default JSON configuration. `explicitNulls = true` is required for
         * `AtField` three-state semantics; `ignoreUnknownKeys = true` lets the
         * client tolerate server additions without breaking.
         */
        public val DefaultJson: Json = Json {
            explicitNulls = true
            ignoreUnknownKeys = true
        }
    }
}
