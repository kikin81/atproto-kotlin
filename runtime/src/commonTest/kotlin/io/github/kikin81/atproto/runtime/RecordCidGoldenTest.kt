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
 * fixtures, and `app.bsky.feed.post` records whose CIDs were assigned by the
 * PDS. Those from the `nubecita.app` repo cover non-ASCII text, link facets
 * with langs, images and a reply to the account's own post.
 *
 * The external, record (quote), gallery, video and recordWithMedia records are
 * test posts the maintainer made from their own account on 2026-12-18, read
 * back from the PDS and then deleted, because the `nubecita.app` account has
 * never posted those embeds.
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

    private val externalEmbed = Golden(
        json = """{"text":"Nubecita test: link card https://nubecita.app  ","${'$'}type":"app.bsky.feed.post","embed":{"${'$'}type":"app.bsky.embed.external","external":{"uri":"https://nubecita.app","thumb":{"ref":{"${'$'}link":"bafkreiddvgmyjc723ul2yiita4eowfytzk6gtb2qrmx2kwg355rytlwg2q"},"size":34434,"${'$'}type":"blob","mimeType":"image/png"},"title":"Nubecita — A Bluesky client that feels like the sky.","description":"Nubecita — a calm, native Android Bluesky client built with Material 3 Expressive."}},"langs":["en-US"],"facets":[{"index":{"byteEnd":45,"byteStart":25},"features":[{"uri":"https://nubecita.app","${'$'}type":"app.bsky.richtext.facet#link"}]}],"createdAt":"2026-12-19T07:10:33.408464Z"}""",
        cid = "bafyreiampincuak7hsi6xmjapesjl5mqcrdrxlg5fqjghk2fdvwqzgwovq",
    )

    private val quoteEmbed = Golden(
        json = """{"text":"Nubecita test: quote","${'$'}type":"app.bsky.feed.post","embed":{"${'$'}type":"app.bsky.embed.record","record":{"cid":"bafyreignevqiicurcdm2f2jf7jbdbczjgwxoo4d2porgcc42fedoqs7tsm","uri":"at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3mz45346zn22y"}},"langs":["en-US"],"createdAt":"2026-12-19T07:12:24.594876Z"}""",
        cid = "bafyreigbi3de2rc4uepazp344b6assmydlfclavqybokr46he642ej3pii",
    )

    private val galleryEmbed = Golden(
        json = """{"text":"Nubecita test: gallery","${'$'}type":"app.bsky.feed.post","embed":{"${'$'}type":"app.bsky.embed.gallery","items":[{"alt":"Test image 1","${'$'}type":"app.bsky.embed.gallery#image","image":{"ref":{"${'$'}link":"bafkreifi7z2mk4fjx3zuki72lqxtmbvgw733n2lsw2ljbohfts5mtsjjt4"},"size":5620,"${'$'}type":"blob","mimeType":"image/jpeg"},"aspectRatio":{"width":640,"height":480}},{"alt":"Test image 2","${'$'}type":"app.bsky.embed.gallery#image","image":{"ref":{"${'$'}link":"bafkreicjj662cxgqethit2i3s65mknsd5wos2lfnojxse6wnm63jvwaare"},"size":5636,"${'$'}type":"blob","mimeType":"image/jpeg"},"aspectRatio":{"width":640,"height":480}},{"alt":"Test image 3","${'$'}type":"app.bsky.embed.gallery#image","image":{"ref":{"${'$'}link":"bafkreicxa6xpqsktvyisbnklasyaftsknqb63lliytedjfdzaqyvsyc2pi"},"size":5650,"${'$'}type":"blob","mimeType":"image/jpeg"},"aspectRatio":{"width":640,"height":480}},{"alt":"Test image 4","${'$'}type":"app.bsky.embed.gallery#image","image":{"ref":{"${'$'}link":"bafkreieflugyreenupt4dfdsc54vdii3ufckcl3353uu56ozv2bxpoouqu"},"size":5660,"${'$'}type":"blob","mimeType":"image/jpeg"},"aspectRatio":{"width":640,"height":480}},{"alt":"Test image 5","${'$'}type":"app.bsky.embed.gallery#image","image":{"ref":{"${'$'}link":"bafkreichx7v43gz4chqmdjvvs2erhdivrooqqtxlifbulni2s3grrhvz24"},"size":5645,"${'$'}type":"blob","mimeType":"image/jpeg"},"aspectRatio":{"width":640,"height":480}}]},"langs":["en-US"],"createdAt":"2026-12-19T07:14:25.172081Z"}""",
        cid = "bafyreidu3i2kxcwv4n5qjzginf46u6rwgizy4fsbsmb5agq44p4iilvzqy",
    )

    private val videoEmbed = Golden(
        json = """{"text":"Nubecita test: video","${'$'}type":"app.bsky.feed.post","embed":{"${'$'}type":"app.bsky.embed.video","video":{"ref":{"${'$'}link":"bafkreighidcchxpvaoirjjcfhpv7c5c34dm5hi5yyz7cogsdvhrml6h224"},"size":1430377,"${'$'}type":"blob","mimeType":"video/mp4"},"aspectRatio":{"width":640,"height":360}},"langs":["en-US"],"createdAt":"2026-12-19T07:16:45.696074Z"}""",
        cid = "bafyreiazzeousriwrdpazptgku7dpypqj4kfn4wmvnohocn37a36zxumku",
    )

    private val quoteWithImageEmbed = Golden(
        json = """{"text":"Nubecita test: quote with image","${'$'}type":"app.bsky.feed.post","embed":{"${'$'}type":"app.bsky.embed.recordWithMedia","media":{"${'$'}type":"app.bsky.embed.images","images":[{"alt":"","image":{"ref":{"${'$'}link":"bafkreifi7z2mk4fjx3zuki72lqxtmbvgw733n2lsw2ljbohfts5mtsjjt4"},"size":5620,"${'$'}type":"blob","mimeType":"image/jpeg"},"aspectRatio":{"width":640,"height":480}}]},"record":{"record":{"cid":"bafyreignevqiicurcdm2f2jf7jbdbczjgwxoo4d2porgcc42fedoqs7tsm","uri":"at://did:plc:mjtpxzk2orgb7zq6oikec5hi/app.bsky.feed.post/3mz45346zn22y"}}},"langs":["en-US"],"createdAt":"2026-12-19T07:17:43.732843Z"}""",
        cid = "bafyreienjewqoag4xfbqjhvo6w2rmdw2d5qbbbqahftu73f7eupz6yumza",
    )

    private val all = listOf(
        "interop1" to interop1,
        "interop2" to interop2,
        "interop3" to interop3,
        "spanishLinkFacet" to spanishLinkFacet,
        "imagesEmbed" to imagesEmbed,
        "replyToOwnPost" to replyToOwnPost,
        "externalEmbed" to externalEmbed,
        "quoteEmbed" to quoteEmbed,
        "galleryEmbed" to galleryEmbed,
        "videoEmbed" to videoEmbed,
        "quoteWithImageEmbed" to quoteWithImageEmbed,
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
