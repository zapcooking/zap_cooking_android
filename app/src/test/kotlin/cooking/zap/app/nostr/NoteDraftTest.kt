package cooking.zap.app.nostr

import cooking.zap.app.ui.component.ComposerMedia
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The note composer's drafts, against ones that web's own code made
 * (`buildInner` in zapcooking/frontend `src/lib/composerDrafts.ts`).
 */
class NoteDraftTest {
    private val me = "a".repeat(64)
    private val web: JsonObject = Json.parseToJsonElement(
        javaClass.getResource("/fixtures/web-note-drafts.json")!!.readText(),
    ).jsonObject

    private fun parse(kind: Int, inner: String) =
        Nip37.parseDraft(NostrEvent("", me, 1L, Nip37.KIND_DRAFT, Nip37.buildDraftTags("d1", kind), "", ""), inner)!!

    private fun fromWeb(name: String): Nip37.Draft = parse(1, web[name].toString())
    private fun opened(name: String) = NoteDraft.from(fromWeb(name))
    private fun draft(kind: Int, content: String, vararg tags: List<String>) = Nip37.Draft("d1", kind, content, tags.toList(), 1L)

    /** Saved here and opened again. */
    private fun NoteDraft.again(): NoteDraft = toInner().let { NoteDraft.from(Nip37.Draft("d1", it.kind, it.content, it.tags, 1L)) }

    private val video = "https://x.test/v.mp4"
    private val picture = "https://x.test/a.jpg"

    @Test fun `every web draft opens, and saving it again changes nothing`() {
        for (name in web.keys) {
            assertTrue(name, fromWeb(name).isEditable)
            val first = opened(name)
            assertFalse(name, first.isEmpty)
            // A picture's record is written in this app's order; what's in it has its own test.
            fun NoteDraft.known() = copy(carried = carried.filter { it[0] != "imeta" })
            assertEquals(name, first.known(), first.again().known())
            assertEquals(name, fromWeb(name).kind, first.toInner().kind)
            // Web writes its text the same way, except that a quote goes before the pictures here.
            if (name != "quote") assertEquals(name, fromWeb(name).content, first.toInner().content)
        }
    }

    @Test fun `what web derives from the text isn't kept as something extra`() {
        assertEquals(emptyList<List<String>>(), opened("words").carried.filter { it[0] == "p" })
        assertEquals("a hashtag this app reads another way is kept", listOf(listOf("t", "gluten-free")), opened("words").carried)
    }

    @Test fun `pictures become attachments with their descriptions`() {
        val note = opened("pictures")
        assertEquals("Two pots", note.text)
        assertEquals(listOf(picture, "https://x.test/b.jpg"), note.media.map { it.url })
        assertEquals("A red pot", note.media[0].alt)
        assertEquals("800x600", note.media[0].dimensions)
        val saved = note.toInner().tags.first { it[0] == "imeta" }
        assertTrue("the file's hash survives", "x ${"e".repeat(64)}" in saved)
    }

    @Test fun `a removed picture's record doesn't stay behind`() {
        val note = opened("pictures")
        val without = note.copy(media = note.media.drop(1)).toInner()
        assertFalse(without.tags.any { "url $picture" in it })
        assertFalse(picture in without.content)
    }

    @Test fun `a cleared description isn't brought back`() {
        val note = opened("pictures")
        val cleared = note.copy(media = note.media.map { it.copy(alt = null) }).toInner()
        assertFalse(cleared.tags.flatten().any { it.startsWith("alt ") })
    }

    @Test fun `a link inside a sentence stays there`() {
        val note = opened("linkInText")
        assertEquals("Mirror at $picture if the first dies", note.text)
        assertEquals(emptyList<ComposerMedia>(), note.media)
    }

    @Test fun `a draft with its links only in the records keeps its pictures`() {
        val note = NoteDraft.from(draft(1, "Two pots", listOf("imeta", "url $picture", "m image/jpeg")))
        assertEquals("Two pots", note.text)
        assertEquals(listOf(picture), note.media.map { it.url })
        assertTrue("web finds it in the text", note.toInner().content.endsWith("\n\n$picture"))
    }

    @Test fun `a quoted note stays quoted`() {
        for (name in listOf("quote", "quoteFirst")) {
            val note = opened(name)
            assertTrue(name, note.text.startsWith("Try this\n\nnostr:nevent1"))
            assertEquals(name, listOf(picture), note.media.map { it.url })
            assertEquals(name, 1, note.toInner().tags.count { it[0] == "q" && it[1] == "c".repeat(64) })
        }
    }

    @Test fun `a quote named only in a tag gets its link, once`() {
        val note = NoteDraft.from(draft(1, "Try this", listOf("q", "c".repeat(64), "", "b".repeat(64))))
        assertTrue(note.text.startsWith("Try this\n\nnostr:nevent1"))
        assertEquals(note, note.again())
    }

    @Test fun `who a draft is for is read and written as web does`() {
        val pantry = opened("pantry").send
        assertEquals(SendChoices.Audience.PANTRY, pantry.audience)
        assertEquals(1700000000123L, pantry.audienceAt)
        assertEquals(listOf("wss://a.test", "wss://b.test"), opened("relays").send.relays)
        assertFalse(opened("everyoneAgain").send.isNarrowed)
        assertTrue(opened("sensitive").send.sensitive)
        for (name in listOf("pantry", "relays", "everyoneAgain", "sensitive")) {
            val own = setOf("zapcooking-send", "zapcooking-sensitive", "content-warning")
            assertEquals(name, fromWeb(name).tags.filter { it[0] in own }, opened(name).toInner().tags.filter { it[0] in own })
        }
        assertEquals("nothing was chosen", emptyList<List<String>>(), opened("words").send.toTags())
    }

