package cooking.zap.app.relay

import android.content.ContextWrapper
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays.Mode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Issue #503: a connection is lost before the relay answered, and what was sent on it with it.
 * Made-up relays and accounts; every connection goes to a server in this test.
 */
class SendAgainTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val network = MutableStateFlow<ConnectivityStatus>(ConnectivityStatus.Active(1, isMobile = false))
    private val me = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val relays = FakeRelays()
    private val pool = relays.pool
    private val answers = CopyOnWriteArrayList<PublishResult>()
    private val one = "one.example"
    private val two = "two.example"
    private val inbox = "inbox.example"
    private lateinit var app: RelayLifecycleManager

    @Before fun start() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { pool.publishResults.collect { answers += it } }
        app = RelayLifecycleManager(ContextWrapper(null), pool, scope, network) {}
        pool.appIsActive = true
        use(one, two)
        app.start()
        until("connection") { pool.connectedCount.value == 2 }
    }

    @After fun stop() {
        app.stop()
        scope.cancel()
        pool.disconnectAll()
        relays.close()
    }

    private fun url(host: String) = "wss://$host"
    private fun use(vararg hosts: String, readOnly: Set<String> = emptySet()) {
        pool.setPinnedRelays(hosts.map(::url).toSet())
        pool.updateRelays(hosts.map { RelayConfig(url(it), write = it !in readOnly) })
    }
    private fun until(what: String, limitMs: Long = 10_000, done: () -> Boolean) {
        val end = System.currentTimeMillis() + limitMs
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }
    private fun event(text: String, kind: Int = 1, at: Long = 100, vararg tags: List<String>) =
        NostrEvent.createUnsigned(me.pubkeyHex, kind, text, tags.toList(), at).withSignature("0".repeat(128))
    private fun post(host: String, event: NostrEvent) = pool.sendToRelay(url(host), ClientMessage.event(event))
    private fun arrivals(host: String) = relays.published.filter { it.first == host }.map { it.second.content }
    private fun reconnects(host: String, by: () -> Unit) {
        val before = relays.connections.count { it == host }
        by()
        until("new connection to $host") { relays.connections.count { it == host } > before && pool.isRelayConnected(url(host)) }
    }
    private fun longPause() {
        app.onAppPause()
        app.onAppResume(31_000)
    }

    @Test fun `after a long pause, what had no answer is sent again, first and in order`() {
        listOf("soup", "stew").forEach { post(one, event(it)) }
        until("both") { arrivals(one).size == 2 }
        relays.takes = { _, _ -> true }
        app.onAppPause()
        reconnects(one) {
            app.onAppResume(31_000)
        }
        post(one, event("bread"))
        until("all") { arrivals(one).size == 5 }
        assertEquals(listOf("soup", "stew", "soup", "stew", "bread"), arrivals(one))
        until("answers") { answers.count { it.accepted } == 3 }
    }

    @Test fun `also when the relay itself drops the connection`() {
        relays.takes = { _, _ -> true }
        relays.dropsAfter = { arrivals(one).size == 1 }
        post(one, event("soup"))
        until("answer") { answers.any { it.accepted } }
        assertEquals(listOf("soup", "soup"), arrivals(one))
        assertEquals("and no other relay gets it", emptyList<String>(), arrivals(two))
    }

    @Test fun `not after a yes or a no`() {
        relays.takes = { _, event -> event.content == "yes" }
        listOf("yes", "no").forEach { post(one, event(it)) }
        until("answers") { answers.size == 2 }
        reconnects(one, ::longPause)
        Thread.sleep(500)
        assertEquals(listOf("yes", "no"), arrivals(one))
    }

    @Test fun `not to a relay that was taken out, blocked or made read-only`() {
        for (change in listOf<() -> Unit>(
            { use(two); use(one, two) },
            { pool.updateBlockedUrls(listOf(url(one))); pool.updateBlockedUrls(emptyList()); use(one, two) },
            { use(one, two, readOnly = setOf(one)) },
        )) {
            relays.published.clear()
            until("connection") { pool.isRelayConnected(url(one)) }
            post(one, event("soup"))
            until("event") { arrivals(one).size == 1 }
            change()
            until("connection") { pool.isRelayConnected(url(one)) }
            reconnects(one) { pool.forceReconnectAll() }
            Thread.sleep(300)
            assertEquals(listOf("soup"), arrivals(one))
        }
    }

    @Test fun `not to a room's relay that was blocked`() {
        val room = "room.example"
        pool.ensureGroupRelay(url(room))
        until("connection") { pool.isRelayConnected(url(room)) }
        post(room, event("soup"))
        until("event") { arrivals(room).size == 1 }
        pool.updateBlockedUrls(listOf(url(room)))
        reconnects(room, ::longPause)
        Thread.sleep(300)
        assertEquals(listOf("soup"), arrivals(room))
    }

    @Test fun `not when the member deleted or replaced it since, also through another relay`() {
        val post = event("soup")
        val list = event("old list", kind = 10_003)
        post(one, post)
        post(one, list)
        until("both") { arrivals(one).size == 2 }
        post(two, event("", kind = 5, at = 101, tags = arrayOf(listOf("e", post.id))))
        post(two, event("new list", kind = 10_003, at = 101))
        until("both") { arrivals(two).size == 2 }
        reconnects(one, ::longPause)
        until("the newer ones") { arrivals(two).size == 4 }
        Thread.sleep(300)
        assertEquals(listOf("soup", "old list"), arrivals(one))
        assertEquals(listOf("", "new list", "", "new list"), arrivals(two))
    }

    @Test fun `not by the next account`() {
        post(one, event("soup"))
        until("event") { arrivals(one).size == 1 }
        app.stop()
        pool.disconnectAll()
        reconnects(one) { use(one, two) }
        post(one, event("of the next account"))
        until("event") { arrivals(one).size == 2 }
        assertEquals(listOf("soup", "of the next account"), arrivals(one))
    }

    @Test fun `not once the member heard that it wasn't sent`() {
        relays.modes[inbox] = Mode.DOWN
        relays.connectMs = 500
        val message = ClientMessage.event(event("withdrawn"))
        val queued = pool.followQueued(message)
        pool.sendToRelayOrEphemeral(url(inbox), message, write = true)
        assertTrue(queued.withdraw())
        until("failure") { pool.getEphemeralCount() == 0 }
        assertEquals(emptyList<String>(), arrivals(inbox))
    }

    @Test fun `a temporary relay that was down gets a waiting event when it's back, and is let go like any other`() {
        relays.modes[inbox] = Mode.DOWN
        relays.takes = { _, _ -> true }
        pool.sendToRelayOrEphemeral(url(inbox), ClientMessage.event(event("for a friend")), write = true)
        Thread.sleep(1_000)
        assertEquals(1, pool.getEphemeralCount())
        relays.modes.remove(inbox)
        until("event") { arrivals(inbox) == listOf("for a friend") }
        until("answer") { answers.any { it.accepted } }
        app.onAppPause()
        app.onAppResume(31_000)
        until("end") { pool.getEphemeralCount() == 0 }
    }

    @Test fun `also when it fails before anything else could happen`() {
        relays.modes[inbox] = Mode.DOWN
        relays.takes = { _, _ -> true }
        // Sending takes a while: another relay is just being written to.
        val writing = Relay::class.java.getDeclaredField("sendLock").apply { isAccessible = true }.get(relay(one))
        val started = java.util.concurrent.CountDownLatch(1)
        kotlin.concurrent.thread { synchronized(writing) { started.countDown(); Thread.sleep(800) } }
        started.await()
        pool.sendToRelayOrEphemeral(url(inbox), ClientMessage.event(event("for a friend")), write = true)
        Thread.sleep(500)
        assertEquals(1, pool.getEphemeralCount())
        relays.modes.remove(inbox)
        until("event") { arrivals(inbox) == listOf("for a friend") }
    }

    @Test fun `one that sent the connection away isn't tried again`() {
        relays.modes[inbox] = Mode.DOWN
        relays.downCode = 403
        relays.connectMs = 500
        pool.sendToRelayOrEphemeral(url(inbox), ClientMessage.event(event("for a friend")), write = true)
        val left = relay(inbox)
        until("end") { pool.getEphemeralCount() == 0 }
        relays.modes.remove(inbox)
        // The try it may have planned already. Here it doesn't wait until the relay may be tried again.
        Thread.sleep(200)
        left.cooldownUntil = 0
        left.connect()
        Thread.sleep(2_000)
        assertEquals(emptyList<String>(), arrivals(inbox))
        assertFalse("nor a connection nobody holds", inbox in relays.connections)
    }

    @Test fun `one that waits longer than two minutes is still dropped when the member deleted it`() {
        relays.modes[one] = Mode.DOWN
        val before = relays.connections.count { it == one }
        pool.reconnectAll()
        until("end") { !pool.isRelayConnected(url(one)) }
        val post = event("soup")
        post(one, post)
        relay(one).unanswered!!.clear() // What two minutes do.
        post(two, event("", kind = 5, at = 101, tags = arrayOf(listOf("e", post.id))))
        relays.modes.remove(one)
        until("connection") { relays.connections.count { it == one } > before && pool.isRelayConnected(url(one)) }
        Thread.sleep(300)
        assertEquals(emptyList<String>(), arrivals(one))
    }

    @Suppress("UNCHECKED_CAST")
    private fun relay(host: String) = (RelayPool::class.java.getDeclaredField("relayIndex")
        .apply { isAccessible = true }.get(pool) as Map<String, Relay>).getValue(url(host))

    @Test fun `a temporary relay that holds an event counts toward the limit, and goes last`() {
        pool.sendToRelayOrEphemeral(url(inbox), ClientMessage.event(event("for a friend")), write = true)
        until("event") { arrivals(inbox).size == 1 }
        Thread.sleep(20)
        repeat(RelayPool.MAX_EPHEMERAL) {
            pool.sendToRelayOrEphemeral(url("t$it.example"), """["REQ","soups",{"kinds":[1]}]""")
            if (it == 0) Thread.sleep(20)
        }
        assertEquals(RelayPool.MAX_EPHEMERAL, pool.getEphemeralCount())
        assertTrue(url(inbox) in pool.getEphemeralRelayUrls())
        assertFalse(url("t0.example") in pool.getEphemeralRelayUrls())
    }

    @Test fun `refused before the login on the new connection, it's sent again after it`() {
        relays.asksOnWrite += one
        relays.takes = { _, event -> if (event.content == "first") true else null }
        pool.setAuthSigner { relay, challenge ->
            me.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        post(one, event("first"))
        until("login") { pool.isLoginAccepted(url(one)) }
        val soup = event("soup")
        post(one, soup)
        until("event") { arrivals(one) == listOf("soup") }
        relays.takes = { _, _ -> true }
        reconnects(one, ::longPause)
        until("answer") { answers.any { it.accepted && it.eventId == soup.id } }
        assertEquals(listOf("soup", "soup"), arrivals(one))
        assertEquals(2, relays.logins.size)
        val refusals = answers.filter { !it.accepted }
        assertEquals("only the second one is sent again", listOf(false, true), refusals.map { it.sentAgain })
    }
}
