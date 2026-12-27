package cooking.zap.app.bites

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Posting a Bite ends with exactly one post, whatever goes wrong. Against made-up relays, with the
 * same cases as the iPhone's `BitePostTests`.
 */
class BitePostTest {
    private val start = 1_800_000_000L
    private val ana = Keys.generate()
    private val me = LocalSigner(ana.privkey, ana.pubkey)
    private val video = BiteDraft.Video("https://v.example/a.mp4", "video/mp4", 900, 12.34)

    private enum class Way { TAKE, UNREACHABLE, TAKE_WITHOUT_SAYING, TOO_OLD }

    /** The relays act as one, and keep the newest version of each clip. */
    private inner class Relays : BiteRelays {
        var way = Way.TAKE
        var clock = start
        var looksUp = true
        private val held = mutableMapOf<String, NostrEvent>()
        val posts: List<NostrEvent> get() = held.values.toList()
        /** One per try, though each goes to three relays. */
        val sent = mutableListOf<NostrEvent>()

        fun send(event: NostrEvent, url: String): BitePost.Answer {
            if (url == BiteDeletion.CONFIRM[0]) sent += event
            if (way == Way.UNREACHABLE) return BitePost.Answer.Silent
            if (way == Way.TOO_OLD && event.created_at < clock - 60) return BitePost.Answer.Refused("invalid: created_at too far off")
            val key = BiteRules.clipKey(event)
            if (event.created_at > (held[key]?.created_at ?: 0)) held[key] = event
            return if (way == Way.TAKE_WITHOUT_SAYING) BitePost.Answer.Silent else BitePost.Answer.Took
        }

        override suspend fun ask(url: String, filters: List<cooking.zap.app.nostr.Filter>, timeoutMs: Long): BiteRelays.Answer {
            val ids = filters.flatMap { it.ids.orEmpty() }
            return BiteRelays.Answer(if (looksUp) posts.filter { it.id in ids } else emptyList(), finished = looksUp)
        }
    }

    private val relays = Relays()
    private var account: String? = me.pubkeyHex
    private var uploads = 0
    private var signs = 0
    private var publishing = 0
    private var upload: () -> BiteDraft.Video = { video }
    private var refuses = false
    private var whileSigning = {}
    /** The signer app answers with this instead. */
    private var answers: (NostrEvent) -> NostrEvent = { it }
    private var draft: BiteDraft? = null
    private val saved get() = draft!!

    private fun fresh(caption: String = " Plum cake \nYum") = BiteDraft(caption = caption)

    private fun post(from: BiteDraft, poster: String? = null): String = runBlocking {
        val post = BitePost(
            owner = me.pubkeyHex,
            upload = { uploads++; upload() },
            poster = { poster },
            sign = {
                signs++
                whileSigning()
                if (refuses) throw IllegalStateException("made-up refusal")
                answers(me.signEvent(Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, it.content, it.tags, it.createdAt))
            },
            send = { event, url -> relays.send(event, url) },
            relays = relays,
            account = { account },
            client = { null },
            now = { relays.clock },
        )
        when (val outcome = post.post(from, save = { draft = it }, onPublishing = { publishing++ })) {
            is BitePost.Outcome.Live -> if (outcome.everywhere) "live" else "live, not everywhere"
            is BitePost.Outcome.NotUploaded -> "not uploaded" + outcome.problem?.let { ", $it" }.orEmpty()
            BitePost.Outcome.NotSigned -> "not signed"
            BitePost.Outcome.NotPublished -> "not published"
            BitePost.Outcome.Stopped -> "stopped"
        }
    }

    private fun NostrEvent.value(name: String) = tags.first { it[0] == name }[1]

    @Test fun `one post when all goes well`() {
        assertEquals("live", post(fresh()))
        assertEquals(1, relays.posts.size)
        assertEquals(listOf(1, 1, 1), listOf(uploads, signs, publishing))
        assertTrue(relays.posts.single().verifySignature())
    }

    @Test fun `one post when the upload fails, then works`() {
        val draft = fresh()
        upload = { throw IOException("offline") }
        assertEquals("not uploaded", post(draft))
        assertEquals(0, signs)
        assertTrue(relays.sent.isEmpty())
        assertNull(this.draft)
        upload = { throw BiteUpload.Unusable(BiteUpload.Problem.LOCATION) }
        assertEquals("not uploaded, LOCATION", post(draft))
        assertTrue(relays.sent.isEmpty())
        upload = { video }
        assertEquals("live", post(draft))
        assertEquals(1, relays.posts.size)
    }

    @Test fun `one post when publishing fails, without uploading or signing again`() {
        relays.way = Way.UNREACHABLE
        assertEquals("not published", post(fresh()))
        assertEquals(video, saved.video)
        relays.way = Way.TAKE
        relays.clock = start + 3600
        assertEquals("live", post(saved))
        assertEquals(listOf(1, 1, 1), listOf(uploads, signs, relays.posts.size))
        assertEquals(2, relays.sent.size)
        assertEquals(1, relays.sent.map { it.id }.toSet().size)
    }

