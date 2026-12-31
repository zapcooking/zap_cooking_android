package cooking.zap.app.repo

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.viewmodel.PhoneStorage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Only its author can delete a post, whatever comes first and also after a restart. All events are made up. */
class DeletionSignersTest {
    private val author = Keys.generate()
    private val other = Keys.generate()
    private val me = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 1_000
    private val storage = PhoneStorage()
    private var made = 0

    private val Keys.Keypair.hex get() = pubkey.toHex()
    private fun by(who: Keys.Keypair, kind: Int = 1, tags: List<List<String>> = emptyList(), at: Long = now + ++made) =
        NostrEvent.create(who.privkey, who.pubkey, kind, "made-up food post", tags, at)
    private fun request(who: Keys.Keypair, vararg posts: NostrEvent) = by(who, 5, posts.map { listOf("e", it.id) })
    private fun reply(who: Keys.Keypair, to: NostrEvent) = by(who, tags = listOf(listOf("e", to.id, "", "root"), listOf("p", to.pubkey)))

    /** The app after a start. */
    private fun app(own: Set<String> = emptySet(), pubkey: Keys.Keypair = me) = EventRepository().also {
        it.currentUserPubkey = pubkey.hex
        it.deletedEventsRepo = deletedEventsForTest(storage, pubkey.hex, { own })
    }
    private val EventRepository.deleted get() = deletedEventsRepo!!
    /** Whether [post] can be shown when it comes from a relay. */
    private fun EventRepository.takes(post: NostrEvent): Boolean { addEvent(post); return getEvent(post.id) != null }

    // ---- who asked ------------------------------------------------------------

    @Test fun `someone else's request changes nothing, before the post and after it`() {
        val post = by(author)
        app().run {
            addEvent(request(other, post))
            assertTrue(takes(post))
            assertTrue("after a restart", app().takes(post))
        }
        val later = by(author)
        app().run {
            assertTrue(takes(later))
            addEvent(request(other, later))
            assertNotNull(getEvent(later.id))
        }
        assertTrue("after a restart", app().takes(later))
    }

    @Test fun `a private reply removed on this phone counts as deleted, also after a restart`() {
        val reply = by(other).copy(sig = "")
        for (when_ in listOf("now", "after a restart")) app().deleted.run {
            if (when_ == "now") markDeletedHere(reply.id)
            assertTrue(when_, isDeleted(reply))
            assertTrue(when_, isDeletedOrReported(reply))
            assertFalse(when_, isDeleted(by(other)))
        }
    }

    @Test fun `the author's request counts, before the post and after it`() {
        val post = by(author)
        app().run {
            addEvent(request(author, post))
            assertFalse(takes(post))
        }
        assertFalse("after a restart", app().takes(post))
        val later = by(author)
        app().run {
            assertTrue(takes(later))
            addEvent(request(author, later))
            assertNull(getEvent(later.id))
        }
        assertFalse("after a restart", app().takes(later))
    }

    @Test fun `someone else's request first doesn't keep the author's out`() {
        val post = by(author)
        app().run {
            addEvent(request(other, post))
            addEvent(request(author, post))
            assertFalse(takes(post))
        }
        assertFalse("after a restart", app().takes(post))
    }

    @Test fun `a request that names posts by two people deletes only its signer's`() {
        val theirs = by(author)
        val own = by(other)
        app().run {
            addEvent(theirs)
            addEvent(own)
            addEvent(request(other, theirs, own))
            assertNotNull(getEvent(theirs.id))
            assertNull(getEvent(own.id))
        }
        app().run {
            assertTrue(takes(theirs))
            assertFalse(takes(own))
        }
    }

    @Test fun `only the author's request takes a post out of an open feed`() = runBlocking {
        val post = by(author)
        val kept = by(author)
        val app = app()
        app.addEvent(post)
        app.addEvent(kept)
        app.addEvent(request(other, post))
        app.rebuildFeedFromCache()
        assertEquals(setOf(post.id, kept.id), withTimeout(5_000) { app.feed.first { it.size >= 2 } }.map { it.id }.toSet())
        app.addEvent(request(author, post))
        assertEquals(listOf(kept.id), withTimeout(5_000) { app.feed.first { it.size == 1 } }.map { it.id })
    }

