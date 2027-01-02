package cooking.zap.app.viewmodel

import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.BiteDeletion
import cooking.zap.app.bites.BiteDraft
import cooking.zap.app.bites.BitePost
import cooking.zap.app.bites.BiteShots
import cooking.zap.app.bites.PoolBiteRelays
import cooking.zap.app.bites.PoolBiteSender
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The phone loses every connection just as a Bite goes out. The app's relay pool sends an event without
 * an answer again on the next connection: that's welcome while the cook waits, and not after that.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BiteLostConnectionTest {
    @get:Rule val temp = TemporaryFolder()
    private val folder get() = File(temp.root, "bite")
    private val me = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val relays = FakeRelays()
    private val pool = relays.pool
    private val hosts = BiteDeletion.CONFIRM.map { it.removePrefix("wss://") }
    private val posting by lazy { BitePostingViewModel({ 0L }) }
    @Volatile private var isLost = true

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))
        folder.mkdirs()
        pool.appIsActive = true
        relays.takes = { _, _ -> if (isLost) null else true }
        relays.dropsAfter = {
            if (isLost) hosts.forEach { relays.modes[it] = FakeRelays.Mode.DOWN }
            isLost
        }
    }

    @After fun down() {
        runBlocking { posting.viewModelScope.coroutineContext.job.cancelAndJoin() }
        pool.disconnectAll()
        relays.close()
        Dispatchers.resetMain()
    }

    private fun test(what: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main) { what() } }

    private suspend fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!done()) {
            assertTrue("no $what", System.currentTimeMillis() < end)
            delay(10)
        }
    }

    /** The relays the cook has in the app. Without this they're temporary ones. */
    private suspend fun connect() {
        pool.updateRelays(BiteDeletion.CONFIRM.map { RelayConfig(it) })
        until("connection") { BiteDeletion.CONFIRM.all(pool::isRelayConnected) }
    }

    private fun start(answerMs: Long = 1_500) {
        val by = BitePostingViewModel.Account(me.pubkeyHex, folder, client = { null }) { _, _ ->
            BitePost(
                owner = me.pubkeyHex,
                upload = { BiteDraft.Video("https://v.example/a.mp4", "video/mp4", 900, 12.0) },
                poster = { null },
                sign = { me.signEvent(Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, it.content, it.tags, it.createdAt) },
                send = PoolBiteSender(pool, answerMs = answerMs)::answer,
                relays = PoolBiteRelays(pool, retry = true),
                account = { me.pubkeyHex },
                client = { null },
            )
        }
        posting.start(BiteDraft(caption = "Plum cake"), null, by)
    }

    private suspend fun fails() {
        until("failure") { posting.phase.value is BitePhase.Failed }
        assertEquals(BitePhase.Failed(BitePhase.Failure.Publishing), posting.phase.value)
    }

    private fun comeBack() {
        isLost = false
        hosts.forEach { relays.modes.remove(it) }
    }

    /** All relays are connected again, and get nothing. */
    private suspend fun assertNothingFollows() {
        val before = relays.published.size
        comeBack()
        pool.updateRelays(BiteDeletion.CONFIRM.map { RelayConfig(it) })
        pool.reconnectAll()
        until("new connection") { BiteDeletion.CONFIRM.all(pool::isRelayConnected) }
        delay(1_500)
        assertEquals(before, relays.published.size)
        assertEquals(0, relays.events.size)
    }

    @Test fun `once the app said it isn't published, it doesn't go live later`() = test {
        connect()
        start()
        fails()
        assertTrue("it did go out", relays.published.isNotEmpty())
        assertNothingFollows()
        assertEquals(BitePhase.Failed(BitePhase.Failure.Publishing), posting.phase.value)
    }

    @Test fun `nor on temporary relays, where it may still wait for a connection`() = test {
        start()
        fails()
        // Not reconnected by hand: a temporary relay that holds an event comes back by itself.
        comeBack()
        delay(8_000)
        assertEquals(0, relays.events.size)
    }

    @Test fun `nor after Discard`() = test {
        connect()
        start()
        fails()
        posting.release()
        BiteShots.empty(folder)
        assertNothingFollows()
        assertEquals(BitePhase.Idle, posting.phase.value)
        assertNull(BiteDraft.load(folder))
    }

    @Test fun `nor when it's stopped while it waits for an answer`() = test {
        connect()
        start(answerMs = 15_000)
        until("loss") { relays.published.size == hosts.size && BiteDeletion.CONFIRM.none(pool::isRelayConnected) }
        posting.accountChanged(null)
        delay(100) // The stopped work is told so a moment later.
        assertNothingFollows()
        assertEquals(BitePhase.Idle, posting.phase.value)
    }

    @Test fun `Try again posts exactly one`() = test {
        connect()
        start()
        fails()
        val before = relays.published.size
        comeBack()
        pool.reconnectAll()
        posting.tryAgain()
        until("Bite") { posting.phase.value is BitePhase.Live }
        delay(1_500)
        assertEquals("once to each", hosts.sorted(), relays.published.drop(before).map { it.first }.sorted())
        assertEquals(hosts.sorted(), relays.events.map { it.first }.sorted())
        assertEquals("the same one as the first time", 1, relays.published.map { it.second.id }.distinct().size)
    }

    @Test fun `a connection that's back while the cook waits posts it without a tap`() = test {
        connect()
        start(answerMs = 15_000)
        until("loss") { relays.published.size == hosts.size && BiteDeletion.CONFIRM.none(pool::isRelayConnected) }
        comeBack()
        pool.reconnectAll()
        until("Bite") { posting.phase.value is BitePhase.Live }
        assertEquals(true, (posting.phase.value as BitePhase.Live).everywhere)
        assertEquals(hosts.sorted(), relays.events.map { it.first }.sorted())
    }
}
