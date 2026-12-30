package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** The list tests run several cases in a row. Each must see what the app sent in it, and nothing older. */
class SentListsTest {
    private val relays = FakeRelays()
    private val sent = SentLists(relays)
    private val dir = kotlin.io.path.createTempDirectory("sent-lists").toFile()

    @After fun tearDown() {
        relays.close()
        dir.deleteRecursively()
    }

    private fun signer() = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private suspend fun LocalSigner.list(at: Long) = signEvent(30003, "", listOf(listOf("d", "later")), at)
    private fun arrives(event: NostrEvent, on: String) { relays.published += on to event }

    @Test fun `a copy that arrives late doesn't count for the next case`() = runBlocking {
        val before = OwnListsPhone(relays, signer(), dir = dir).also { it.close() }
        val event = before.me.list(at = 1)
        arrives(event, on = "one.example.com")
        assertEquals("the setup works", listOf(event), sent.of(30003))
        sent.nextCase(listOf(before))
        arrives(event, on = "two.example.com")
        arrives(before.me.list(at = 2), on = "one.example.com") // one that no relay had yet
        assertEquals(emptyList<NostrEvent>(), sent.of(30003))
        val own = signer().list(at = 3)
        arrives(own, on = "one.example.com")
        assertEquals(listOf(own), sent.of(30003))
    }

    @Test fun `with one account in both cases, only the older event is left out`() = runBlocking {
        val me = signer()
        val event = me.list(at = 1)
        arrives(event, on = "one.example.com")
        sent.nextCase(emptyList())
        arrives(event, on = "two.example.com")
        val next = me.list(at = 2)
        arrives(next, on = "one.example.com")
        assertEquals(listOf(next), sent.of(30003))
    }

    @Test fun `an event of an account no case used still counts`() = runBlocking {
        val before = OwnListsPhone(relays, signer(), dir = dir).also { it.close() }
        sent.nextCase(listOf(before))
        val unknown = signer().list(at = 1)
        arrives(unknown, on = "one.example.com")
        assertEquals(listOf(unknown), sent.of(30003))
    }
}
