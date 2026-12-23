package cooking.zap.app.relay

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.MuteRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app's real relay pool against made-up relays. All posts are made up. */
class PostReaderTest {
    private val relays = FakeRelays()
    private val keys = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 100_000
    private val primal = "relay.primal.net"
    private val ditto = "relay.ditto.pub"
    private val both = PostRelays.HASHTAGS
    private val filter = Filter(kinds = listOf(1), tTags = listOf("soup"), limit = 100)

    @After fun down() = relays.close()

    private fun post(at: Long, tag: String = "soup") =
        NostrEvent.create(keys.privkey, keys.pubkey, 1, "made-up post $at $tag", listOf(listOf("t", tag)), at)

    private fun hold(host: String, vararg posts: NostrEvent) = posts.forEach { relays.events += host to it }

    private class Got(val posts: List<String>, val reads: Map<String, PostRead>)

    private fun read(
        filters: List<Filter> = listOf(filter),
        retry: Boolean = false,
        timeoutMs: Long = 3_000,
        isGenuine: (NostrEvent) -> Boolean = NostrEvent::verifySignature,
        onRelay: (String, PostRead) -> Unit = { _, _ -> },
    ): Got = runBlocking {
        val posts = mutableListOf<String>()
        val reads = PostReader(relays.pool, connectMs = 2_000, timeoutMs = timeoutMs, isGenuine = isGenuine)
            .read("posts", both, filters, retry, onRelay) { posts += it.id }
        PostReader.subIds("posts", filters).forEach(relays.pool::closeOnAllRelays)
        Got(posts, reads)
    }

    @Test fun `a post both relays hold comes once`() {
        val shared = post(now)
        val a = post(now - 1)
        val b = post(now - 2)
        hold(primal, shared, a)
        hold(ditto, shared, b)
        val got = read()
        assertEquals(3, got.posts.size)
        assertEquals(setOf(shared.id, a.id, b.id), got.posts.toSet())
        assertEquals(PostRead(true, 2, now - 1), got.reads[PostRelays.PRIMAL])
        assertEquals(PostRead(true, 2, now - 2), got.reads[PostRelays.DITTO])
    }

    @Test fun `either relay can fail in any way without costing the other's posts`() {
        val shared = post(now)
        hold("*", shared)
        for (broken in listOf(primal, ditto)) for (how in FakeRelays.Mode.entries - FakeRelays.Mode.ANSWERS) {
            relays.modes.clear()
            relays.modes[broken] = how
            both.forEach { relays.pool.disconnectRelay(it) } // a relay that is down can't answer on an old connection
            // retry: the case before may have left the relay resting.
            val got = read(retry = true, timeoutMs = 1_500)
            assertEquals("$broken $how", listOf(shared.id), got.posts)
            assertEquals("$broken $how", mapOf("wss://$primal" to (broken != primal), "wss://$ditto" to (broken != ditto)), got.reads.mapValues { it.value.finished })
        }
    }

    @Test fun `a relay that is done is reported before a slow one`() {
        hold("*", post(now))
        relays.modes[ditto] = FakeRelays.Mode.SILENT
        val start = System.nanoTime()
        val at = HashMap<String, Long>()
        read(timeoutMs = 2_500, onRelay = { url, _ -> at[url] = (System.nanoTime() - start) / 1_000_000 })
        assertEquals(setOf(PostRelays.PRIMAL), at.keys)
        assertTrue("$at", at.getValue(PostRelays.PRIMAL) < 2_000)
    }

    @Test fun `no relay reached is a failure, and none with posts is not`() {
        assertTrue(read().reads.values.all { it.finished && it.count == 0 && it.oldest == null })
        relays.all = FakeRelays.Mode.DOWN
        both.forEach { relays.pool.disconnectRelay(it) }
        assertTrue(read().reads.values.none { it.finished })
    }

