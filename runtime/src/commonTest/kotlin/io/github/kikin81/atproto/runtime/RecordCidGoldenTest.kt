package io.github.kikin81.atproto.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Checks [computeRecordCid] and [encodeDagCbor] against CIDs computed by other
 * implementations: the CC0 `bluesky-social/atproto-interop-tests` data-model
 * fixtures, and `app.bsky.feed.post` records from the `nubecita.app` repo whose
 * CIDs were assigned by the PDS.
 *
 * The `nubecita.app` account has never posted gallery, video, recordWithMedia,
 * external or record (quote) embeds, so none of those are covered here.
 */
class RecordCidGoldenTest {
    private class Golden(val json: String, val cid: String, val cborBase64: String? = null)

    private val interop1 = Golden(
        json = """{"string":"abc","unicode":"a~\u00f6\u00f1\u00a9\u2f58\u260e\ud80c\uded3\ud83d\ude00\ud83d\udc68\u200d\ud83d\udc69\u200d\ud83d\udc67\u200d\ud83d\udc67","integer":123,"bool":true,"null":null,"array":["abc","def","ghi"],"object":{"string":"abc","number":123,"bool":true,"arr":["abc","def","ghi"]}}""",
        cid = "bafyreiclp443lavogvhj3d2ob2cxbfuscni2k5jk7bebjzg7khl3esabwq",
        cborBase64 = "p2Rib29s9WRudWxs9mVhcnJheYNjYWJjY2RlZmNnaGlmb2JqZWN0pGNhcnKDY2FiY2NkZWZjZ2hpZGJvb2z1Zm51bWJlchh7ZnN0cmluZ2NhYmNmc3RyaW5nY2FiY2dpbnRlZ2VyGHtndW5pY29kZXgvYX7DtsOxwqnivZjimI7wk4uT8J+YgPCfkajigI3wn5Gp4oCN8J+Rp+KAjfCfkac",
    )

    private val interop2 = Golden(
        json = """{"a":{"${'$'}link":"bafyreidfayvfuwqa7qlnopdjiqrxzs6blmoeu4rujcjtnci5beludirz2a"},"b":{"${'$'}bytes":"nFERjvLLiw9qm45JrqH9QTzyC2Lu1Xb4ne6+sBrCzI0"},"c":{"${'$'}type":"blob","ref":{"${'$'}link":"bafkreiccldh766hwcnuxnf2wh6jgzepf2nlu2lvcllt63eww5p6chi4ity"},"mimeType":"image/jpeg","size":10000}}""",
        cid = "bafyreihldkhcwijkde7gx4rpkkuw7pl6lbyu5gieunyc7ihactn5bkd2nm",
        cborBase64 = "o2Fh2CpYJQABcRIgZQYqWloA/BbXPGlEI3zLwVscSnI0SJM2iR0JF0GiOdBhYlggnFERjvLLiw9qm45JrqH9QTzyC2Lu1Xb4ne6+sBrCzI1hY6RjcmVm2CpYJQABVRIgQljP/3j2E2l2l1Y/kmyR5dNXTS6iWuftktbr/COjiJ5kc2l6ZRknEGUkdHlwZWRibG9iaG1pbWVUeXBlamltYWdlL2pwZWc",
    )

    private val interop3 = Golden(
        json = """{"a":{"b":[{"d":[{"${'$'}link":"bafyreidfayvfuwqa7qlnopdjiqrxzs6blmoeu4rujcjtnci5beludirz2a"},{"${'$'}link":"bafyreidfayvfuwqa7qlnopdjiqrxzs6blmoeu4rujcjtnci5beludirz2a"}],"e":[{"${'$'}bytes":"nFERjvLLiw9qm45JrqH9QTzyC2Lu1Xb4ne6+sBrCzI0"},{"${'$'}bytes":"iE+sPoHobU9tSIqGI+309LLCcWQIRmEXwxcoDt19tas"}]}]}}""",
        cid = "bafyreid3imdulnhgeytpf6uk7zahjvrsqlofkmm5b5ub2maw4kqus6jp4i",
        cborBase64 = "oWFhoWFigaJhZILYKlglAAFxEiBlBipaWgD8Ftc8aUQjfMvBWxxKcjRIkzaJHQkXQaI50NgqWCUAAXESIGUGKlpaAPwW1zxpRCN8y8FbHEpyNEiTNokdCRdBojnQYWWCWCCcURGO8suLD2qbjkmuof1BPPILYu7Vdvid7r6wGsLMjVggiE+sPoHobU9tSIqGI+309LLCcWQIRmEXwxcoDt19tas",
    )

    /** at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3mzoag6iapz2n */
    private val spanishReplyWithEmoji = Golden(
        json = """{"text":"¡Gracias por escribir! Las dos ideas son buenas y ya están en la lista: ver seguidores y seguidos desde el perfil, y que republicar y citar se abran desde abajo, como en la app oficial. Esto último debería llegar pronto. Te aviso cuando salgan. ☁️","${'$'}type":"app.bsky.feed.post","langs":["es"],"reply":{"root":{"cid":"bafyreignevqiicurcdm2f2jf7jbdbczjgwxoo4d2porgcc42fedoqs7tsm","uri":"at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3mz45346zn22y"},"parent":{"cid":"bafyreibasptgs4x2cc7vmuuwf4j5gu4xckspuxnjavgfnvaef7kdeeoyjm","uri":"at://did:plc:iyzdwcuv4d76xumuko6q25sw/app.bsky.feed.post/3mzil7ho2fn2q"}},"createdAt":"2026-11-06T20:38:29.219310Z"}""",
        cid = "bafyreigputtbscvjaf6t6uddjubyg7xfj4sznnqb7r6e5ttnhvmx4cwwce",
    )

