package cooking.zap.app.repo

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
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
        RelayPool::class.java.getDeclaredField("relayEvents").apply { isAccessible = true }
            .set(relays.pool, SlowToListen(relays.pool.relayEvents))
    }

    @After fun tearDown() = relays.close()

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class SlowToListen(private val events: SharedFlow<RelayEvent>) : SharedFlow<RelayEvent> by events {
        override suspend fun collect(collector: FlowCollector<RelayEvent>): Nothing {
            delay(1_000)
            events.collect(collector)
        }
    }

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
}
