package io.github.kikin81.atproto.runtime

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class XrpcClientHeadersTest {
    @Serializable
    data class Params(val limit: Int? = null)

    @Serializable
    data class Body(val ok: Boolean = true)

    @Serializable
    data class Input(val value: String)

    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val topics = mapOf("x-atproto-bsky-topics" to "art,tech")

    private fun client(
        auth: AuthProvider = NoAuth,
        statuses: MutableList<HttpStatusCode> = mutableListOf(),
    ): Pair<XrpcClient, MockEngine> {
        val engine = MockEngine {
            val status = if (statuses.isEmpty()) HttpStatusCode.OK else statuses.removeAt(0)
            respond(ByteReadChannel("""{"ok":true}"""), status, json)
        }
        return XrpcClient("https://bsky.social", HttpClient(engine), authProvider = auth) to engine
    }

    @Test
    fun query_sends_custom_headers() = runTest {
        val (client, engine) = client()

        client.query("app.bsky.unspecced.x", Params(1), Params.serializer(), Body.serializer(), headers = topics)

        assertEquals("art,tech", engine.requestHistory.single().headers["x-atproto-bsky-topics"])
    }

    @Test
    fun query_resends_custom_headers_on_the_401_retry() = runTest {
        val (client, engine) = client(RetryingAuth(), mutableListOf(HttpStatusCode.Unauthorized))

        client.query("app.bsky.unspecced.x", Params(1), Params.serializer(), Body.serializer(), headers = topics)

        assertEquals(2, engine.requestHistory.size)
        engine.requestHistory.forEach { assertEquals("art,tech", it.headers["x-atproto-bsky-topics"]) }
    }

    @Test
    fun procedure_sends_custom_headers_on_both_attempts() = runTest {
        val (client, engine) = client(RetryingAuth(), mutableListOf(HttpStatusCode.Unauthorized))

        client.procedure(
            "app.bsky.x.y",
            Params(),
            Params.serializer(),
            Input("v"),
            Input.serializer(),
            Body.serializer(),
            headers = topics,
        )

        assertEquals(2, engine.requestHistory.size)
        engine.requestHistory.forEach { assertEquals("art,tech", it.headers["x-atproto-bsky-topics"]) }
    }

    @Test
    fun reserved_header_names_are_rejected() = runTest {
        val (client, engine) = client()

        listOf("Authorization", "dpop", "atproto-proxy").forEach { name ->
            assertFailsWith<IllegalArgumentException> {
                client.query("a.b.c", Params(), Params.serializer(), Body.serializer(), headers = mapOf(name to "x"))
            }
        }
        assertTrue(engine.requestHistory.isEmpty())
    }

    private class RetryingAuth : AuthProvider {
        override suspend fun authHeaders(method: String, url: String): Map<String, String> = mapOf("Authorization" to "Bearer t")

        override suspend fun onUnauthorized(responseHeaders: Map<String, String>): Boolean = true
    }
}