    /** at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3mzo6jsaqbd2q */
    private val spanishLinkFacet = Golden(
        json = """{"text":"¿Usas Nubecita y tienes algo que decir? ☁️\n\nYa hay un chat de grupo para testers. Errores, ideas, detalles por pulir: todo es bienvenido. Tus reportes arreglaron errores reales esta semana, así que sigue enviándolos.\n\nPide unirte desde la app de Android:\nhttps://nubecita.app/group/join/0VaAzl9zo6","${'$'}type":"app.bsky.feed.post","langs":["es"],"facets":[{"index":{"byteEnd":304,"byteStart":262},"features":[{"uri":"https://nubecita.app/group/join/0VaAzl9zo6","${'$'}type":"app.bsky.richtext.facet#link"}]}],"createdAt":"2026-11-06T20:04:42.682834Z"}""",
        cid = "bafyreib4pawtmtfqowjrp5z5clnec27uukgoyonen4pq3mgwji554u6n6e",
    )

    /** at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3n4yg4aqobh2r */
    private val imagesEmbed = Golden(
        json = """{"text":"Nubecita 1.398.3 is rolling out on Google Play: read Bluesky without an account, sign in right at the moment you need it, and edit your own posts. Alt text on every slide.","${'$'}type":"app.bsky.feed.post","embed":{"${'$'}type":"app.bsky.embed.images","images":[{"alt":"What's new in Nubecita 1.398.3. 1. Browse without an account. 2. Sign in right when you need it. 3. Back keeps your place. 4. Edit your own posts.","image":{"${'$'}type":"blob","ref":{"${'$'}link":"bafkreicqb4mh3n5srsirvclhz5ljh2v4d6fq55qqhalr6tpghlj7qt2v7u"},"mimeType":"image/png","size":157364},"aspectRatio":{"width":1080,"height":1350}},{"alt":"No account needed. Open the app and start reading. The Discover feed, threads and profiles all work signed out. Sign in only when you want to like, follow or reply. Screenshot: The Discover feed: a post with a mountain photo, then more posts below, and the navigation bar at the bottom.","image":{"${'$'}type":"blob","ref":{"${'$'}link":"bafkreihmsjtk3cga5t6lkryiiwsm4tsqyqxft7ubo3m4iy5njibii2kgki"},"mimeType":"image/png","size":567729},"aspectRatio":{"width":1080,"height":1350}},{"alt":"Keep your place. Back takes you right where you were. Open a thread, read the replies, go back: the feed is still at the post you tapped. Screenshot: A thread: a post with a four-photo gallery, its like and repost counts, and replies below.","image":{"${'$'}type":"blob","ref":{"${'$'}link":"bafkreia65azvf5xpnhlwoivldairaplfxovl2ljefz7ufz5fqsgpaxmf3u"},"mimeType":"image/png","size":566850},"aspectRatio":{"width":1080,"height":1350}}]},"langs":["en-US"],"createdAt":"2026-12-19T02:02:31.431082Z"}""",
        cid = "bafyreicyocfvhyplksesybgqvqxuxjohcdkyewwa7rboiztfnhp7vfo7we",
    )

    /** at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3n4yga5takq2p */
    private val replyToOwnPost = Golden(
        json = """{"text":"Text version of what's new in 1.398.3:\n- Read Bluesky without an account: the Discover feed opens right away.\n- Like, follow or reply and Nubecita asks you to sign in, then finishes the action.\n- Back from a thread keeps your place in the feed.\n- Edit your own posts from the three-dot menu.","${'$'}type":"app.bsky.feed.post","langs":["en-US"],"reply":{"root":{"cid":"bafyreicyocfvhyplksesybgqvqxuxjohcdkyewwa7rboiztfnhp7vfo7we","uri":"at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3n4yg4aqobh2r"},"parent":{"cid":"bafyreicyocfvhyplksesybgqvqxuxjohcdkyewwa7rboiztfnhp7vfo7we","uri":"at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3n4yg4aqobh2r"}},"createdAt":"2026-12-19T02:04:42.586563Z"}""",
        cid = "bafyreidoh4uvi4y4whx3ocrgqx3btcayzw2jzbrtnsm2kh4juguqujniwu",
    )

    private val all = listOf(
        "interop1" to interop1,
        "interop2" to interop2,
        "interop3" to interop3,
        "spanishReplyWithEmoji" to spanishReplyWithEmoji,
        "spanishLinkFacet" to spanishLinkFacet,
        "imagesEmbed" to imagesEmbed,
        "replyToOwnPost" to replyToOwnPost,
    )

    @Test
    fun computedCidsMatchTheReferenceCids() {
        for ((name, golden) in all) {
            assertEquals(golden.cid, computeRecordCid(Json.parseToJsonElement(golden.json).jsonObject).raw, name)
        }
    }

    @Test
    fun interopFixturesEncodeToTheReferenceCbor() {
        for ((name, golden) in all) {
            val expected = golden.cborBase64 ?: continue
            val decoded = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL).decode(expected)
            assertContentEquals(decoded, encodeDagCbor(Json.parseToJsonElement(golden.json)), name)
        }
    }
}
