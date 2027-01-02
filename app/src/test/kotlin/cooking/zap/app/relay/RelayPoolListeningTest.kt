package cooking.zap.app.relay

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class RelayPoolListeningTest {
    /**
     * Every thread the pool reads relays on is busy while this one connects and answers,
     * so a pool that only starts listening once a thread is free misses the answer.
     */
    @Test
    fun relayThatAnswersAsSoonAsItConnects_isHeard() = runBlocking {
        val relays = FakeRelays()
        val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
        val busy = CountDownLatch(threads)
        val free = CountDownLatch(1)
        try {
            val event = NostrEvent(
                id = "a".repeat(64), pubkey = "b".repeat(64), created_at = 1_000_000, kind = 1,
                tags = emptyList(), content = "hello", sig = "0".repeat(128),
            )
            relays.events += "*" to event
            repeat(threads) {
                CoroutineScope(Dispatchers.IO).launch {
                    busy.countDown()
                    free.await()
                }
            }
            busy.await()

            val answers = relays.pool.watchSubscription("test")
            relays.pool.askRelay("wss://nos.lol", "test", listOf(Filter(kinds = listOf(1))))
            // Long enough to connect and answer. The pool asks again once it has a thread,
            // which would hide that the first answer was missed.
            Thread.sleep(1_000)
            relays.events.clear()
            free.countDown()

            assertEquals(event, withTimeoutOrNull(5_000) { answers.receive() }?.event)
        } finally {
            free.countDown()
            relays.close()
        }
    }

    /** The same for a login, which a room's relay asks for as soon as it gets a request. */
    @Test
    fun relayThatAsksForALoginRightAway_isHeard() = runBlocking {
        val relays = FakeRelays()
        val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
        val busy = CountDownLatch(threads)
        val free = CountDownLatch(1)
        try {
            val url = "wss://rooms.example.com"
            relays.keepsRooms += "rooms.example.com"
            relays.pool.setAuthSigner { _, _ -> error("nobody allowed a login") }
            repeat(threads) {
                CoroutineScope(Dispatchers.IO).launch {
                    busy.countDown()
                    free.await()
                }
            }
            busy.await()

            relays.pool.ensureGroupRelay(url)
            relays.pool.sendToRelay(url, """["REQ","room",{"kinds":[9],"#h":["soup"]}]""")
            val asked = withTimeoutOrNull(5_000) { while (!relays.pool.hasAskedForLogin(url)) delay(10); true }
            assertEquals("the relay asked", true, asked)
            free.countDown()

            assertEquals(url, withTimeoutOrNull(5_000) { relays.pool.pendingAuthRequest.first { it != null } }?.relayUrl)
        } finally {
            free.countDown()
            relays.close()
        }
    }

    /** Recipes, the planner, profiles and others count on this. Only a question about a room is asked once, see [RoomChanges]. */
    @Test
    fun openQuestion_isAskedAgainAfterALostConnection() = runBlocking {
        val relays = FakeRelays()
        try {
            val own = "wss://own.example.com"
            fun asks() = relays.requests.count { it.second == "recipes" }
            // The pool can ask twice on a connection that just opened, so only what comes after the drop counts.
            val beforeDrop = AtomicInteger(-1)
            relays.dropsAfter = { beforeDrop.set(asks()); true }
            relays.pool.updateRelays(listOf(RelayConfig(own, read = true, write = true)))
            assertTrue(relays.pool.awaitRelayConnected(own, 5_000))
            suspend fun waitFor(done: () -> Boolean) = withTimeoutOrNull(10_000) { while (!done()) delay(10); true }
            assertTrue(relays.pool.askRelay(own, "recipes", listOf(Filter(kinds = listOf(30023)))))
            assertEquals("asked", true, waitFor { asks() > 0 })
            val event = NostrEvent("a".repeat(64), "b".repeat(64), 1_000_000, 1, emptyList(), "hello", "0".repeat(128))
            assertTrue(relays.pool.sendOnce(own, ClientMessage.event(event)))
            assertEquals("asked again", true, waitFor { relays.connections.size > 1 && beforeDrop.get() in 0 until asks() })
            assertEquals(2, relays.connections.size)
        } finally {
            relays.close()
        }
    }

    /** After an account switch something may ask a relay before the account's own relays are set. */
    @Test
    fun relayThatWasOnlyAskedOnceBefore_isHeardAsOneOfTheAccountsRelays() = runBlocking {
        val relays = FakeRelays()
        try {
            val own = "wss://own.example.com"
            suspend fun answerTo(sub: String): Boolean {
                val answers = relays.pool.watchSubscription(sub)
                relays.pool.askRelay(own, sub, listOf(Filter(kinds = listOf(1))))
                return withTimeoutOrNull(5_000) { answers.receive() } != null
            }
            assertTrue(answerTo("before"))
            relays.pool.updateRelays(RelayConfig.DEFAULTS + RelayConfig(own, read = true, write = true))
            assertTrue("answers after it became one of theirs", answerTo("after"))
            assertEquals(emptyList<String>(), relays.pool.getEphemeralRelayUrls())
        } finally {
            relays.close()
        }
    }
}