    @Test fun `trying again reaches a relay that failed a moment ago`() {
        val p = post(now)
        hold("*", p)
        relays.all = FakeRelays.Mode.DOWN
        assertEquals(emptyList<String>(), read().posts)
        relays.all = FakeRelays.Mode.ANSWERS
        assertEquals(listOf(p.id), read(retry = true).posts)
    }

    @Test fun `forged posts are left out`() {
        val real = post(now)
        hold("*", real.copy(content = "changed after signing"), post(now - 1).copy(sig = "0".repeat(128)))
        assertEquals(emptyList<String>(), read().posts)
        // A forged copy from one relay doesn't hide the real post on the other.
        relays.events.clear()
        hold(primal, real.copy(content = "changed after signing"))
        hold(ditto, real)
        assertEquals(listOf(real.id), read().posts)
    }

    @Test fun `accounts the app blocks for everyone are left out`() {
        val ok = post(now)
        hold("*", ok, post(now - 1).copy(id = "b".repeat(64), pubkey = MuteRepository.APP_BLOCKED_PUBKEYS.first()))
        assertEquals(listOf(ok.id), read(isGenuine = { true }).posts)
    }

    @Test fun `several requests at once go as far back as the shortest one`() {
        hold("*", post(now), post(now - 50), post(now - 10, "bread"))
        val got = read(listOf(filter, filter.copy(tTags = listOf("bread"))))
        assertEquals(3, got.posts.size)
        assertEquals(now - 10, got.reads.getValue(PostRelays.DITTO).oldest)
    }

    @Test fun `a relay that ignores the end date can't be paged forever`() {
        // Without `pages` the made-up relays send everything they hold.
        hold("*", post(now))
        val got = read(listOf(filter.copy(until = now - 5)))
        assertEquals(emptyList<String>(), got.posts)
        assertTrue(got.reads.values.all { it.finished && it.oldest == null })
    }

    @Test fun `a closed relay is known by its host`() {
        for (url in listOf("wss://search.nostrarchives.com", "wss://NostrArchives.com/", "wss://feeds.nostrarchives.com/notes/trending/zaps/7d", "ws://api.nostrarchives.com:443")) {
            assertTrue(url, PostRelays.isClosed(url))
        }
        for (url in both + listOf("wss://notnostrarchives.com", "wss://relay.example.com/nostrarchives.com", "")) {
            assertFalse(url, PostRelays.isClosed(url))
        }
    }

    // ---- paging ---------------------------------------------------------------

    private fun PostPages.sent(url: String, oldest: Long?) = record(url, PostRead(true, if (oldest == null) 0 else 100, oldest))

    @Test fun `the next page starts where the relay that got least far back stopped`() {
        val pages = PostPages()
        assertNull(pages.nextUntil())
        assertFalse(pages.atEnd())
        pages.sent("a", now - 4 * 3600)
        pages.sent("b", now - 13 * 3600)
        assertEquals(now - 4 * 3600 - 1, pages.nextUntil())
        pages.sent("a", now - 8 * 3600)
        assertEquals(now - 8 * 3600 - 1, pages.nextUntil())
        // Reading the newest posts again doesn't undo that.
        pages.sent("a", now)
        assertEquals(now - 8 * 3600 - 1, pages.nextUntil())
    }

    @Test fun `a relay that has no more, or stops answering, doesn't hold the other back`() {
        val pages = PostPages()
        pages.sent("a", now - 4)
        pages.sent("b", now - 13)
        pages.record("a", PostRead(false))
        assertEquals(now - 14, pages.nextUntil())
        // Nobody answers: carry on from there later, this isn't the end.
        pages.record("b", PostRead(false))
        assertEquals(now - 5, pages.nextUntil())
        assertFalse(pages.atEnd())
        pages.sent("a", null)
        assertFalse(pages.atEnd())
        assertEquals(now - 14, pages.nextUntil())
        pages.sent("b", null)
        assertNull(pages.nextUntil())
        assertTrue(pages.atEnd())
        pages.clear()
        assertFalse(pages.atEnd())
    }
}
