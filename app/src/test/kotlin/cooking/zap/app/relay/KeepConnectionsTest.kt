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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Issue #503: the app returns, for example from a signing app, just after something was sent.
 * Made-up relays and accounts; every connection goes to a server in this test.
 */
class KeepConnectionsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val network = MutableStateFlow<ConnectivityStatus>(ConnectivityStatus.Active(1, isMobile = false))
    private val me = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val relays = FakeRelays()
    private val pool = relays.pool
    private val refreshes = CopyOnWriteArrayList<Boolean>()
    private val answers = CopyOnWriteArrayList<PublishResult>()
    private val signed = AtomicInteger()
    private val own = listOf("one.example", "two.example")
    private lateinit var app: RelayLifecycleManager

    @Before fun start() {
        relays.takes = { _, _ -> true }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { pool.publishResults.collect { answers += it } }
        app = RelayLifecycleManager(ContextWrapper(null), pool, scope, network) { refreshes += it }
        pool.appIsActive = true
        pool.setPinnedRelays(own.map(::url).toSet())
        pool.updateRelays(own.map { RelayConfig(url(it)) })
        app.start()
        until("connection") { pool.connectedCount.value == own.size }
        pool.setAuthSigner { relay, challenge ->
            signed.incrementAndGet()
            me.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
    }

    @After fun stop() {
        app.stop()
        scope.cancel()
        pool.disconnectAll()
        relays.close()
    }

    private fun url(host: String) = "wss://$host"
    private fun until(what: String, limitMs: Long = 10_000, done: () -> Boolean) {
        val end = System.currentTimeMillis() + limitMs
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }

    private fun post(text: String) = NostrEvent.createUnsigned(me.pubkeyHex, 1, text, emptyList()).withSignature("0".repeat(128))
    private fun away(ms: Long = 1_000) {
        app.onAppPause()
        app.onAppResume(ms)
    }
    private fun questions(host: String) = relays.requests.filter { it.first == host && it.second.startsWith("still-there-") }.map { it.second }
    private fun connections(host: String) = relays.connections.count { it == host }

    @Test fun `what was sent just before the return still gets its answer, on the same connection`() {
        relays.takes = { _, _ -> Thread.sleep(300); true }
        val post = post("leek soup")
        app.onAppPause()
        pool.sendToWriteRelays(ClientMessage.event(post))
        app.onAppResume(1_000)
        until("answers", 3_000) { answers.count { it.eventId == post.id && it.accepted } == own.size }
        assertEquals(own.size, relays.connections.size)
    }

    @Test fun `each relay is asked one small question, which is closed again, and requests stay open`() {
        pool.sendToRelay(url(own[0]), """["REQ","soups",{"kinds":[1]}]""")
        until("request") { own[0] to "soups" in relays.requests }
        away()
        own.forEach { host -> until("question") { questions(host).any { host to it in relays.closed } } }
        until("refresh") { refreshes.toList() == listOf(false) }
        assertEquals(listOf(1, 1), own.map { questions(it).size })
        assertEquals(1, relays.requests.count { it.second == "soups" })
        assertFalse(own[0] to "soups" in relays.closed)
        assertTrue(relays.asked.filter { "still-there-" in it.second }.all { "\"until\":1" in it.second && "\"limit\":1" in it.second })
        assertEquals(own.size, relays.connections.size)
        assertEquals(emptyList<Any>(), pool.consoleLog.value)
    }

    @Test fun `only a relay that says nothing is connected to again, with its requests`() {
        pool.sendToRelay(url(own[0]), """["REQ","soups",{"kinds":[1]}]""")
        until("request") { own[0] to "soups" in relays.requests }
        Thread.sleep(300) // its answer is in
        relays.modes[own[0]] = Mode.SILENT
        pool.keepWorkingConnections(answerMs = 500)
        until("new connection") { connections(own[0]) == 2 && relays.requests.count { it == own[0] to "soups" } == 2 }
        Thread.sleep(700)
        assertEquals(1, connections(own[1]))
        assertEquals(2, connections(own[0]))
    }

    @Test fun `any other message counts as an answer`() {
        relays.modes[own[0]] = Mode.SILENT
        pool.keepWorkingConnections(answerMs = 500)
        pool.sendToRelay(url(own[0]), ClientMessage.event(post("still here")))
        until("answer") { answers.any { it.relayUrl == url(own[0]) } }
        Thread.sleep(800)
        assertEquals(1, connections(own[0]))
    }

    @Test fun `the question never leads to a login, on an own relay, a room's relay or one that asks the member`() {
        val room = "rooms.example"
        relays.wantsLogin += own[0]
        relays.wantsLogin += room
        pool.ensureGroupRelay(url(room))
        until("room") { pool.isRelayConnected(url(room)) }
        away()
        until("questions") { questions(own[0]).isNotEmpty() && questions(room).isNotEmpty() }
        Thread.sleep(500)
        // Nor when the account's answers are read again meanwhile.
        pool.loadLoginAnswers(me.pubkeyHex, null)
        Thread.sleep(200)
        assertEquals(0, signed.get())
        assertNull(pool.pendingAuthRequest.value)
        assertEquals("login needed counts as working", listOf(1, 1), listOf(connections(own[0]), connections(room)))

        // What the app wants itself does.
        pool.sendToRelay(url(own[0]), """["REQ","private",{"kinds":[4]}]""")
        until("login") { signed.get() == 1 }
        pool.sendToRelay(url(room), """["REQ","grp-soup",{"kinds":[9],"#h":["soup"]}]""")
        until("question to the member") { pool.pendingAuthRequest.value?.relayUrl == url(room) }
    }

    @Test fun `a room's relay is asked what a room is, which needs no login`() {
        val room = "rooms.example"
        relays.keepsRooms += room
        pool.ensureGroupRelay(url(room))
        until("room") { pool.isRelayConnected(url(room)) }
        away()
        until("answer") { questions(room).any { room to it in relays.closed } }
        assertEquals(1, relays.asks(39000, room))
    }

    @Test fun `a login the app needs is asked for, also while our question is open`() {
        relays.wantsLogin += own[0]
        relays.lateMs[own[0]] = 200
        away()
        pool.sendToRelay(url(own[0]), """["REQ","private",{"kinds":[4]}]""")
        until("login") { signed.get() == 1 }
    }

    @Test fun `after two returns in a row, a relay that drops is still tried again`() {
        away()
        until("refresh") { refreshes.size == 1 }
        Thread.sleep(300)
        away()
        until("connection") { pool.isRelayConnected(url(own[0])) }
        val before = connections(own[0])
        relays.dropsAfter = { relays.published.size == 1 }
        pool.sendToRelay(url(own[0]), ClientMessage.event(post("drops")))
        until("new connection") { connections(own[0]) == before + 1 && pool.isRelayConnected(url(own[0])) }
        assertEquals("no second refresh within seconds", 1, refreshes.size)
    }

    @Test fun `a network change just after a short pause still reconnects everything`() {
        away()
        until("refresh") { refreshes.size == 1 }
        network.value = ConnectivityStatus.Active(2, isMobile = true)
        until("new connections") { own.all { connections(it) == 2 } }
        until("full refresh") { refreshes.lastOrNull() == true }
    }

    @Test fun `also when the network was gone for a moment`() {
        away()
        until("refresh") { refreshes.size == 1 }
        network.value = ConnectivityStatus.Off
        Thread.sleep(200)
        network.value = ConnectivityStatus.Active(2, isMobile = true)
        until("new connections") { own.all { connections(it) == 2 } }
    }

    @Test fun `after a long pause everything reconnects, as before`() {
        away(30_000)
        until("new connections") { own.all { connections(it) == 2 } }
        until("full refresh") { refreshes.toList() == listOf(true) }
    }

    @Test fun `a relay that isn't connected is tried at once`() {
        val third = "three.example"
        relays.modes[third] = Mode.DOWN
        pool.updateRelays((own + third).map { RelayConfig(url(it)) })
        Thread.sleep(500) // the first try failed, the next one is seconds away
        relays.modes.remove(third)
        away()
        until("connection", 1_500) { pool.isRelayConnected(url(third)) }
    }

    @Test fun `an event for a temporary relay that was still connecting arrives`() {
        val inbox = "inbox.example"
        relays.connectMs = 500
        app.onAppPause()
        val post = post("for a friend")
        pool.sendToRelayOrEphemeral(url(inbox), ClientMessage.event(post), write = true)
        app.onAppResume(1_000)
        until("event", 5_000) { relays.published.any { (host, event) -> host == inbox && event.id == post.id } }
        assertEquals(1, connections(inbox))
    }

    private val inbox = "inbox.example"
    private fun sendToInbox(event: NostrEvent) =
        pool.sendToRelayOrEphemeral(url(inbox), ClientMessage.event(event), write = true)
    private fun arrived(event: NostrEvent) = relays.published.any { it.second.id == event.id }

    /** As if nobody used the temporary connections for longer than they are kept. */
    private fun longUnused() {
        val field = RelayPool::class.java.getDeclaredField("ephemeralLastUsed").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(pool) as MutableMap<String, Long>).replaceAll { _, at -> at - 6 * 60_000 }
        pool.cleanupEphemeralRelays()
    }

    /** The app is away, and a try to connect to the inbox failed there with [event] waiting. */
    private fun failsWhileAway(event: NostrEvent) {
        relays.modes[inbox] = Mode.DOWN
        relays.connectMs = 300
        sendToInbox(event)
        app.onAppPause()
        Thread.sleep(800)
        assertFalse(pool.isRelayConnected(url(inbox)))
        assertEquals(1, pool.getEphemeralCount())
    }

    @Test fun `a temporary connection is let go as usual once its message is sent`() {
        relays.connectMs = 500
        app.onAppPause()
        val post = post("sent")
        sendToInbox(post)
        app.onAppResume(1_000)
        until("event") { arrived(post) }
        longUnused()
        assertEquals(0, pool.getEphemeralCount())
    }

    @Test fun `and once its message is withdrawn, which then isn't sent`() {
        relays.connectMs = 500
        app.onAppPause()
        val post = post("withdrawn")
        val queued = pool.followQueued(ClientMessage.event(post))
        sendToInbox(post)
        app.onAppResume(1_000)
        assertTrue(queued.withdraw())
        until("connection") { pool.isRelayConnected(url(inbox)) }
        Thread.sleep(300)
        assertFalse(arrived(post))
        longUnused()
        assertEquals(0, pool.getEphemeralCount())
    }

    @Test fun `a return doesn't give a temporary connection more than its 15 seconds`() {
        relays.connectMs = 16_500
        app.onAppPause()
        // An event would be tried again, see SendAgainTest.
        pool.sendToRelayOrEphemeral(url(inbox), """["REQ","soups",{"kinds":[1]}]""")
        val start = System.currentTimeMillis()
        Thread.sleep(4_000)
        app.onAppResume(4_000)
        assertEquals("still connecting", 1, pool.getEphemeralCount())
        until("end", 13_000) { pool.getEphemeralCount() == 0 }
        val took = System.currentTimeMillis() - start
        assertTrue("took $took ms", took in 14_000..17_000)
        Thread.sleep(2_500)
        assertEquals(0, relays.requests.count { it.first == inbox })
    }

    @Test fun `one that was given up while the app was away is let go on return, though a request waits`() {
        relays.modes[inbox] = Mode.DOWN
        relays.connectMs = 300
        pool.sendToRelayOrEphemeral(url(inbox), """["REQ","soups",{"kinds":[1]}]""")
        app.onAppPause()
        Thread.sleep(800)
        assertEquals(1, pool.getEphemeralCount())
        relays.modes.remove(inbox)
        app.onAppResume(1_000)
        assertEquals(0, pool.getEphemeralCount())
        Thread.sleep(500)
        assertEquals(0, connections(inbox))
    }

    @Test fun `with an event waiting it's tried again on return, after a short and a long pause`() {
        for (pausedMs in listOf(1_000L, 31_000L)) {
            val post = post("given up, $pausedMs")
            failsWhileAway(post)
            relays.modes.remove(inbox)
            app.onAppResume(pausedMs)
            until("event") { arrived(post) }
            assertEquals(1, connections(inbox))
            assertEquals(1, relays.published.count { it.second.id == post.id })
            pool.disconnectRelay(url(inbox))
            relays.connections.remove(inbox)
            // The next long return isn't held back as a repeat of this one.
            Thread.sleep(5_100)
        }
    }

    @Test fun `a message sent after that is tried once on return`() {
        failsWhileAway(post("before"))
        val post = post("just approved")
        sendToInbox(post)
        relays.modes.remove(inbox)
        app.onAppResume(1_000)
        until("event") { arrived(post) }
        assertEquals(1, connections(inbox))
    }

    @Test fun `kept temporary connections count toward the limit`() {
        relays.connectMs = 1_500
        app.onAppPause()
        repeat(RelayPool.MAX_EPHEMERAL) {
            pool.sendToRelayOrEphemeral(url("t$it.example"), ClientMessage.event(post("to $it")), write = true)
            if (it == 0) Thread.sleep(20) // the longest unused
        }
        app.onAppResume(1_000)
        assertEquals(RelayPool.MAX_EPHEMERAL, pool.getEphemeralCount())
        pool.connectEphemeralRelay(url("extra.example"))
        assertFalse(url("extra.example") in pool.getEphemeralRelayUrls())
        sendToInbox(post("one more"))
        assertEquals(RelayPool.MAX_EPHEMERAL, pool.getEphemeralCount())
        assertFalse(url("t0.example") in pool.getEphemeralRelayUrls())
    }

    @Test fun `signing out ends kept connections, and the next account never sends what waited`() {
        relays.connectMs = 700
        relays.modes[own[0]] = Mode.SILENT
        app.onAppPause()
        val old = post("of the first account")
        sendToInbox(old)
        app.onAppResume(1_000)
        assertEquals(1, pool.getEphemeralCount())
        // As StartupCoordinator does for signing out and for switching.
        app.stop()
        pool.disconnectAll()
        assertEquals(0, pool.getEphemeralCount())

        val new = post("of the next account")
        sendToInbox(new)
        until("event") { arrived(new) }
        Thread.sleep(6_000) // longer than a relay gets to answer our question
        assertFalse(arrived(old))
        assertEquals("the silent relay isn't connected to again", 1, connections(own[0]))
    }

    @Test fun `signing out right after a return also ends the refresh that was planned`() = refreshEnds(1_000)

    @Test fun `also after a long pause`() = refreshEnds(31_000)

    private fun refreshEnds(pausedMs: Long) {
        app.onAppPause()
        pool.disconnectAll()
        app.onAppResume(pausedMs)
        app.stop()
        Thread.sleep(5_500)
        assertEquals(emptyList<Boolean>(), refreshes.toList())
    }
}
