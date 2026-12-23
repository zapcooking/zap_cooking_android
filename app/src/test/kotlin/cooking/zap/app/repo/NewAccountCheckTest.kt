package cooking.zap.app.repo

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.OwnRecordReader
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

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
