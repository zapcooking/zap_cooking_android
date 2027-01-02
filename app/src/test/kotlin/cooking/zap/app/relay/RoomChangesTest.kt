package cooking.zap.app.relay

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip29
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.FakeRelays.Mode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Sending a change to a room, and what the app makes of the relay's answer. Made-up rooms and accounts. */
class RoomChangesTest {
    private val host = "rooms.example.com"
    private val url = "wss://$host"
    private val room = "soup"
    private val keys = Keys.generate()
    private val signer = LocalSigner(keys.privkey, keys.pubkey)
    private val relayKeys = Keys.generate()
    private lateinit var relays: FakeRelays
    private val pool get() = relays.pool
    private lateinit var changes: RoomChanges

    @Before fun start() {
        relays = FakeRelays()
        relays.keepsRooms += host
        relays.takes = { _, _ -> true }
        pool.autoApproveRelayAuth(url)
        pool.setAuthSigner { relay, challenge ->
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        changes = RoomChanges(pool, askMs = 1_000, loginMs = 1_000, answerMs = 1_000)
    }

    @After fun stop() {
        pool.disconnectAll()
        relays.close()
    }

    private suspend fun remove(who: String = "bob") = changes.send(url, room, signer, 9001, listOf(listOf("p", who)))

    private fun record(kind: Int, vararg tags: List<String>, at: Long = 100, about: String = room) = NostrEvent.create(
        relayKeys.privkey, relayKeys.pubkey, kind, "", listOf(listOf("d", about)) + tags, at,
    )

    private fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
        }
    }

    @Test fun `the login comes before the change`() = runBlocking {
        assertEquals(RoomAnswer.Accepted, remove())
        assertEquals(emptyList<Any>(), relays.refused)
        val sent = relays.published.single().second
        assertEquals(9001, sent.kind)
        assertEquals(listOf(listOf("h", room), listOf("p", "bob")), sent.tags)
        assertEquals(1, relays.logins.size)
    }

    @Test fun `also in a public room, whose messages anyone may read`() = runBlocking {
        relays.publicRooms += room
        assertEquals(RoomAnswer.Accepted, remove())
        assertEquals(emptyList<Any>(), relays.refused)
    }

    @Test fun `also on a new connection, after the old one was closed`() = runBlocking {
        val closing = listOf<() -> Unit>(
            { pool.removeGroupRelay(url) }, { pool.disconnectAll() }, { pool.reconnectAll() }, { pool.forceReconnectAll() },
        )
        assertEquals(RoomAnswer.Accepted, remove())
        for ((n, close) in closing.withIndex()) {
            assertTrue(pool.isAuthenticated(url))
            assertTrue(pool.isLoginAccepted(url))
            close()
            assertFalse("closed $n", pool.isLoginAccepted(url))
            assertFalse("closed $n", pool.isAuthenticated(url))
            assertEquals(RoomAnswer.Accepted, remove())
            assertEquals(emptyList<Any>(), relays.refused)
            assertEquals(n + 2, relays.logins.size)
        }
    }

    @Test fun `a second change uses the same login`() = runBlocking {
        remove("bob")
        remove("eve")
        assertEquals(1, relays.logins.size)
        assertEquals(2, relays.published.size)
        assertEquals(1, relays.connections.size)
    }

    @Test fun `two changes at once ask for one login`() = runBlocking {
        val signing = java.util.concurrent.atomic.AtomicInteger()
        pool.setAuthSigner { relay, challenge ->
            signing.incrementAndGet()
            delay(300)
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        val answers = listOf("bob", "eve").map { async(Dispatchers.Default) { remove(it) } }.awaitAll()
        assertEquals(listOf(RoomAnswer.Accepted, RoomAnswer.Accepted), answers)
        assertEquals(1, signing.get())
    }

    /** The app comes back from the signing app after a long pause, just before each of the first [times] logins is signed. */
    private fun reconnectsWhileSigning(
        times: Int, reconnect: () -> Unit = { pool.forceReconnectAll() },
    ): java.util.concurrent.atomic.AtomicInteger {
        val signing = java.util.concurrent.atomic.AtomicInteger()
        pool.setAuthSigner { relay, challenge ->
            if (signing.incrementAndGet() <= times) {
                reconnect()
                until("connection") { pool.isRelayConnected(url) }
            }
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        return signing
    }

    @Test fun `when the connection is replaced during the login, it's asked once more on the new one`() = runBlocking {
        val signing = reconnectsWhileSigning(times = 1)
        assertEquals(RoomAnswer.Accepted, remove())
        assertEquals(2, signing.get())
        assertEquals("the login for the old connection isn't sent on the new one", 1, relays.logins.size)
    }

    @Test fun `and no more than once, whatever goes wrong`() = runBlocking {
        val signing = reconnectsWhileSigning(times = 5)
        assertEquals(RoomAnswer.NotSent, remove())
        assertEquals(2, signing.get())
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
    }

    /** The first [times] connections are replaced after the relay asked for a login, before it refuses the question. */
    private fun losesTheRefusal(times: Int) {
        val refusals = java.util.concurrent.atomic.AtomicInteger()
        relays.beforeRefusal = {
            val refusal = refusals.incrementAndGet()
            if (refusal <= times) until("new connection") { relays.connections.size > refusal }
        }
    }

    @Test fun `also when the answer to our question is lost with the connection`() = runBlocking {
        val signing = reconnectsWhileSigning(times = 1)
        losesTheRefusal(times = 1)
        assertEquals(RoomAnswer.Accepted, remove())
        assertEquals(2, signing.get())
        assertEquals("not sent without a login", emptyList<Any>(), relays.refused)
    }

    @Test fun `and no more than once when that happens every time`() = runBlocking {
        val signing = reconnectsWhileSigning(times = 5)
        losesTheRefusal(times = 5)
        assertEquals(RoomAnswer.NotSent, remove())
        assertEquals(2, signing.get())
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
    }

    /** Signs, but the connection is replaced meanwhile. */
    private fun slowSigner() = object : NostrSigner by signer {
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
            pool.forceReconnectAll()
            until("connection") { pool.isRelayConnected(url) }
            return signer.signEvent(kind, content, tags, createdAt)
        }
    }

    /** Asks for a login before a request, and also when something is published. */
    private fun asksForEverything() {
        relays.keepsRooms -= host
        relays.wantsLogin += host
        relays.asksOnWrite += host
    }

    @Test fun `when the connection is replaced while the change is signed, the login comes first again`() = runBlocking {
        asksForEverything()
        val signing = reconnectsWhileSigning(times = 0)
        assertEquals(RoomAnswer.Accepted, changes.send(url, room, slowSigner(), 9001))
        assertEquals(2, signing.get())
        assertEquals(emptyList<Any>(), relays.refused)
    }

    /** Signs, and the connection is replaced just before the change goes out, each of the first [times]. */
    private fun replacedBeforeSending(times: Int) = object : NostrSigner by signer {
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent =
            signer.signEvent(kind, content, tags, createdAt).also { replaceBefore(it, times) }
    }

    private fun replaceBefore(event: NostrEvent, times: Int) {
        if (times == 0) return
        relays.beforeGiven(host, event.id) {
            val first = pool.connectionTo(url)
            pool.forceReconnectAll()
            until("new connection") { pool.connectionTo(url).let { it != null && it !== first } }
            replaceBefore(event, times - 1)
        }
    }

    @Test fun `the same when it's replaced just before the change is sent`() = runBlocking {
        assertEquals(RoomAnswer.Accepted, changes.send(url, room, replacedBeforeSending(1), 9001))
        assertEquals(2, relays.logins.size)
        assertEquals("not sent without a login", emptyList<Any>(), relays.refused)
        assertEquals(1, relays.published.size)
    }

    @Test fun `and when that happens every time, it isn't sent`() = runBlocking {
        assertEquals(RoomAnswer.NotSent, changes.send(url, room, replacedBeforeSending(9), 9001))
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
    }

    @Test fun `nor on another connection than the one with the login it was refused for`() = runBlocking {
        relays.keepsRooms -= host
        relays.asksOnWrite += host
        val refusedFirst = object : NostrSigner by signer {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent =
                signer.signEvent(kind, content, tags, createdAt).also { relays.beforeGiven(host, it.id) { replaceBefore(it, 1) } }
        }
        assertEquals(RoomAnswer.NotSent, changes.send(url, room, refusedFirst, 9001))
        assertEquals(2, relays.connections.size)
        assertEquals("only the first time", 1, relays.refused.size)
        assertEquals(emptyList<Any>(), relays.published)
    }

    @Test fun `but not a third time`() = runBlocking {
        asksForEverything()
        val signing = reconnectsWhileSigning(times = 1)
        assertEquals(RoomAnswer.NotSent, changes.send(url, room, slowSigner(), 9001))
        delay(500)
        assertEquals(2, signing.get())
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
    }

    @Test fun `nor when the login is accepted before the answer to our question is there`() = runBlocking {
        asksForEverything()
        relays.refusesAfterLogin = true
        val signing = reconnectsWhileSigning(times = 1)
        assertEquals(RoomAnswer.NotSent, changes.send(url, room, slowSigner(), 9001))
        delay(500)
        assertEquals(2, signing.get())
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
    }

    @Test fun `with no login left, the record is still read on the connection that is logged in`() = runBlocking {
        val held = record(Nip29.KIND_GROUP_METADATA)
        relays.events += host to held
        val signing = reconnectsWhileSigning(times = 1)
        val logins = RoomChanges.Logins()
        relays.takes = { _, _ -> null }
        assertEquals(RoomAnswer.Unanswered, changes.send(url, room, signer, 9001, logins = logins))
        assertEquals(held.id, changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex, logins)?.event?.id)
        assertEquals(2, signing.get())
    }

    @Test fun `asking for the relay's record asks for one login, whatever goes wrong`() = runBlocking {
        relays.keepsRooms -= host
        relays.wantsLogin += host
        val signing = reconnectsWhileSigning(times = 5)
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
        delay(500)
        assertEquals(1, signing.get())
    }

    /** Then the pool asks everything again that is still open, unlike after a long pause. */
    @Test fun `nor does the next connection when the network comes back`() = runBlocking {
        relays.keepsRooms -= host
        relays.wantsLogin += host
        losesTheRefusal(times = 1)
        val signing = reconnectsWhileSigning(times = 1) { pool.reconnectAll() }
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
        delay(500)
        assertEquals(2, relays.connections.size)
        assertEquals(1, signing.get())
        assertEquals("asked once", 1, relays.requests.size)
    }

    /** The first [times] connections are replaced while the relay is asked for its record. */
    private fun losesTheRecord(times: Int, reconnect: () -> Unit) {
        val lost = java.util.concurrent.atomic.AtomicInteger()
        relays.sendsFirst = {
            val isRecord = "[${Nip29.KIND_GROUP_METADATA}]" in relays.asked.last().second
            if (isRecord && lost.incrementAndGet() <= times) {
                val before = relays.connections.size
                reconnect()
                until("new connection") { relays.connections.size > before }
            }
            emptyList()
        }
    }

    @Test fun `the relay's record is asked for again when the connection is replaced meanwhile`() = runBlocking {
        val held = record(Nip29.KIND_GROUP_METADATA)
        relays.events += host to held
        for ((n, reconnect) in listOf({ pool.reconnectAll(); Unit }, { pool.forceReconnectAll() }).withIndex()) {
            pool.disconnectAll()
            relays.logins.clear()
            losesTheRecord(times = 1, reconnect)
            val logins = RoomChanges.Logins(2)
            assertEquals("$n", held.id, changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex, logins)?.event?.id)
            assertEquals("$n: one login for each connection", 2, relays.logins.size)
        }
    }

    @Test fun `but not with no login left`() = runBlocking {
        relays.events += host to record(Nip29.KIND_GROUP_METADATA)
        losesTheRecord(times = 1) { pool.reconnectAll() }
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
        delay(500)
        assertEquals(1, relays.logins.size)
        assertEquals(1, relays.asks(Nip29.KIND_GROUP_METADATA, host))
    }

    @Test fun `then it doesn't wait for the next connection either`() = runBlocking {
        relays.events += host to record(Nip29.KIND_GROUP_METADATA)
        relays.sendsFirst = {
            relays.modes[host] = Mode.DOWN
            pool.forceReconnectAll()
            Thread.sleep(300) // The app sees that the connection is gone before this answers.
            emptyList()
        }
        val start = System.currentTimeMillis()
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
        val took = System.currentTimeMillis() - start
        assertEquals(1, relays.asks(Nip29.KIND_GROUP_METADATA, host))
        assertTrue("took $took ms", took < 5_000)
    }

    @Test fun `nor over and over when the connection is lost every time`() = runBlocking {
        relays.keepsRooms -= host
        relays.events += host to record(Nip29.KIND_GROUP_METADATA)
        losesTheRecord(times = 20) { pool.reconnectAll() }
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex, RoomChanges.Logins(9)))
        assertEquals(3, relays.asks(Nip29.KIND_GROUP_METADATA, host))
    }

    @Test fun `the record is also asked for when the connection is replaced just before that`() = runBlocking {
        changes = RoomChanges(pool, askMs = 8_000, loginMs = 1_000, answerMs = 1_000)
        relays.keepsRooms -= host
        val held = record(Nip29.KIND_GROUP_METADATA)
        relays.events += host to held
        // The app's thread is held while the answer to its first question comes in and the connection is replaced.
        val isHeld = java.util.concurrent.atomic.AtomicBoolean()
        val isAnswered = java.util.concurrent.atomic.AtomicBoolean()
        relays.sendsFirst = { until("held thread") { isHeld.get() }; emptyList() }
        val listening = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            pool.eoseSignals.first { it.startsWith("grp-ask") }
            isAnswered.set(true)
        }
        launch {
            while (relays.requests.isEmpty()) delay(5)
            isHeld.set(true)
            until("answer") { isAnswered.get() }
            val first = pool.connectionTo(url)
            pool.forceReconnectAll()
            until("new connection") { pool.connectionTo(url).let { it != null && it !== first } }
        }
        val logins = RoomChanges.Logins(1)
        assertEquals(held.id, changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex, logins)?.event?.id)
        listening.join()
        assertEquals(2, relays.connections.size)
        assertEquals("only asked on the new one", 1, relays.asks(Nip29.KIND_GROUP_METADATA, host))
        assertEquals("nothing was asked that could start a login", 1, logins.left)
    }

    @Test fun `a login that the lost question started counts`() = runBlocking {
        relays.keepsRooms -= host
        relays.silentKind = Nip29.KIND_CHAT_MESSAGE
        // The relay says nothing to the first question, and wants a login for the next one.
        launch {
            while (relays.requests.isEmpty()) delay(5)
            delay(300)
            relays.wantsLogin += host
        }
        losesTheRefusal(times = 1)
        val signing = reconnectsWhileSigning(times = 1) { pool.reconnectAll() }
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
        delay(500)
        assertEquals(2, relays.connections.size)
        assertEquals(1, signing.get())
        assertEquals(1, relays.asks(Nip29.KIND_GROUP_METADATA, host))
    }

    @Test fun `also on the second connection of the same round`() = runBlocking {
        relays.keepsRooms -= host
        relays.wantsLogin += host
        val refusals = java.util.concurrent.atomic.AtomicInteger()
        // The first question and then the one about the record want a login, and lose their answer with the connection.
        relays.beforeRefusal = {
            val refusal = refusals.incrementAndGet()
            if (refusal == 1) relays.wantsLogin -= host
            if (refusal <= 2) until("new connection") { relays.connections.size > refusal }
        }
        relays.sendsFirst = { relays.wantsLogin.addIfAbsent(host); emptyList() }
        val signing = reconnectsWhileSigning(times = 2) { pool.reconnectAll() }
        val logins = RoomChanges.Logins(2)
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex, logins))
        delay(500)
        assertEquals(3, relays.connections.size)
        assertEquals(2, signing.get())
        assertEquals(1, relays.asks(Nip29.KIND_GROUP_METADATA, host))
        assertEquals(0, logins.left)
    }

    @Test fun `nobody is logged in and no login is left, so the record isn't asked for`() = runBlocking {
        relays.events += host to record(Nip29.KIND_GROUP_METADATA)
        relays.loginAnswer = false
        val logins = RoomChanges.Logins(1)
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex, logins))
        assertEquals(1, relays.logins.size)
        assertEquals(0, relays.asks(Nip29.KIND_GROUP_METADATA, host))
        assertEquals(0, logins.left)
    }

    @Test fun `there are never fewer than no logins left`() {
        val logins = RoomChanges.Logins(1)
        repeat(3) { logins.use() }
        assertEquals(0, logins.left)
        assertTrue(logins.areUsed)
    }

    @Test fun `a relay that says nothing on an open connection is asked for the record once`() = runBlocking {
        relays.keepsRooms -= host
        relays.silentKind = Nip29.KIND_GROUP_METADATA
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex, RoomChanges.Logins(9)))
        assertEquals(1, relays.asks(Nip29.KIND_GROUP_METADATA, host))
        assertEquals(1, relays.connections.size)
    }

    @Test fun `what is meant for one connection isn't sent on the next`() = runBlocking {
        pool.ensureGroupRelay(url)
        until("connection") { pool.connectionTo(url) != null }
        val first = pool.connectionTo(url)!!
        val question = """["REQ","mine",{"kinds":[39000]}]"""
        assertTrue(pool.sendOn(first, url, question))
        pool.forceReconnectAll()
        until("new connection") { pool.connectionTo(url).let { it != null && it !== first } }
        assertFalse(pool.sendOn(first, url, question))
        assertTrue(pool.sendOnce(url, question))
    }

    @Test fun `a question whose connection is gone isn't waited for`() = runBlocking {
        changes = RoomChanges(pool, askMs = 8_000, loginMs = 1_000, answerMs = 1_000)
        reconnectsWhileSigning(times = 1)
        losesTheRefusal(times = 1)
        val start = System.currentTimeMillis()
        assertEquals("asked again on the new one", RoomAnswer.Accepted, remove())
        reconnectsWhileSigning(times = 1)
        pool.forceReconnectAll()
        relays.beforeRefusal = { val now = relays.connections.size; until("new connection") { relays.connections.size > now } }
        assertNull("no login left", changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
        val took = System.currentTimeMillis() - start
        assertTrue("took $took ms", took < 5_000)
    }

    @Test fun `a login that waited its turn isn't signed once its connection is gone`() = runBlocking {
        val signed = java.util.concurrent.CopyOnWriteArrayList<String>()
        pool.setAuthSigner { relay, challenge ->
            signed += challenge
            if (signed.size == 1) {
                pool.askForLoginAgain(url) // the same one again, which waits for this one
                pool.forceReconnectAll()
                until("connection") { pool.isRelayConnected(url) }
            }
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        assertEquals(RoomAnswer.Accepted, remove())
        assertEquals("one for each connection", 2, signed.size)
        assertEquals(2, signed.distinct().size)
    }

    @Test fun `time in the signing app doesn't count for the login`() = runBlocking {
        pool.inBackground = true
        pool.setAuthSigner { relay, challenge ->
            delay(2_500)
            pool.inBackground = false
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        assertEquals(RoomAnswer.Accepted, remove())
    }

    @Test fun `nothing is sent when the relay turns the login down`() = runBlocking {
        relays.loginAnswer = false
        assertTrue(remove() is RoomAnswer.NotSent)
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
        // The next try asks again, and can succeed.
        relays.loginAnswer = true
        assertEquals(RoomAnswer.Accepted, remove())
    }

    @Test fun `a login that was only sent isn't an accepted one`() = runBlocking {
        relays.loginAnswer = null
        assertTrue(remove() is RoomAnswer.NotSent)
        assertTrue(pool.isAuthenticated(url))
        assertFalse(pool.isLoginAccepted(url))
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
    }

    @Test fun `nothing is sent while the member hasn't allowed the login`() = runBlocking {
        pool.disconnectAll()
        val other = "other.example.com"
        relays.keepsRooms += other
        assertTrue(changes.send("wss://$other", room, signer, 9001) is RoomAnswer.NotSent)
        assertEquals("wss://$other", pool.pendingAuthRequest.value?.relayUrl)
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
        pool.approveAuth(pool.pendingAuthRequest.value!!)
        until("login") { pool.isLoginAccepted("wss://$other") }
        assertEquals(RoomAnswer.Accepted, changes.send("wss://$other", room, signer, 9001))
    }

    @Test fun `a relay that asks for the login when it gets the change is asked once more`() = runBlocking {
        relays.keepsRooms -= host
        relays.asksOnWrite += host
        assertEquals(RoomAnswer.Accepted, remove())
        assertEquals(relays.refused.single().second.id, relays.published.single().second.id)
    }

    @Test fun `and no more than once`() = runBlocking {
        relays.takes = { _, _ -> false }
        relays.reason = "restricted: kind 9001 requires authentication on this relay"
        assertEquals(RoomAnswer.Refused(relays.reason), remove())
        assertEquals(2, relays.published.size)
        assertEquals(1, relays.published.map { it.second.id }.distinct().size)
    }

    @Test fun `a relay that wants no login gets the change without one`() = runBlocking {
        relays.keepsRooms -= host
        assertEquals(RoomAnswer.Accepted, remove())
        assertEquals(emptyList<Any>(), relays.logins)
    }

    @Test fun `a refusal is passed on once`() = runBlocking {
        relays.takes = { _, _ -> false }
        relays.reason = "restricted: group admin access required"
        assertEquals(RoomAnswer.Refused(relays.reason), remove())
        assertEquals(1, relays.published.size)
    }

    @Test fun `no answer is neither a yes nor a no`() = runBlocking {
        relays.takes = { _, _ -> null }
        assertEquals(RoomAnswer.Unanswered, remove())
        assertEquals(1, relays.published.size)
    }

    /** The relay makes the change, but the connection drops before its answer. The app waits until long after it's back. */
    private suspend fun losesTheAnswer(logins: RoomChanges.Logins): RoomAnswer {
        relays.dropsAfter = { it.kind == 9001 }
        val before = relays.connections.size
        val answer = RoomChanges(pool, askMs = 1_000, loginMs = 1_000, answerMs = 6_000)
            .send(url, room, signer, 9001, logins = logins)
        assertTrue("connected again", relays.connections.size > before + 1 && pool.isRelayConnected(url))
        assertEquals("sent once", 1, relays.published.size)
        assertEquals("not sent without a login", emptyList<Any>(), relays.refused)
        return answer
    }

    @Test fun `a change isn't sent again after a lost connection`() = runBlocking {
        assertEquals(RoomAnswer.Unanswered, losesTheAnswer(RoomChanges.Logins()))
    }

    @Test fun `with the answer lost and the next login declined, nobody knows`() = runBlocking {
        relays.wantsLogin += host
        val signing = java.util.concurrent.atomic.AtomicInteger()
        pool.setAuthSigner { relay, challenge ->
            if (signing.incrementAndGet() > 1) {
                delay(300)
                error("declined")
            }
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        val logins = RoomChanges.Logins()
        assertEquals(RoomAnswer.Unanswered, losesTheAnswer(logins))
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_MEMBERS, signer.pubkeyHex, logins))
        assertEquals(2, signing.get())
    }

    @Test fun `a login request that is never answered ends the change in time, and so does the next try`() = runBlocking {
        val signing = java.util.concurrent.atomic.AtomicInteger()
        pool.setAuthSigner { _, _ ->
            signing.incrementAndGet()
            kotlinx.coroutines.awaitCancellation()
        }
        for (attempt in 1..2) {
            val start = System.currentTimeMillis()
            assertEquals(RoomAnswer.NotSent, remove())
            val took = System.currentTimeMillis() - start
            assertTrue("took $took ms", took < 3_000)
        }
        assertEquals("the same request is still open", 1, signing.get())
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
    }

    /** The first login is for a connection that is replaced meanwhile, and the second one is accepted. */
    private suspend fun losesTheAnswerAfterTwoLogins() {
        val signing = reconnectsWhileSigning(times = 1)
        val logins = RoomChanges.Logins()
        assertEquals(RoomAnswer.Unanswered, losesTheAnswer(logins))
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_MEMBERS, signer.pubkeyHex, logins))
        delay(500)
        assertEquals(2, signing.get())
    }

    @Test fun `nor with both logins used`() = runBlocking {
        relays.wantsLogin += host
        losesTheAnswerAfterTwoLogins()
    }

    @Test fun `nor on a relay that asks for a login when something is published`() = runBlocking {
        asksForEverything()
        losesTheAnswerAfterTwoLogins()
    }

    /** The relay only answers our question after the login, and the member takes longer than we wait for the answer. */
    private fun slowLogins(replacedDuring: Int? = null): java.util.concurrent.atomic.AtomicInteger {
        asksForEverything()
        relays.refusesAfterLogin = true
        changes = RoomChanges(pool, askMs = 300, loginMs = 3_000, answerMs = 1_000)
        val signing = java.util.concurrent.atomic.AtomicInteger()
        pool.setAuthSigner { relay, challenge ->
            val now = signing.incrementAndGet()
            delay(900)
            if (now == replacedDuring) {
                pool.forceReconnectAll()
                until("connection") { pool.isRelayConnected(url) }
            }
            signer.signEvent(22242, "", listOf(listOf("relay", relay), listOf("challenge", challenge)))
        }
        return signing
    }

    @Test fun `a slow login comes before the change too`() = runBlocking {
        val signing = slowLogins()
        assertEquals(RoomAnswer.Accepted, remove())
        assertEquals(1, signing.get())
        assertEquals(emptyList<Any>(), relays.refused)
    }

    @Test fun `and a slow login counts`() = runBlocking {
        val signing = slowLogins(replacedDuring = 2)
        assertEquals(RoomAnswer.NotSent, changes.send(url, room, slowSigner(), 9001))
        delay(1_500)
        assertEquals(2, signing.get())
        assertEquals(emptyList<Any>(), relays.published + relays.refused)
    }

    @Test fun `a relay that can't be reached never got it`() = runBlocking {
        relays.modes[host] = Mode.DOWN
        assertTrue(RoomChanges(pool, connectMs = 500).send(url, room, signer, 9001) is RoomAnswer.NotSent)
    }

    @Test fun `when the answer got lost, the relay's own list says what happened`() = runBlocking {
        relays.events += host to record(Nip29.KIND_GROUP_MEMBERS, listOf("p", "bob"), listOf("p", "eve"))
        relays.dropsAfter = { it.kind == 9001 }
        relays.takes = { _, _ ->
            relays.events += host to record(Nip29.KIND_GROUP_MEMBERS, listOf("p", "eve"), at = 200)
            true
        }
        assertEquals(RoomAnswer.Unanswered, remove())
        val list = changes.record(url, room, Nip29.KIND_GROUP_MEMBERS, signer.pubkeyHex)!!.event!!
        assertEquals(listOf("eve"), Nip29.parseGroupMembers(list))
        assertEquals(2, relays.connections.size)
    }

    @Test fun `the newest genuine record of that room counts`() = runBlocking {
        val good = record(Nip29.KIND_GROUP_MEMBERS, listOf("p", "eve"), at = 200)
        relays.events += host to record(Nip29.KIND_GROUP_MEMBERS, listOf("p", "bob"), at = 100)
        relays.events += host to good
        relays.events += host to record(Nip29.KIND_GROUP_MEMBERS, at = 300).copy(sig = "0".repeat(128))
        relays.events += host to record(Nip29.KIND_GROUP_MEMBERS, at = 400, about = "bread")
        assertEquals(good.id, changes.record(url, room, Nip29.KIND_GROUP_MEMBERS, signer.pubkeyHex)?.event?.id)
    }

    @Test fun `having no record isn't the same as not saying`() = runBlocking {
        val none = changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex)
        assertNotNull(none)
        assertNull(none!!.event)
        for (mode in listOf(Mode.SILENT, Mode.REFUSES)) {
            relays.modes[host] = mode
            assertNull("$mode", changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
        }
        relays.modes.remove(host)
        relays.events += host to record(Nip29.KIND_GROUP_METADATA).copy(sig = "0".repeat(128))
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
    }

    @Test fun `none doesn't count from a relay that never took a login`() = runBlocking {
        relays.keepsRooms -= host
        assertNull(changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex))
        val held = record(Nip29.KIND_GROUP_METADATA)
        relays.events += host to held
        assertEquals(held.id, changes.record(url, room, Nip29.KIND_GROUP_METADATA, signer.pubkeyHex)?.event?.id)
    }

    @Test fun `questions are ended, so a new connection doesn't repeat them`() = runBlocking {
        repeat(3) { remove("bob") }
        val before = relays.requests.count { it.second.startsWith("grp-ask-") }
        pool.reconnectAll()
        until("connection") { relays.connections.size == 2 }
        delay(300)
        assertEquals(before, relays.requests.count { it.second.startsWith("grp-ask-") })
    }
}
