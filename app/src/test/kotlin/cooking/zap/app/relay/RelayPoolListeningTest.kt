package cooking.zap.app.relay

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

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
