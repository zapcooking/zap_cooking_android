package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.relay.SubscriptionTracker
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.GroupRepository
import cooking.zap.app.repo.LiveStreamRepository
import cooking.zap.app.repo.ProfileRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A relay takes [SubscriptionTracker.SOFT_CAP] requests at a time. One that was closed gives its
 * place back, whichever way it was closed. The app's own screens and relay pool, with relays in this test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RequestPlacesTest {
    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("request-places").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val pool get() = relays.pool
    private val ownWork = OwnWork(this)
    private val one = "one.example.com"
    private val two = "two.example.com"

    @Before fun up() = Dispatchers.setMain(Dispatchers.Default)

    @After fun down() {
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(20_000) { while (!check()) delay(20) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }

    private fun taken(host: String) = pool.subscriptionTracker.getCount("wss://$host")
    private fun request(name: String) = ClientMessage.req(name, Filter(kinds = listOf(1), limit = 1))

    /** Something else the app asks the relay, such as a profile. It only goes out when there is a place. */
    private fun assertStillAnswers(host: String) {
        pool.sendToRelayOrEphemeral("wss://$host", request("something-else"))
        until("another request reaches $host, with ${taken(host)} places taken") { host to "something-else" in relays.requests }
    }

    @Test fun `chat rooms that were left give their places back`() {
        val rooms = ownWork.of(GroupListViewModel(app))
        rooms.init(GroupRepository(app), pool)
        rooms.subscribeToGroup("wss://$one", "stays-open")
        val open = taken(one)
        repeat(6) {
            rooms.subscribeToGroup("wss://$one", "room-$it")
            until("room $it was asked") { one to "grp-msg-room-$it" in relays.requests }
            rooms.unsubscribeFromGroup("wss://$one", "room-$it")
        }
        assertEquals("only the open room", open, taken(one))
        assertStillAnswers(one)
        assertFalse("the open room stays open", relays.closed.any { "stays-open" in it.second })
    }

    @Test fun `live streams that were left give their places back`() {
        val host = Keys.generate().pubkey.toHex()
        val lists = relayListsFor()
        lists.updateFromEvent(NostrEvent.createUnsigned(host, 10002, "", listOf(listOf("r", "wss://$one")), 1))
        repeat(8) {
            val stream = ownWork.of(LiveStreamViewModel(app))
            stream.init(
                host, "show-$it", LiveStreamRepository(), pool, lists, relays.outboxRouter(), SubscriptionManager(pool),
                ContactRepository(app), ProfileRepository(app), listOf("wss://$one"),
            )
            until("zaps of stream $it were counted, with ${taken(one)} places taken") { relays.closed.any { c -> c == one to "live-zap-scan-show-$it" } }
            stream.cleanup(pool)
        }
        assertEquals(0, taken(one))
        assertStillAnswers(one)
    }

    @Test fun `every way to close a request frees its place, only on the relays that were told`() {
        pool.updateRelays(listOf(one, two).map { RelayConfig("wss://$it", read = true, write = true) })
        until("connected") { pool.connectedCount.value == 2 }
        pool.setPinnedRelays(setOf("wss://$one"))
        val close = ClientMessage.close("note")
        val ways = mapOf<String, (String) -> Unit>(
            "sendToAll" to { pool.sendToAll(it) },
            "sendToReadRelays" to { pool.sendToReadRelays(it) },
            "sendToAllRelays" to { pool.sendToAllRelays(it) },
            "sendToWriteRelays" to { pool.sendToWriteRelays(it) },
            "sendToTopRelays" to { pool.sendToTopRelays(it) },
        )
        for ((name, send) in ways) {
            pool.sendToAll(request("note"))
            assertEquals(name, listOf(1, 1), listOf(taken(one), taken(two)))
            send(close)
            assertEquals(name, listOf(0, 0), listOf(taken(one), taken(two)))
        }
        for (send in listOf<(String) -> Unit>({ pool.sendToRelay("wss://$one", it) }, { pool.sendToRelayOrEphemeral("wss://$one", it) })) {
            pool.sendToAll(request("note"))
            send(close)
            assertEquals("the other relay still has it", listOf(0, 1), listOf(taken(one), taken(two)))
            pool.sendToAll(close)
        }
    }

    @Test fun `the same name asked again has its own place`() {
        pool.sendToRelayOrEphemeral("wss://$one", request("first"))
        until("connected") { one to "first" in relays.requests }
        pool.sendToRelayOrEphemeral("wss://$one", request("note"))
        pool.sendToRelayOrEphemeral("wss://$one", ClientMessage.close("note"))
        pool.sendToRelayOrEphemeral("wss://$one", request("note"))
        assertEquals("with the first", 2, taken(one))
        until("asked twice") { relays.requests.count { it == one to "note" } == 2 }
        assertEquals("closed once, before that", listOf(one to "note"), relays.closed.toList())
    }

    @Test fun `a closed request isn't asked again when the relay connects again`() {
        relays.connectMs = 500
        for (host in listOf(one, two)) {
            val send: (String) -> Unit = if (host == one) { { pool.sendToAll(it) } } else { { pool.sendToDmRelays(it) } }
            if (host == one) pool.updateRelays(listOf(RelayConfig("wss://$one", read = true, write = true)))
            else pool.updateDmRelays(listOf("wss://$two"))
            // Asked before it connects: once because it waited, and once with everything that is open.
            send(request("early"))
            until("$host has had what is open") { relays.requests.count { it == host to "early" } == 2 }
            send(request("closed"))
            send(request("open"))
            until("$host was asked") { host to "open" in relays.requests }
            send(ClientMessage.close("closed"))
            until("closed on $host") { host to "closed" in relays.closed }
            val drops = AtomicBoolean(true)
            relays.dropsAfter = { drops.getAndSet(false) }
            val me = Keys.generate()
            send(ClientMessage.event(NostrEvent.create(me.privkey, me.pubkey, 1, "", emptyList(), 1)))
            until("the open one is asked again on $host") { relays.requests.count { it == host to "open" } > 1 }
            send(request("after"))
            until("$host has had the rest") { host to "after" in relays.requests }
            assertEquals(host, 1, relays.requests.count { it == host to "closed" })
        }
    }

    @Test fun `closing doesn't connect to a relay`() {
        assertFalse(pool.sendToRelayOrEphemeral("wss://$two", ClientMessage.close("note")))
        pool.sendToRelayOrEphemeral("wss://$one", request("note"))
        until("one answers") { one to "note" in relays.requests }
        assertEquals(listOf(one), relays.connections.toList())
    }
}
