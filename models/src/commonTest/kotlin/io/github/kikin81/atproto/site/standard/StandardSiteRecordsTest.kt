package io.github.kikin81.atproto.site.standard

import io.github.kikin81.atproto.runtime.AtField
import io.github.kikin81.atproto.runtime.AtUri
import io.github.kikin81.atproto.runtime.Datetime
import io.github.kikin81.atproto.runtime.decodeRecord
import io.github.kikin81.atproto.runtime.encodeRecord
import io.github.kikin81.atproto.site.standard.graph.Recommend
import io.github.kikin81.atproto.site.standard.graph.Subscription
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/** Covers the `site.standard.*` records, the first lexicons here not published by Bluesky. */
class StandardSiteRecordsTest {
    private val publication = "at://did:plc:abc/site.standard.publication/3kaaaaaaaaaaa"

    private fun wire(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun subscription_encodesTheRecordThePdsStores() {
        val record = Subscription(
            createdAt = AtField.Defined(Datetime("2026-12-27T12:00:00.000Z")),
            publication = AtUri(publication),
        )

        assertEquals(
            wire(
                """
                {
                  "${'$'}type": "site.standard.graph.subscription",
                  "createdAt": "2026-12-27T12:00:00.000Z",
                  "publication": "$publication"
                }
                """,
            ),
            encodeRecord(record, "site.standard.graph.subscription"),
        )
    }

    @Test
    fun subscription_decodesWithoutADate() {
        // Most published subscriptions leave the optional date out.
        val record = wire("""{"${'$'}type":"site.standard.graph.subscription","publication":"$publication"}""")
            .decodeRecord<Subscription>()

        assertEquals(publication, record.publication.raw)
        assertEquals(AtField.Missing, record.createdAt)
    }

    @Test
    fun recommend_decodes() {
        val document = "at://did:plc:abc/site.standard.document/3kbbbbbbbbbbb"
        val record = wire("""{"document":"$document","createdAt":"2026-12-27T12:00:00.000Z"}""").decodeRecord<Recommend>()

        assertEquals(document, record.document.raw)
    }

    @Test
    fun publication_decodesAndIgnoresAnotherAppsFields() {
        val record = wire(
            """
            {
              "${'$'}type": "site.standard.publication",
              "url": "https://fieldnotes.example",
              "name": "Field Notes",
              "preferences": {"showInDiscover": true, "showComments": false},
              "theme": {"${'$'}type": "example.app.theme", "primary": "#fff"}
            }
            """,
        ).decodeRecord<Publication>()

        assertEquals("Field Notes", record.name)
        assertEquals("https://fieldnotes.example", record.url.raw)
        assertEquals(AtField.Missing, record.icon)
    }
}
