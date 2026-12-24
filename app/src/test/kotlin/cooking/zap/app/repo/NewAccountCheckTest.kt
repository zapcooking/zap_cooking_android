package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.OwnRecordReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArraySet

/** Sign-up's Continue publishes only on YES. Runs the real relay pool against relays in this test. */
class NewAccountCheckTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private val me = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val relays = FakeRelays()
    private val check = NewAccountCheck(
        relays.pool,
        OwnRecordReader.Timeouts(connectMs = 500, silentMs = 500, slowGraceMs = 200, downGraceMs = 100),
    )

    @After fun tearDown() = relays.close()

    private suspend fun earlier(saved: List<String> = emptyList()) =
        check.check(AccountOrigin.MADE_EARLIER, me.pubkeyHex, saved)

    private suspend fun has(kind: Int, on: String = "*") {
        relays.events += on to me.signEvent(kind, "", emptyList(), 1_700_000_000)
    }

    @Test fun `a key made just now is new without asking anyone`() = runBlocking {
        relays.all = Mode.DOWN
        assertEquals(NewAccount.YES, check.check(AccountOrigin.MADE_JUST_NOW, me.pubkeyHex))
        assertEquals(emptyList<Any>(), relays.requests)
    }

    @Test fun `any other account isn't, even when the relays have nothing`() = runBlocking {
        assertEquals(NewAccount.NO, check.check(AccountOrigin.NOT_FROM_SIGN_UP, me.pubkeyHex))
        assertEquals(emptyList<Any>(), relays.requests)
    }

    @Test fun `an earlier sign-up that published nothing is still new`() = runBlocking {
        assertEquals(NewAccount.YES, earlier())
    }

    @Test fun `a profile, a relay list or follows each make it an account to keep`() = runBlocking {
        for (kind in listOf(0, 10002, 3)) {
            relays.events.clear()
            has(kind)
            assertEquals("kind $kind", NewAccount.NO, earlier())
        }
    }

    @Test fun `one relay with a profile is enough, whatever the others say`() = runBlocking {
        has(0, on = "indexer.coracle.social")
        assertEquals(NewAccount.NO, earlier())
        for (host in listOf("nos.lol", "relay.primal.net", "relay.nostr.net", "relay.nos.social")) {
            relays.modes[host] = Mode.SILENT
        }
        assertEquals(NewAccount.NO, earlier())
    }

    @Test fun `a profile on the account's own relay is found too`() = runBlocking {
        has(0, on = "mine.example.com")
        assertEquals(NewAccount.NO, earlier(saved = listOf("wss://mine.example.com")))
    }

    @Test fun `relays that don't answer never mean the account is new`() = runBlocking {
        for (mode in listOf(Mode.SILENT, Mode.REFUSES, Mode.DOWN)) {
            relays.all = mode
            assertEquals("$mode", NewAccount.UNKNOWN, earlier())
        }
    }

    @Test fun `Continue works again as soon as the connection is back`() = runBlocking {
        relays.all = Mode.DOWN
        assertEquals(NewAccount.UNKNOWN, earlier())
        relays.all = Mode.ANSWERS
        assertEquals(NewAccount.YES, earlier())
    }

    @Test fun `a profile is found once the connection is back`() = runBlocking {
        has(0)
        relays.all = Mode.DOWN
        assertEquals(NewAccount.UNKNOWN, earlier())
        relays.all = Mode.ANSWERS
        assertEquals(NewAccount.NO, earlier())
    }

    @Test fun `relays still connecting from the last tap are waited for`() = runBlocking {
        // The first tap gives up at 1 second, the relays connect at 1.5, the second tap waits until 2.
        relays.connectMs = 1_500
        val patient = NewAccountCheck(
            relays.pool,
            OwnRecordReader.Timeouts(connectMs = 1_000, silentMs = 1_000, slowGraceMs = 200, downGraceMs = 100),
        )
        assertEquals(NewAccount.UNKNOWN, patient.check(AccountOrigin.MADE_EARLIER, me.pubkeyHex))
        assertEquals(NewAccount.YES, patient.check(AccountOrigin.MADE_EARLIER, me.pubkeyHex))
    }

    @Test fun `what the check read still loads when the account opens`() = runBlocking {
        val kinds = listOf(0, 3, 10002)
        kinds.forEach { has(it) }
        val got = CopyOnWriteArraySet<Int>()
        val opening = launch(Dispatchers.IO) {
            relays.pool.relayEvents.collect { if (it.subscriptionId == "self-data") got += it.event.kind }
        }
        assertEquals(NewAccount.NO, earlier())
        relays.pool.sendToRelayOrEphemeral(
            "wss://nos.lol",
            ClientMessage.req("self-data", Filter(kinds = kinds, authors = listOf(me.pubkeyHex))),
        )
        withTimeoutOrNull(3_000) { while (got.size < kinds.size) delay(20) }
        opening.cancel()
        assertEquals(kinds.toSet(), got.toSet())
    }

    @Test fun `two answers out of five aren't enough`() = runBlocking {
        for (host in listOf("relay.nostr.net", "relay.nos.social", "indexer.coracle.social")) {
            relays.modes[host] = Mode.SILENT
        }
        assertEquals(NewAccount.UNKNOWN, earlier())
    }

    @Test fun `someone else's profile doesn't count`() = runBlocking {
        val other = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
        relays.events += "*" to other.signEvent(0, "", emptyList(), 1_700_000_000)
        assertEquals(NewAccount.YES, earlier())
    }
}