    // ---- the lists and screens that ask -------------------------------------

    @Test fun `relay, trending and food feeds ask who wrote the post`() = runBlocking {
        val feeds = listOf<EventRepository.(NostrEvent) -> Unit>(
            { addRelayFeedEvent(it) }, { addTrendingFeedEvent(it) }, { addHashtagFeedEvent(it) },
        )
        for (add in feeds) {
            val named = by(author)
            val gone = by(author)
            val last = by(author)
            val app = app()
            app.addEvent(request(other, named))
            app.addEvent(request(author, gone))
            listOf(gone, named, last).forEach { app.add(it) }
            val shown = withTimeout(5_000) { app.relayFeed.first { it.size >= 2 } }
            assertEquals(setOf(named.id, last.id), shown.map { it.id }.toSet())
        }
    }

    @Test fun `a thread leaves out what its author deleted, and what hangs off a post that isn't here stays`() {
        val app = app()
        val root = by(author)
        val named = reply(author, root)
        val gone = reply(author, root)
        val missing = reply(other, root)
        val below = reply(author, missing)
        val stranger = Keys.generate()
        listOf(root, named, gone, below).forEach(app::addEvent)
        listOf(named, gone, missing).forEach { app.addReplyCount(root.id, it.id) }
        app.addReplyCount(missing.id, below.id)
        app.addEvent(request(stranger, root, named, missing))
        app.deleted.markDeleted(listOf(gone.id), author.hex)
        assertEquals(setOf(root.id, named.id, below.id), app.getCachedThreadEvents(root.id).map { it.id }.toSet())
    }

    @Test fun `recipes and Fresh ask who wrote the post, and a deleted address still counts`() {
        val recipe = by(author, 30023, listOf(listOf("d", "soup"), listOf("t", "zapcooking")))
        val deleted = app().deleted
        deleted.markDeleted(listOf(recipe.id), other.hex)
        assertFalse(deleted.isEventDeleted(recipe))
        deleted.markDeletedAddress(30023, author.hex, "soup", recipe.created_at)
        assertTrue(deleted.isEventDeleted(recipe))
        assertTrue("after a restart", app().deleted.isEventDeleted(recipe))
        val second = by(author, 30023, listOf(listOf("d", "bread")))
        deleted.markDeleted(listOf(second.id), author.hex)
        assertTrue(deleted.isEventDeleted(second))
    }

    // ---- what earlier versions saved -------------------------------------------

    @Test fun `an id saved by an earlier version counts only for posts by accounts on this phone`() {
        val second = Keys.generate()
        val mine = by(me)
        val seconds = by(second)
        val theirs = by(author)
        storage.savedByEarlierVersion(me.hex, mine, seconds, theirs)
        repeat(2) { // the update, and a restart
            app(own = setOf(second.hex)).run {
                assertFalse(takes(mine))
                assertFalse(takes(seconds))
                assertTrue(takes(theirs))
            }
        }
        assertEquals(
            "they stay as they were", setOf(mine.id, seconds.id, theirs.id),
            storage.file("wisp_deleted_events_${me.hex}").values["deleted_event_ids"],
        )
    }

    @Test fun `other people's posts with an old id leave the database once`() {
        val theirs = by(author)
        storage.savedByEarlierVersion(me.hex, theirs)
        val asked = ArrayList<Pair<Set<String>, Set<String>>>()
        fun start(works: Boolean) = app(own = setOf(other.hex)).deleted.removeOldOnce { ids, except -> asked += ids to except; works }
        start(works = false)
        start(works = true) // again, because it didn't work
        start(works = true)
        assertEquals(List(2) { setOf(theirs.id) to setOf(other.hex, me.hex) }, asked)
    }

