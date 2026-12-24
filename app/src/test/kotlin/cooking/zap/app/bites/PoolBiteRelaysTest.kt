package cooking.zap.app.bites

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bites on the app's real relay pool, against made-up relays. */
class PoolBiteRelaysTest {
    private val relays = FakeRelays().apply { pages = true }
    private val ana = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 1_000
    private val host = "nos.lol"
    private val url = "wss://$host"
    private val clips = Filter(kinds = listOf(22, 34236), tTags = listOf("foodstr"), limit = 100)

    @After fun down() = relays.close()

    private fun clip(d: String, at: Long, vararg tags: String = arrayOf("foodstr")) = NostrEvent.create(
        ana.privkey, ana.pubkey, 34236, "",
        listOf(listOf("d", d), listOf("imeta", "url https://v.example/$d.mp4", "m video/mp4")) + tags.map { listOf("t", it) }, at,
    )

    private fun deletion(vararg tags: List<String>) = NostrEvent.create(ana.privkey, ana.pubkey, 5, "", tags.toList(), now)

    @Test fun `a forged clip is left out, but counts for paging`() = runBlocking {
        val real = clip("a", now)
        val forged = clip("b", now - 5).copy(content = "changed")
        relays.events += listOf(host to real, host to forged)
        assertEquals(
            BiteRelays.Answer(listOf(real), finished = true, count = 2, oldest = now - 5),
            PoolBiteRelays(relays.pool).ask(url, listOf(clips), 3_000),
        )
    }

    @Test fun `a silent relay hasn't finished`() = runBlocking {
        relays.all = FakeRelays.Mode.SILENT
        assertFalse(PoolBiteRelays(relays.pool).ask(url, listOf(clips), 500).finished)
    }

    @Test fun `a clip read here still arrives in another feed`() = runBlocking {
        val clip = clip("a", now)
        relays.events += host to clip
        assertEquals(1, PoolBiteRelays(relays.pool).ask(url, listOf(clips), 3_000).events.size)
        val arrives = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000) { relays.pool.relayEvents.first { it.subscriptionId == "feed" } }
        }
        assertTrue(relays.pool.askRelay(url, "feed", listOf(clips), skipBadCheck = true))
        assertEquals(clip.id, arrives.await().event.id)
    }

    @Test fun `the feed reads both a deletion by id and one by address`() = runBlocking {
        val stays = clip("stays", now - 1)
        val byId = clip("by-id", now - 2)
        val byAddress = clip("by-address", now - 3)
        val moved = clip("moved", now - 4)
        val untagged = clip("moved", now, "holiday")
        for (event in listOf(stays, byId, byAddress, moved, untagged)) relays.events += host to event
        relays.events += host to deletion(listOf("e", byId.id))
        relays.events += host to deletion(listOf("a", "34236:${stays.pubkey}:by-address"))
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val feed = BitesFeed(scope, PoolBiteRelays(relays.pool), MutableStateFlow(HiddenBites.NONE), listOf(BitesFeed.Source(url, listOf("foodstr"))))
            withTimeout(20_000) { feed.more(10).join() }
            assertEquals(listOf(stays.id), feed.state.value.bites.map { it.event.id })
            assertTrue(feed.state.value.done)
            assertTrue(relays.requests.all { it.second.startsWith(PoolBiteRelays.SUB_PREFIX) })
        } finally {
            scope.cancel()
        }
    }
}
