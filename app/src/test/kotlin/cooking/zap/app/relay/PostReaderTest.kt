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
    private var readCount = 0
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
        // A new name each time: the pool can ask twice as a relay connects, and the second
        // answer would then end the next read.
        val name = "posts-read-${++readCount}"
        val posts = mutableListOf<String>()
        val reads = PostReader(relays.pool, connectMs = 2_000, timeoutMs = timeoutMs, isGenuine = isGenuine)
            .read(name, both, filters, retry, onRelay) { posts += it.id }
        PostReader.subIds(name, filters).forEach(relays.pool::closeOnAllRelays)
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
        for (broken in listOf(primal, ditto)) for (how in listOf(FakeRelays.Mode.SILENT, FakeRelays.Mode.REFUSES, FakeRelays.Mode.DOWN)) {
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
        // Not the count: the pool can ask twice as a relay connects.
        assertEquals(both.associateWith { true to now - 10 }, got.reads.mapValues { it.value.finished to it.value.oldest })
    }

    @Test fun `one request ending twice doesn't cut the others short`() {
        relays.endsTwice = true
        val bread = post(now, "bread")
        hold("*", post(now - 10), bread)
        val got = read(listOf(filter, filter.copy(tTags = listOf("bread"))))
        assertTrue(bread.id in got.posts)
        // A relay whose bread post was missed would only go back to the soup post.
        assertEquals(both.associateWith { true to now }, got.reads.mapValues { it.value.finished to it.value.oldest })
    }

    @Test fun `a relay that ignores the end date can't be paged forever`() {
        relays.all = FakeRelays.Mode.IGNORES_UNTIL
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

    private fun PostPages.sent(vararg oldest: Pair<String, Long?>) =
        record(oldest.associate { (url, at) -> url to PostRead(true, if (at == null) 0 else 100, at) })

    @Test fun `the next page starts where the relay that got least far back stopped`() {
        val pages = PostPages()
        assertNull(pages.nextUntil())
        assertFalse(pages.atEnd())
        pages.sent("a" to now - 4 * 3600, "b" to now - 13 * 3600)
        assertEquals(now - 4 * 3600 - 1, pages.nextUntil())
        pages.sent("a" to now - 8 * 3600)
        assertEquals(now - 8 * 3600 - 1, pages.nextUntil())
        // Reading the newest posts again doesn't undo that.
        pages.sent("a" to now)
        assertEquals(now - 8 * 3600 - 1, pages.nextUntil())
    }

    @Test fun `a relay that has no more, or stops answering, doesn't hold the other back`() {
        val pages = PostPages()
        pages.sent("a" to now - 4, "b" to now - 13)
        pages.record(mapOf("a" to PostRead(false), "b" to PostRead(true, 100, now - 20)))
        assertEquals(now - 21, pages.nextUntil())
        // Nobody answers: the same page is asked again later. Not further up, where posts are shown already.
        pages.record(mapOf("a" to PostRead(false), "b" to PostRead(false)))
        assertEquals(now - 21, pages.nextUntil())
        assertFalse(pages.atEnd())
        pages.sent("a" to null)
        assertFalse(pages.atEnd())
        assertEquals(now - 21, pages.nextUntil())
        pages.sent("b" to null)
        assertNull(pages.nextUntil())
        assertTrue(pages.atEnd())
        pages.clear()
        assertFalse(pages.atEnd())
    }

    @Test fun `one relay with nothing at all isn't the end while the other is down`() {
        val pages = PostPages()
        pages.startAt(now)
        pages.record(mapOf("a" to PostRead(true), "b" to PostRead(false)))
        assertEquals(now, pages.nextUntil())
        assertFalse(pages.atEnd())
    }

    // ---- paging with saved posts on screen ------------------------------------

    /** Two relays, 100 posts a page: 25 an hour on the first, 8 on the second, as measured. Dates are seconds back. */
    private inner class Tab(
        hours: Int = 200,
        val held: Map<String, List<Long>> = mapOf(
            "a" to (0 until hours * 25).map { now - it * 144L },
            "b" to (0 until hours * 8).map { now - it * 450L - 1 },
        ),
    ) {
        val down = mutableSetOf<String>()
        val shown = sortedSetOf<Long>()
        val pages = SavedPostPages()
        var asked = 0

        fun read(until: Long, since: Long?): Map<String, PostRead> {
            asked++
            return held.mapValues { (url, posts) ->
                if (url in down) return@mapValues PostRead(false)
                val sent = posts.filter { it <= until && it >= (since ?: 0) }.take(100)
                shown += sent
                PostRead(true, sent.size, sent.lastOrNull())
            }
        }
        fun openOrRefresh() = pages.newestRead(read(now, null))
        fun tap() = runBlocking { pages.loadOlder({ shown.firstOrNull() }) { until, since -> read(until, since) } }
        fun missing(from: Long = shown.first()) = held.filterKeys { it !in down }.values.flatten().filter { it >= from && it !in shown }
        /** Every tap must show something below what was the oldest post. */
        fun tapReachesDeeper() {
            val before = shown.first()
            assertTrue(tap())
            assertTrue("nothing new at the bottom", shown.first() < before)
        }
    }

    @Test fun `each tap adds posts at the bottom, and no hours are left out`() {
        val tab = Tab()
        tab.openOrRefresh()
        repeat(6) { tab.tapReachesDeeper() }
        // The deepest hours can still wait for the first relay, so look above where it stopped.
        assertEquals(emptyList<Long>(), tab.missing(from = now - 24 * 3600))
    }

    @Test fun `a tap reads on until something is added at the bottom`() {
        // 250 posts within minutes on one relay, and none then on the other, which already
        // reached 100 hours back: the next page has nothing below that.
        val tab = Tab(held = mapOf(
            "a" to (0 until 250).map { now - it } + (1..5000).map { now - 250 - it * 144L },
            "b" to (1..300).map { now - it * 3600L },
        ))
        tab.openOrRefresh()
        tab.tapReachesDeeper()
        assertEquals(1 + 3, tab.asked)
    }

    @Test fun `with 24 or 48 hours of saved posts, the first tap continues below them`() {
        for (hours in listOf(24, 48)) {
            val tab = Tab()
            // Saved posts are only some of what the relays hold.
            tab.shown += tab.held.values.flatten().filter { it >= now - hours * 3600 }.filterIndexed { i, _ -> i % 5 == 0 }
            tab.openOrRefresh()
            repeat(15) { tab.tapReachesDeeper() }
            assertEquals("$hours", emptyList<Long>(), tab.missing(from = now - (hours + 12) * 3600L))
            assertTrue("${tab.asked} reads", tab.asked <= 1 + 15 * 3)
        }
    }

    @Test fun `saved posts that appear after the relays answered are continued below too`() {
        for (taps in listOf(0, 2)) {
            val tab = Tab()
            tab.openOrRefresh()
            repeat(taps) { tab.tapReachesDeeper() }
            tab.shown += tab.held.values.flatten().filter { it >= now - 40 * 3600 }.filterIndexed { i, _ -> i % 5 == 0 }
            repeat(12) { tab.tapReachesDeeper() }
            assertEquals("after $taps", emptyList<Long>(), tab.missing(from = now - 45 * 3600))
        }
    }

    @Test fun `with one relay down and the other at its end, a tap asks once`() {
        val tab = Tab(hours = 20)
        tab.down += "b"
        tab.openOrRefresh()
        repeat(8) { tab.tap() }
        assertEquals(emptyList<Long>(), tab.missing(from = 0))
        val asked = tab.asked
        assertTrue(tab.tap())
        assertEquals(1, tab.asked - asked)
        // The one that was down is asked again in a refresh, and its hours are filled in.
        tab.down.clear()
        tab.openOrRefresh()
        repeat(8) { tab.tap() }
        assertEquals(emptyList<Long>(), tab.missing(from = 0))
    }

    @Test fun `a refresh while hours in between are loading keeps its own start`() = runBlocking {
        val tab = Tab()
        tab.shown += now - 48 * 3600L
        tab.openOrRefresh()
        repeat(4) { tab.tapReachesDeeper() }
        // The refresh finishes while this tap's page of missing hours is on its way.
        tab.pages.loadOlder({ tab.shown.firstOrNull() }) { until, since ->
            tab.read(until, since).also { if (since != null) tab.openOrRefresh() }
        }
        // Posts of hours the old page never reached are asked for again from the top.
        val since = mutableListOf<Long>()
        tab.pages.loadOlder({ tab.shown.firstOrNull() }) { until, from ->
            if (from != null) since += until
            tab.read(until, from)
        }
        assertEquals(listOf(tab.held.getValue("a")[99] - 1), since)
    }

    @Test fun `after a refresh Load more goes on from the bottom`() {
        val tab = Tab()
        tab.openOrRefresh()
        repeat(5) { tab.tapReachesDeeper() }
        tab.openOrRefresh()
        repeat(8) { tab.tapReachesDeeper() }
        assertEquals(emptyList<Long>(), tab.missing(from = now - 40 * 3600))
    }

    @Test fun `saved posts fewer than the first page change nothing`() {
        val tab = Tab()
        tab.shown += tab.held.getValue("a").take(20)
        tab.openOrRefresh()
        repeat(6) { tab.tapReachesDeeper() }
        assertEquals(emptyList<Long>(), tab.missing(from = now - 24 * 3600))
    }

    @Test fun `a relay that is down or has nothing older doesn't stop the other`() {
        for (url in listOf("a", "b")) {
            val tab = Tab()
            tab.down += url
            tab.openOrRefresh()
            repeat(4) { tab.tapReachesDeeper() }
            assertEquals(url, emptyList<Long>(), tab.missing())
        }
        // Both have 20 hours. At the end a tap answers, with nothing more.
        val tab = Tab(hours = 20)
        tab.openOrRefresh()
        repeat(12) { assertTrue(tab.tap()) }
        assertEquals(emptyList<Long>(), tab.missing(from = 0))
    }

    @Test fun `nothing reached says so, and paging goes on from saved posts`() {
        val tab = Tab()
        tab.shown += tab.held.getValue("a").take(300)
        tab.down += listOf("a", "b")
        tab.openOrRefresh()
        assertFalse(tab.tap())
        tab.down.clear()
        tab.tapReachesDeeper()
        tab.openOrRefresh()
        repeat(8) { tab.tapReachesDeeper() }
        assertEquals(emptyList<Long>(), tab.missing(from = now - 20 * 3600))
    }
}
