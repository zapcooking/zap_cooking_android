package cooking.zap.app.bites

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The website's feed tests, on made-up relays and clips. [PoolBiteRelaysTest] covers forged ones. */
class BitesFeedTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val now = 1_800_000_000L
    private val ana = "a1".repeat(32)
    private val ben = "b2".repeat(32)
    private var made = 0

    private val a = "wss://a.example"
    private val b = "wss://b.example"
    private val c = "wss://c.example"
    private val same = "https://v.example/same.mp4"

    @After fun stop() = scope.cancel()

    private fun event(by: String, kind: Int, at: Long, tags: List<List<String>>) =
        NostrEvent((++made).toString(16).padStart(64, '0'), by, at, kind, tags, "", "")

    private fun clip(
        d: String? = null,
        at: Long? = null,
        kind: Int = 34236,
        by: String = ana,
        url: String? = null,
        t: List<String> = listOf("foodstr"),
        warned: Boolean = false,
    ): NostrEvent {
        val n = made + 1
        return event(by, kind, at ?: (now - n), buildList {
            if (kind == 34236) add(listOf("d", d ?: "clip-$n"))
            add(listOf("imeta", "url ${url ?: "https://v.example/$n.mp4"}", "m video/mp4"))
            t.forEach { add(listOf("t", it)) }
            if (warned) add(listOf("content-warning", ""))
        })
    }

    private fun deletion(vararg tags: List<String>, by: String = ana) = event(by, 5, now, tags.toList())
    private fun address(d: String) = listOf("a", "34236:$ana:$d")

    /** Holds clips and answers like a relay, newest first and at most [cap] for each filter. */
    private fun relay(vararg held: NostrEvent, cap: Int = BitesFeed.PAGE_SIZE) = BiteRelays { _, filters, _ ->
        BiteRelays.Answer(filters.flatMap { f -> held.filter { matches(f, it) }.sortedByDescending { it.created_at }.take(cap) })
    }
    private val silent = BiteRelays { _, _, _ -> awaitCancellation() }
    private val dead = BiteRelays { _, _, _ -> BiteRelays.Answer(emptyList(), finished = false) }
    private val broken = BiteRelays { _, _, _ -> error("made-up failure") }

    private fun matches(f: Filter, e: NostrEvent): Boolean {
        fun tagged(name: String, wanted: List<String>?) = wanted == null || e.tags.any { it[0] == name && it[1] in wanted }
        return (f.kinds == null || e.kind in f.kinds!!) && (f.authors == null || e.pubkey in f.authors!!) &&
            e.created_at <= (f.until ?: Long.MAX_VALUE) &&
            tagged("t", f.tTags) && tagged("d", f.dTags) && tagged("a", f.aTags) && tagged("e", f.eTags)
    }

    private inner class Feed(relays: Map<String, BiteRelays>, val hidden: MutableStateFlow<HiddenBites> = MutableStateFlow(HiddenBites.NONE)) {
        val deleted = MutableStateFlow<List<NostrEvent>>(emptyList())
        val feed = BitesFeed(
            scope,
            { url, filters, timeoutMs -> relays.getValue(url).ask(url, filters, timeoutMs) },
            hidden,
            relays.keys.map { BitesFeed.Source(it, listOf("foodstr", "cooking")) },
            now = { now },
            graceMs = 50,
            deleted = deleted,
        )
        val state get() = feed.state.value
        val ids get() = state.ids

        suspend fun more(count: Int) = withTimeout(10_000) { feed.more(count).join() }
        suspend fun until(what: (BitesState) -> Boolean) = withTimeout(10_000) { feed.state.first(what) }
    }

    private val BitesState.ids get() = bites.map { it.event.id }

    private fun feed(vararg relays: Pair<String, BiteRelays>) = Feed(linkedMapOf(*relays))

    /** The ids shown when three relays hold these. */
    private suspend fun shown(vararg held: List<NostrEvent>): List<String> =
        Feed(listOf(a, b, c).mapIndexed { i, url -> url to relay(*held.getOrElse(i) { emptyList() }.toTypedArray()) }.toMap())
            .apply { more(5) }.ids

    @Test fun `the agreed relays are read, and diVine with foodstr alone`() {
        assertEquals(
            listOf("wss://nos.lol", "wss://relay.nostr.net", "wss://relay.primal.net", "wss://nostr.wine", "wss://relay.divine.video"),
            BitesFeed.SOURCES.map { it.url },
        )
        assertEquals(listOf("foodstr"), BitesFeed.SOURCES.last().tags)
    }

    @Test fun `a clip from three relays shows once, with all three for its link`() = runBlocking {
        val clip = clip()
        val f = feed(a to relay(clip), b to relay(clip), c to relay(clip))
        f.more(5)
        assertEquals(listOf(clip.id), f.ids)
        assertEquals(setOf(a, b, c), f.state.bites[0].relays.toSet())
        assertTrue(f.state.done && f.state.answered)
        assertFalse(f.state.loading)
    }

    @Test fun `a clip deleted on this phone goes at once, while a relay still serves it and its copy`() = runBlocking {
        val clip = clip("x", url = same)
        val copy = clip(kind = 22, url = same)
        val other = clip()
        val f = feed(a to relay(clip, copy, other))
        f.more(5)
        assertEquals(listOf(clip.id, other.id), f.ids)
        f.deleted.value = listOf(deletion(address("x")))
        assertEquals(listOf(other.id), f.until { it.bites.size == 1 }.ids)
    }

    @Test fun `the newest version shows, whichever relay has it`() = runBlocking {
        val old = clip("x", now - 100)
        val new = clip("x", now - 10)
        assertEquals(listOf(new.id), shown(listOf(old), listOf(new)))
    }

    @Test fun `a clip that lost its cooking tag goes, and the older version with it`() = runBlocking {
        val old = clip("x", now - 100)
        // No cooking tag, so only the check before showing can find it.
        val new = clip("x", now - 10, t = listOf("holiday"))
        assertEquals(emptyList<String>(), shown(listOf(old), listOf(new)))
    }

    @Test fun `what the creator deleted goes, not what someone else did`() = runBlocking {
        val gone = clip("gone", now - 100)
        val stays = clip("stays", now - 100)
        val ids = shown(listOf(gone, stays), listOf(deletion(address("gone")), deletion(address("stays"), listOf("e", stays.id), by = ben)))
        assertEquals(listOf(stays.id), ids)
    }

    @Test fun `of a kind 22 clip and its 34236 copy, the copy shows`() = runBlocking {
        val old = clip(at = now - 300, kind = 22, url = same)
        val copy = clip("copy", now - 200, url = same)
        assertEquals(listOf(copy.id), shown(listOf(old), listOf(copy)))
        assertEquals(listOf(old.id), shown(listOf(old)))
    }

    @Test fun `both go when the copy is deleted, hidden or gets a warning`() = runBlocking {
        val old = clip(at = now - 300, kind = 22, url = same)
        val copy = clip("copy", now - 200, url = same)
        val none = emptyList<String>()
        assertEquals(none, shown(listOf(old), listOf(copy), listOf(deletion(address("copy")))))
        assertEquals(none, shown(listOf(old), listOf(copy), listOf(clip("copy", now - 100, url = same, warned = true))))
        assertEquals("no cooking tag left", none, shown(listOf(old), listOf(clip("copy", now - 100, url = same, t = emptyList(), warned = true))))
        assertEquals("uploaded again", none, shown(listOf(old), listOf(copy), listOf(clip("copy", now - 100, url = "https://v.example/b.mp4", warned = true))))
        // Only the check before showing turns this one up.
        val quiet = clip("copy", now - 200, url = same, t = listOf("holiday"))
        assertEquals(none, shown(listOf(old), listOf(quiet), listOf(deletion(address("copy")))))
        assertEquals(listOf(old.id), shown(listOf(old), listOf(quiet)))

        val theirs = clip(at = now - 300, kind = 22, by = ben, url = same)
        val hidden = MutableStateFlow(HiddenBites.NONE.copy(addresses = setOf("34236:$ana:copy")))
        val f = Feed(mapOf(a to relay(old, theirs), b to relay(copy)), hidden)
        f.more(5)
        assertEquals(listOf(theirs.id), f.ids)
    }

    @Test fun `both go when the copy is dated a year ahead and deleted by its id`() = runBlocking {
        val old = clip(at = now - 300, kind = 22, url = same)
        val far = clip("far", now + 365 * 86_400, url = same)
        assertEquals(emptyList<String>(), shown(listOf(far)))
        assertEquals(emptyList<String>(), shown(listOf(old), listOf(far), listOf(deletion(address("far"), listOf("e", far.id)))))
    }

    @Test fun `someone else's copy, a warning since removed and another clip change nothing`() = runBlocking {
        val old = clip(at = now - 300, kind = 22, url = same)
        val copy = clip("copy", now - 200, url = same)
        assertEquals(listOf(old.id), shown(listOf(old), listOf(clip("copy", now - 100, by = ben, url = same, warned = true))))
        assertEquals(listOf(copy.id), shown(listOf(old), listOf(copy), listOf(deletion(address("copy"), by = ben))))
        val cleared = clip("copy", now - 50, url = same)
        assertEquals(listOf(cleared.id), shown(listOf(old), listOf(clip("copy", now - 100, url = same, warned = true)), listOf(cleared)))
        assertEquals(listOf(old.id), shown(listOf(old), listOf(clip("other", now - 100, warned = true))))
    }

    @Test fun `each relay is paged on its own and the order holds`() = runBlocking {
        val all = (0 until 30).map { clip(at = now - it * 10) }
        val f = feed(
            a to relay(*all.filterIndexed { i, _ -> i % 2 == 1 }.toTypedArray(), cap = 4),
            b to relay(*all.filterIndexed { i, _ -> i % 2 == 0 }.toTypedArray(), cap = 4),
        )
        f.more(3)
        val first = f.ids
        assertTrue("${first.size}", first.size in 3 until 30)
        assertEquals(all.take(first.size).map { it.id }, first)
        f.more(100)
        assertEquals(all.map { it.id }, f.ids)
        assertTrue(f.state.done)
    }

    @Test fun `a relay that fails or never answers doesn't hold the others back`() = runBlocking {
        val clip = clip()
        val f = feed(a to silent, b to relay(clip), c to dead, "wss://d.example" to broken)
        f.more(1)
        assertEquals(listOf(clip.id), f.ids)
        assertFalse("one hasn't answered", f.state.done)
    }

    @Test fun `a slow relay joining in never takes away a clip already showing`() = runBlocking {
        val showing = listOf(clip(at = now - 100), clip(at = now - 200))
        val late = clip(at = now - 10)
        val answer = CompletableDeferred<Unit>()
        val slow = relay(late)
        val f = feed(a to relay(*showing.toTypedArray()), b to BiteRelays { url, filters, timeoutMs ->
            answer.await()
            slow.ask(url, filters, timeoutMs)
        })
        f.more(2)
        val before = showing.map { it.id }
        assertEquals(before, f.ids)
        val all = listOf(late.id) + before
        val seen = CopyOnWriteArrayList<List<String>>()
        val watching = launch(Dispatchers.Default) { f.feed.state.takeWhile { it.ids != all }.collect { seen += it.ids } }
        answer.complete(Unit)
        withTimeout(10_000) { watching.join() }
        assertTrue("$seen", seen.all { it.containsAll(before) })
    }

    @Test fun `no clips and no answer are told apart`() = runBlocking {
        val empty = feed(a to relay(), b to dead)
        empty.more(5)
        assertEquals(BitesState(emptyList(), loading = false, done = true, answered = true), empty.state)
        val none = feed(a to dead, b to broken)
        none.more(5)
        assertEquals(BitesState(emptyList(), loading = false, done = true, answered = false), none.state)
    }

    @Test fun `a hidden list that arrives late takes a clip away, and gives it back when it's cleared`() = runBlocking {
        val bad = clip("bad", now - 10)
        val good = clip("good", now - 20)
        val f = feed(a to relay(bad, good))
        f.more(5)
        assertEquals(listOf(bad.id, good.id), f.ids)
        f.hidden.value = HiddenBites.NONE.copy(ids = setOf(bad.id))
        f.until { it.ids == listOf(good.id) }
        f.hidden.value = HiddenBites.NONE.copy(pubkeys = setOf(ana))
        f.until { it.ids.isEmpty() }
        f.hidden.value = HiddenBites.NONE
        f.until { it.ids == listOf(bad.id, good.id) }
        Unit
    }

    @Test fun `a hidden clip goes while the relays are silent`() = runBlocking {
        val short = clip(at = now - 300, kind = 22, url = same)
        val copy = clip("copy", now - 200, url = same)
        var quiet = false
        val held = relay(short, copy)
        val f = feed(a to BiteRelays { url, filters, timeoutMs ->
            if (quiet) awaitCancellation() else held.ask(url, filters, timeoutMs)
        })
        f.more(5)
        assertEquals(listOf(copy.id), f.ids)
        quiet = true
        f.hidden.value = HiddenBites.NONE.copy(ids = setOf(copy.id))
        f.until { it.bites.isEmpty() }
        Unit
    }

    @Test fun `stopping ends the reading`() = runBlocking {
        val f = feed(a to silent)
        val reading = f.feed.more(5)
        f.until { it.loading }
        f.feed.stop()
        withTimeout(5_000) { reading.join() }
        assertTrue(reading.isCancelled)
    }
}