    @Test fun `another account and back`() {
        val mine = by(me)
        val address = by(me, 30023, listOf(listOf("d", "soup")))
        val second = by(other)
        val app = app()
        app.deleted.markDeleted(listOf(mine.id), me.hex)
        app.deleted.markDeletedAddress(30023, me.hex, "soup")
        app.deleted.reload(other.hex)
        assertFalse(app.deleted.isDeleted(mine))
        app.deleted.markDeleted(listOf(second.id), other.hex)
        app.deleted.reload(me.hex)
        assertTrue(app.deleted.isDeleted(mine))
        assertTrue(app.deleted.isEventDeleted(address))
        assertFalse(app.deleted.isDeleted(second))
        app(pubkey = other).run { assertTrue(deleted.isDeleted(second)) }
    }

    // ---- the file ----------------------------------------------------------------

    private fun id(n: Int) = n.toString(16).padStart(64, '0')
    private val file = File(storage.filesDir, "requests.txt")
    private fun signers(limit: Int = DeletionSigners.LIMIT) =
        DeletionSigners(file, isOwn = { it == me.hex }, isFollowed = { it == author.hex }, limit = limit)

    @Test fun `when it's full, strangers' requests go first and the member's own never`() {
        signers(limit = 100).run {
            add((1..20).map(::id), me.hex)
            add((21..40).map(::id), author.hex)
            for (n in 41..400) add(listOf(id(n)), other.hex)
        }
        fun left(signer: String, ids: IntRange) = signers(limit = 100).let { all -> ids.count { all.has(id(it), signer) } }
        assertEquals(20, left(me.hex, 1..20))
        assertEquals(20, left(author.hex, 21..40))
        assertTrue(left(other.hex, 41..400) in 40..60)
        assertEquals("the newest stay", 40, left(other.hex, 361..400))

        // Only then those of people the member follows, oldest first.
        signers(limit = 100).add((401..500).map(::id), author.hex)
        assertEquals(20, left(me.hex, 1..20))
        assertEquals(0, left(other.hex, 41..400))
        assertEquals(0, left(author.hex, 21..40))
        assertTrue(signers(limit = 100).has(id(500), author.hex))
    }

    @Test fun `a full file keeps the member's own`() {
        signers().add(listOf(id(1)), me.hex)
        for (some in (2..60_000).chunked(5_000)) signers().add(some.map(::id), other.hex)
        assertTrue(signers().has(id(1), me.hex))
        assertTrue(signers().has(id(60_000), other.hex))
        assertTrue(file.useLines { lines -> lines.count { it.isNotBlank() } } <= DeletionSigners.LIMIT)
    }

    @Test fun `a line that was cut off loses only itself`() {
        signers().add(listOf(id(1), id(2)), me.hex)
        file.writeText(file.readText().dropLast(10))
        signers().add(listOf(id(3)), me.hex)
        signers().run {
            assertTrue(has(id(1), me.hex))
            assertFalse(has(id(2), me.hex))
            assertTrue(has(id(3), me.hex))
        }
    }

    @Test fun `only ids of posts are kept`() {
        val twoLines = "${id(7)} ${me.hex}\n${id(8)}"
        signers().add(listOf("", "short", "A".repeat(64), twoLines, "${id(2)} ", id(3)), other.hex)
        signers().run {
            assertTrue(has(id(3), other.hex))
            assertFalse(has(id(7), me.hex))
        }
        assertEquals(1, file.readLines().count { it.isNotBlank() })
    }

    @Test fun `a file that can't be written is written again later`() {
        val signers = signers()
        assertFalse(signers.has(id(1), me.hex))
        assertTrue(file.mkdirs()) // a folder in its place
        signers.add(listOf(id(1)), me.hex)
        assertTrue(signers.has(id(1), me.hex))
        assertTrue(file.delete())
        signers.add(listOf(id(2)), me.hex)
        signers().run { assertTrue(has(id(1), me.hex) && has(id(2), me.hex)) }
    }
}
