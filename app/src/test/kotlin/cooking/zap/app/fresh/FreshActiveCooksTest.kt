package cooking.zap.app.fresh

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Active in the kitchen" at sign-up: authors of recent posts in Fresh. All posts are made up. */
@OptIn(ExperimentalCoroutinesApi::class)
class FreshActiveCooksTest {
    private val now = 1_800_000_000L
    private val transport = FakeFreshTransport()
    private val cooks = List(3) { Keys.generate() }

    private fun post(by: Keys.Keypair, at: Long, tags: List<List<String>> = emptyList(), kind: Int = 1) =
        NostrEvent.create(by.privkey, by.pubkey, kind, "made-up soup at $at", tags, at)

    private fun TestScope.ask(limit: Int = 20, enabled: Boolean = true, heldOut: String? = null) = async {
        FreshActiveCooks.authors(limit, enabled, { now }, { it == heldOut }) {
            FreshRelayClient(
                transport = transport, now = { now }, silenceTimeoutMs = 10_000,
                dispatcher = StandardTestDispatcher(testScheduler), monotonicMs = { testScheduler.currentTime },
            )
        }
    }

    /** The relay answers the one request with [posts]. */
    private fun TestScope.answer(vararg posts: NostrEvent) {
        runCurrent()
        val socket = transport.latest!!
        val id = Json.parseToJsonElement(socket.sent.single()).jsonArray[1].jsonPrimitive.content
        for (post in posts) socket.feed("""["EVENT","$id",${post.toJson()}]""")
        socket.feed("""["EOSE","$id"]""")
    }

    @Test
    fun `authors of the newest posts come first, each once, up to the limit`() = runTest {
        val found = ask(limit = 2)
        answer(post(cooks[0], now - 30), post(cooks[1], now - 10), post(cooks[1], now - 20), post(cooks[2], now - 40))
        assertEquals(listOf(cooks[1], cooks[0]).map { it.pubkey.toHex() }, found.await())
        assertEquals("wss://feed.zap.cooking", transport.opened.single().url)
        assertTrue("the socket is closed", transport.latest!!.cancelled)
    }

    @Test
    fun `an author whose post Fresh wouldn't show isn't suggested`() = runTest {
        val oldEdit = listOf(listOf("d", "x"), listOf("published_at", (now - 60 * 86_400L).toString()))
        val found = ask()
        answer(post(cooks[0], now - 10), post(cooks[1], now - 20, oldEdit, kind = 30023), post(cooks[1], now - 25), post(cooks[2], now - 30, oldEdit, kind = 30023))
        assertEquals(listOf(cooks[0], cooks[1]).map { it.pubkey.toHex() }, found.await())
    }

    @Test
    fun `an account held out of recipe discovery isn't suggested, and the next cook takes the place`() = runTest {
        val found = ask(limit = 1, heldOut = cooks[0].pubkey.toHex())
        answer(post(cooks[0], now - 10), post(cooks[1], now - 20))
        assertEquals(listOf(cooks[1].pubkey.toHex()), found.await())
    }

    @Test
    fun `no answer, a dropped connection or an empty feed suggests nobody`() = runTest {
        val silent = ask()
        runCurrent()
        assertFalse(silent.isCompleted)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), silent.await())
        assertTrue(testScheduler.currentTime <= 8_000)
        assertTrue(transport.latest!!.cancelled)

        val dropped = ask()
        runCurrent()
        transport.latest!!.drop()
        assertEquals(emptyList<String>(), dropped.await())

        val empty = ask()
        answer()
        assertEquals(emptyList<String>(), empty.await())
    }

    @Test
    fun `with Fresh switched off nothing is asked`() = runTest {
        assertEquals(emptyList<String>(), ask(enabled = false).await())
        assertTrue(transport.opened.isEmpty())
    }
}