    @Test fun `another app's reason for a warning is kept`() {
        val note = NoteDraft.from(draft(1, "Raw", listOf("content-warning", "blood")))
        assertTrue(listOf("content-warning", "blood") in note.toInner().tags)
    }

    @Test fun `a web poll keeps its options, choice and length`() {
        val poll = opened("poll").poll!!
        assertEquals(listOf("Pho", "Ramen"), poll.options)
        assertTrue(poll.multiple)
        assertEquals(1_086_400L, poll.ends!!.closesAt(1_000_000L))
        assertEquals(fromWeb("poll").tags.drop(1), opened("poll").toInner().tags)

        val open = opened("pollOpen").poll!!
        assertEquals(listOf("Pho", ""), open.options)
        assertFalse(open.multiple)
        assertNull(open.ends!!.closesAt(1_000_000L))
    }

    @Test fun `another app's closing date is kept, and an unreadable one is none`() {
        fun ends(vararg tag: String) = NoteDraft.from(draft(1068, "?", listOf("option", "a", "Pho"), tag.toList())).poll!!.ends?.closesAt(5)
        assertEquals(99L, ends("endsAt", "99"))
        assertNull(ends("zc-ends", "{"))
        assertNull(ends("zc-ends", "[]"))
        assertEquals(65L, ends("zc-ends", """{"kind":"in","secs":60}"""))
    }

    @Test fun `a zap poll keeps its limits`() {
        val note = NoteDraft("?", poll = NoteDraft.Poll(listOf("Pho", "Ramen"), zap = NoteDraft.ZapLimits(21, 2100, 50), ends = PollEnds.at(99)))
        assertEquals(Nip69.KIND_ZAP_POLL, note.toInner().kind)
        assertEquals(note, note.again())
    }

    @Test fun `a gallery keeps its kind, caption and title`() {
        val pictures = NoteDraft("Dinner", listOf(ComposerMedia(picture, alt = "Stew", mimeType = "image/jpeg")), gallery = true, carried = listOf(listOf("title", "Sunday")))
        assertEquals(20, pictures.toInner().kind)
        assertEquals("the pictures are in the records", "Dinner", pictures.toInner().content)
        assertEquals(pictures, pictures.again().copy(carried = pictures.carried))
        assertTrue(listOf("title", "Sunday") in pictures.again().carried)

        fun kindOf(dim: String?) = NoteDraft("", listOf(ComposerMedia(video, dimensions = dim)), gallery = true).toInner().kind
        assertEquals(listOf(21, 21, 22), listOf(kindOf(null), kindOf("800x600"), kindOf("600x800")))
    }

    @Test fun `a private reply stays private, and nothing of a draft's own is published`() {
        val reply = 1 to listOf(listOf("e", "c".repeat(64), "", "root"), listOf("p", "b".repeat(64)))
        val saved = NoteDraft("Secret", privateReply = true).toInner(reply)
        val back = NoteDraft.from(draft(1, saved.content, *saved.tags.toTypedArray()))
        assertTrue(back.privateReply)
        val extras = NoteDraft.publishedExtras(
            listOf(listOf("private-reply"), listOf("zapcooking-new", "1"), listOf("zc-new", "1"), listOf("title", "Sunday")), "",
        )
        assertEquals(listOf(listOf("title", "Sunday")), extras)
    }

    @Test fun `the other people in a thread stay in a reply`() {
        val tags = listOf(listOf("e", "c".repeat(64), "", "root"), listOf("p", "b".repeat(64)), listOf("p", "d".repeat(64)))
        val note = NoteDraft.from(draft(1, "Yes", *tags.toTypedArray()))
        // Opened without the parent at hand, the reply's own tags name only its author.
        val saved = note.toInner(1 to tags.take(2))
        assertEquals(listOf("b", "d").map { it.repeat(64) }, saved.tags.filter { it[0] == "p" }.map { it[1] })
    }

    @Test fun `an expired draft says so`() {
        val wrapper = NostrEvent("", me, 1L, Nip37.KIND_DRAFT, listOf(listOf("d", "d1"), listOf("k", "1"), listOf("expiration", "100")), "", "")
        val draft = Nip37.parseDraft(wrapper, web["words"].toString())!!
        assertFalse(draft.isExpired(99))
        assertTrue(draft.isExpired(100))
        val without = Nip37.parseDraft(wrapper.copy(tags = wrapper.tags.take(2)), web["words"].toString())!!
        assertFalse(without.isExpired(Long.MAX_VALUE))
    }

    @Test fun `relays keep a draft for 90 days after its last save, as on web`() {
        assertEquals(
            listOf(listOf("d", "d1"), listOf("k", "1068"), listOf("expiration", "1707776000")),
            Nip37.buildDraftTags("d1", 1068, nowSeconds = 1_700_000_000),
        )
    }

    /** For checking against web's own reader: `ANDROID_DRAFTS_OUT=file` writes what this app saves. */
    @Test fun `saved drafts can be handed to web`() {
        val out = System.getenv("ANDROID_DRAFTS_OUT") ?: return
        val all = buildJsonObject {
            for (name in web.keys) opened(name).toInner().let { inner ->
                put(name, buildJsonObject {
                    put("kind", JsonPrimitive(inner.kind))
                    put("content", JsonPrimitive(inner.content))
                    put("tags", buildJsonArray { inner.tags.forEach { t -> add(buildJsonArray { t.forEach { add(JsonPrimitive(it)) } }) } })
                })
            }
        }
        java.io.File(out).writeText(all.toString())
    }
}