    @Test fun `one post when a relay takes it and the answer is lost`() {
        relays.way = Way.TAKE_WITHOUT_SAYING
        assertEquals("live", post(fresh()))
        assertEquals(1, relays.posts.size)
    }

    @Test fun `one post when even looking for it fails, and it's sent again`() {
        relays.way = Way.TAKE_WITHOUT_SAYING
        relays.looksUp = false
        assertEquals("not published", post(fresh()))
        relays.looksUp = true
        assertEquals("live", post(saved))
        assertEquals(1, relays.posts.size)
        assertEquals(1, signs)
    }

    @Test fun `one post when it's changed after a lost answer, even if the clock went back`() {
        relays.way = Way.TAKE_WITHOUT_SAYING
        relays.looksUp = false
        post(fresh())
        relays.way = Way.TAKE
        relays.looksUp = true
        relays.clock = start - 100
        assertEquals("live", post(saved.copy(caption = "Plum tart")))
        val live = relays.posts.single()
        assertEquals(1, uploads)
        assertEquals("Plum tart", live.value("title"))
        assertEquals(start + 1, live.created_at)
        assertEquals("$start", live.value("published_at"))
    }

    @Test fun `one post when relays say the saved event is too old`() {
        relays.way = Way.UNREACHABLE
        post(fresh())
        relays.way = Way.TOO_OLD
        relays.clock = start + 7200
        assertEquals("live", post(saved))
        assertEquals(listOf(1, 2, 1), listOf(uploads, signs, relays.posts.size))
        assertEquals("$start", relays.posts.single().value("published_at"))
    }

    @Test fun `a refusal for another reason isn't signed again`() {
        assertTrue(BitePost.isTooOld(BitePost.Answer.Refused("invalid: event too old")))
        assertFalse(BitePost.isTooOld(BitePost.Answer.Refused("blocked: not on the list")))
        assertFalse(BitePost.isTooOld(BitePost.Answer.Silent))
        assertFalse(BitePost.isTooOld(BitePost.Answer.Took))
    }

    @Test fun `nothing is sent once someone else is signed in`() {
        whileSigning = { account = "someone" }
        assertEquals("stopped", post(fresh()))
        assertTrue(relays.sent.isEmpty())

        account = me.pubkeyHex
        upload = { account = "someone"; video }
        assertEquals("stopped", post(fresh()))
        assertEquals(1, signs)
        assertEquals(video, saved.video)
        assertEquals("stopped", post(fresh()))
        assertEquals(2, uploads)
        assertTrue(relays.sent.isEmpty())
    }

    @Test fun `a refused signature keeps the upload`() {
        refuses = true
        assertEquals("not signed", post(fresh()))
        assertTrue(relays.sent.isEmpty())
        refuses = false
        assertEquals("live", post(saved))
        assertEquals(1, uploads)
    }

    @Test fun `what a signer app changed isn't sent`() {
        val ben = Keys.generate()
        val other = NostrEvent.create(ben.privkey, ben.pubkey, Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, "x", listOf(listOf("d", "x")), start)
        val changes = listOf<(NostrEvent) -> NostrEvent>(
            { other },
            // The right Bite, signed by the app's other account.
            { NostrEvent.create(ben.privkey, ben.pubkey, it.kind, it.content, it.tags, it.created_at) },
            { it.copy(content = "changed") },
            { it.copy(tags = it.tags + listOf(listOf("location", "home"))) },
            { it.copy(created_at = it.created_at + 5) },
            { it.copy(kind = 1) },
            { it.copy(sig = other.sig) },
        )
        for (change in changes) {
            answers = change
            assertEquals("not signed", post(fresh()))
        }
        assertTrue(relays.sent.isEmpty())
    }

    @Test fun `an event signed for another account is signed again`() {
        relays.way = Way.UNREACHABLE
        post(fresh())
        val ben = Keys.generate()
        val template = BiteTemplate.of(saved, start, null)!!
        val theirs = NostrEvent.create(ben.privkey, ben.pubkey, Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, template.content, template.tags, start)
        relays.way = Way.TAKE
        assertEquals("live", post(saved.copy(signed = theirs)))
        assertEquals(listOf(me.pubkeyHex), relays.posts.map { it.pubkey })
    }

    @Test fun `with its still, or without one`() {
        post(fresh(), poster = "https://v.example/a.jpg")
        assertEquals("https://v.example/a.jpg", BiteVideo.of(relays.sent.last())?.poster)
        post(fresh())
        assertNull(BiteVideo.of(relays.sent.last())?.poster)
    }
}
