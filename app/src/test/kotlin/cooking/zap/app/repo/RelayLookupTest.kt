package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayEvent
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.relayListsFor
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Where to send something private: no answer is missed, however fast the relays are. The real
 * pool, with relays in this test that answer at once, and a phone that is slow to start listening.
 */
class RelayLookupTest {
    private val relays = FakeRelays()
    private val other = Keys.generate()
    private val pubkey = other.pubkey.toHex()
    private val inbox = "wss://inbox.example.com"

    @Before fun setUp() {
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        runBlocking { withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } } }
        relays.pool.slowToListen()
    }

    @After fun tearDown() = relays.close()

    private fun theyPublished(kind: Int, vararg tag: String, at: Long = 1_700_000_000) {
        relays.events += "*" to NostrEvent.create(other.privkey, other.pubkey, kind, "", listOf(tag.toList()), at)
    }

    @Test fun `message relays are found when relays answer at once`() = runBlocking {
        theyPublished(Nip51.KIND_DM_RELAYS, "relay", inbox)
        val messages = DmRepository(pubkeyHex = "a".repeat(64))
        assertEquals(listOf(inbox), DmRelayLookup.fetch(pubkey, relays.pool, messages))
        assertEquals("kept for next time", listOf(inbox), messages.getCachedDmRelays(pubkey))
    }

    @Test fun `a relay list is found when relays answer at once`() = runBlocking {
        theyPublished(10002, "r", inbox)
        val lists = relayListsFor()
        PeerRelayListLookup.fetch(pubkey, relays.pool, lists)
        assertEquals(listOf(inbox), lists.getReadRelays(pubkey))
    }

    @Test fun `the newest answer counts, and the request is closed`() = runBlocking {
        theyPublished(Nip51.KIND_DM_RELAYS, "relay", "wss://old.example.com", at = 1_600_000_000)
        relays.events[0] = "nos.lol" to relays.events[0].second
        theyPublished(Nip51.KIND_DM_RELAYS, "relay", inbox)
        relays.events[1] = "relay.primal.net" to relays.events[1].second
        assertEquals(listOf(inbox), DmRelayLookup.fetch(pubkey, relays.pool, DmRepository(pubkeyHex = "a".repeat(64))))
        withTimeout(5_000) { while (relays.closed.none { it.second == "dm_relay_${pubkey.take(8)}" }) delay(20) }
    }

    @Test fun `no list and no answer are two things`() = runBlocking {
        val messages = DmRepository(pubkeyHex = "a".repeat(64))
        assertEquals(emptyList<String>(), DmRelayLookup.fetch(pubkey, relays.pool, messages))
        assertEquals(true, PeerRelayListLookup.fetch(pubkey, relays.pool, relayListsFor()))
        for (mode in listOf(FakeRelays.Mode.SILENT, FakeRelays.Mode.REFUSES)) {
            relays.all = mode
            assertEquals("$mode", null, DmRelayLookup.fetch(pubkey, relays.pool, messages))
            assertEquals("$mode", false, PeerRelayListLookup.fetch(pubkey, relays.pool, relayListsFor()))
        }
        relays.all = FakeRelays.Mode.ANSWERS
        relays.silentKind = Nip51.KIND_DM_RELAYS
        val before = relays.asks(Nip51.KIND_DM_RELAYS)
        val lookup = async { DmRelayLookup.fetch(pubkey, relays.pool, messages) }
        withTimeout(5_000) { while (relays.asks(Nip51.KIND_DM_RELAYS) < before + 3) delay(20) }
        relays.pool.sendToAll(ClientMessage.req("something-else", Filter(kinds = listOf(1))))
        assertEquals("the answer to something else isn't one", null, lookup.await())
        relays.silentKind = null
        // One relay is enough.
        relays.all = FakeRelays.Mode.SILENT
        relays.modes["nos.lol"] = FakeRelays.Mode.ANSWERS
        assertEquals(emptyList<String>(), DmRelayLookup.fetch(pubkey, relays.pool, messages))
    }

    @Test fun `an answer isn't missed while many other requests end`() = runBlocking {
        // Someone who listens doesn't keep up at all.
        val slow = launch(Dispatchers.Default) { relays.pool.eoseSignals.collect { awaitCancellation() } }
        delay(100)
        repeat(15) { n -> relays.pool.sendToAll(ClientMessage.req("else-$n", Filter(kinds = listOf(1)))) }
        repeat(3) { n ->
            val person = Keys.generate().pubkey.toHex()
            val lookups = List(10) { async { DmRelayLookup.fetch(Keys.generate().pubkey.toHex(), relays.pool, DmRepository(pubkeyHex = "a".repeat(64))) } }
            assertEquals("round $n", emptyList<String>(), DmRelayLookup.fetch(person, relays.pool, DmRepository(pubkeyHex = "a".repeat(64))))
            assertEquals("round $n", List(10) { emptyList<String>() }, lookups.awaitAll())
        }
        slow.cancel()
    }

    private fun openRequests() = RelayConfig.DEFAULTS.map { relays.pool.subscriptionTracker.getCount(it.url) }

    /** A relay takes 20 open requests. */
    @Test fun `after many lookups everyone is still found, and other requests still go out`() = runBlocking {
        val people = List(24) { Keys.generate() }
        for (who in people) {
            relays.events += "*" to NostrEvent.create(who.privkey, who.pubkey, Nip51.KIND_DM_RELAYS, "", listOf(listOf("relay", inbox)), 1_700_000_000)
        }
        val messages = DmRepository(pubkeyHex = "a".repeat(64))
        val found = people.chunked(12).flatMap { some ->
            some.map { async { DmRelayLookup.fetch(it.pubkey.toHex(), relays.pool, messages) } }.awaitAll()
        }
        assertEquals(people.map { listOf(inbox) }, found)
        assertEquals(listOf(0, 0, 0), openRequests())
        relays.pool.sendToAll(ClientMessage.req("something-else", Filter(kinds = listOf(1))))
        withTimeout(5_000) { while (relays.requests.count { it.second == "something-else" } < 3) delay(20) }
    }

    @Test fun `a lookup that is stopped is closed too`() = runBlocking {
        val lookup = launch { DmRelayLookup.fetch(pubkey, relays.pool, DmRepository(pubkeyHex = "a".repeat(64))) }
        withTimeout(5_000) { while (relays.asks(Nip51.KIND_DM_RELAYS) < 3) delay(20) }
        lookup.cancelAndJoin()
        assertEquals(listOf(0, 0, 0), openRequests())
    }

    @Test fun `a relay that wasn't asked hears nothing of a lookup`() = runBlocking {
        relays.pool.sendToRelayOrEphemeral("wss://other.example.com", ClientMessage.req("something-else", Filter(kinds = listOf(1))))
        withTimeout(5_000) { while (relays.requests.none { it.first == "other.example.com" }) delay(20) }
        DmRelayLookup.fetch(pubkey, relays.pool, DmRepository(pubkeyHex = "a".repeat(64)))
        withTimeout(5_000) { while (relays.closed.none { it.second.startsWith("dm_relay_") }) delay(20) }
        delay(300)
        assertEquals(emptyList<String>(), relays.closed.filter { it.first == "other.example.com" }.map { it.second })
    }

    /** A group looks everyone up again for each message. */
    @Test fun `a list the app has seen before is found again`() = runBlocking {
        theyPublished(Nip51.KIND_DM_RELAYS, "relay", inbox)
        theyPublished(10002, "r", "wss://home.example.com")
        repeat(2) {
            assertEquals("message relays, time ${it + 1}", listOf(inbox), DmRelayLookup.fetch(pubkey, relays.pool, DmRepository(pubkeyHex = "a".repeat(64))))
            val lists = relayListsFor()
            PeerRelayListLookup.fetch(pubkey, relays.pool, lists)
            assertEquals("relay list, time ${it + 1}", listOf("wss://home.example.com"), lists.getReadRelays(pubkey))
        }
    }
}

/** From now on, whoever listens to the pool's answers starts a second late. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal fun RelayPool.slowToListen() {
    val events = relayEvents
    val late = object : SharedFlow<RelayEvent> by events {
        override suspend fun collect(collector: FlowCollector<RelayEvent>): Nothing {
            delay(1_000)
            events.collect(collector)
        }
    }
    RelayPool::class.java.getDeclaredField("relayEvents").apply { isAccessible = true }.set(this, late)
}
