package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip53
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.LiveStreamRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.RelayListRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Another screen opens on top of a live stream, and the member goes back (issue #575). The app's own
 * screen model, event router and relay pool, with relays in this test. Accounts and zaps are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveStreamReturnTest {
    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("live-stream-return").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val pool get() = relays.pool
    private val ownWork = OwnWork(this)
    private val relay = "chat.example.com"
    private val host = Keys.generate().pubkey.toHex()
    private val guest = Keys.generate()
    private val lists = relayListsFor()
    private val streams = LiveStreamRepository()
    private val profiles = ProfileRepository(app)
    private val start = System.currentTimeMillis() / 1000 - 1_000

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        lists.updateFromEvent(NostrEvent.createUnsigned(host, 10002, "", listOf(listOf("r", "wss://$relay")), 1))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        ownWork.of("router", scope)
        val events = EventRepository(profiles, MuteRepository(app))
        val router = withoutConstructor(
            EventRouter::class.java, "eventRepo" to events, "liveStreamRepo" to streams,
            "metadataFetcher" to MetadataFetcher(pool, relays.outboxRouter(), SubscriptionManager(pool), profiles, events, scope, Dispatchers.Default),
        )
        // As the app does from its start.
        scope.launch { pool.relayEvents.collect { router.processRelayEvent(it.event, it.relayUrl, it.subscriptionId) } }
    }

    @After fun down() {
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(20_000) { while (!check()) delay(10) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }
    private fun pause(ms: Long) = runBlocking { delay(ms) }

    private fun screen() = ownWork.of(LiveStreamViewModel(app))
    private fun LiveStreamViewModel.shows(stream: String = "soup", lists: RelayListRepository = this@LiveStreamReturnTest.lists) = init(
        host, stream, streams, pool, lists, relays.outboxRouter(), SubscriptionManager(pool),
        ContactRepository(app), profiles, listOf("wss://$relay"),
    )

    private fun signed(kind: Int, text: String, tags: List<List<String>>, at: Long, stream: String) =
        NostrEvent.create(guest.privkey, guest.pubkey, kind, text, listOf(listOf("a", Nip53.aTagValue(host, stream))) + tags, start + at)
            .also { relays.events += relay to it }
    private fun message(text: String, at: Long, stream: String = "soup") = signed(1311, text, emptyList(), at, stream)
    private fun reaction(to: NostrEvent, at: Long) = signed(7, "🍲", listOf(listOf("e", to.id)), at, "soup")
    private fun zap(at: Long): NostrEvent {
        val request = NostrEvent.create(guest.privkey, guest.pubkey, 9734, "", emptyList(), start + at)
        return signed(9735, "", listOf(listOf("bolt11", "lnbc210n1made-up"), listOf("description", request.toJson())), at, "soup")
    }

    /** What the relay got since now goes to the requests that are open. */
    private fun delivered() = listOf("live-chat-soup", "live-react-soup", "live-zap-soup").forEach { relays.answerOpen(relay, it) }
    private fun asked(name: String) = relays.requests.count { it == relay to name }
    private fun taken() = pool.subscriptionTracker.getCount("wss://$relay")
    private fun LiveStreamViewModel.texts() = messages.value.filter { !it.isZapAnnouncement }.map { it.content }
    private fun LiveStreamViewModel.jobs(): Int {
        fun count(job: Job): Int = job.children.sumOf { 1 + count(it) }
        return count(viewModelScope.coroutineContext.job)
    }
    private fun LiveStreamViewModel.isOpen(visit: Int = 1) =
        until("open, visit $visit") { asked("live-zap-soup") == visit && !isLoadingOlder.value && relays.closed.any { it.second == "live-zap-scan-soup" } }

    @Test fun `going back shows the chat and the zaps again, and new ones arrive`() {
        val first = message("Hello", 1)
        zap(2)
        val screen = screen()
        screen.shows()
        screen.isOpen()
        until("chat and zaps") { screen.texts() == listOf("Hello") && screen.streamZapTotal.value == 21L }
        val (places, jobs) = taken() to screen.jobs()

        repeat(2) { time ->
            screen.cleanup(pool)
            assertEquals("its places are free", 0, taken())
            message("While away $time", 10L + time)
            pause(300)
            screen.shows()
            screen.isOpen(visit = time + 2)
            until("the chat is back, with what came in the meantime") { screen.texts().size == 2 + 2 * time }
            until("and the zaps") { screen.streamZapTotal.value == 21L * (time + 1) }

            message("After $time", 20L + time)
            if (time == 0) reaction(first, 22)
            zap(23L + time)
            delivered()
            until("new messages") { screen.texts().contains("After $time") }
            until("new reactions") { screen.messages.value.first { it.id == first.id }.reactions.keys == setOf("🍲") }
            until("new zaps") { screen.streamZapTotal.value == 21L * (time + 2) }
            assertEquals("no second copy of its requests", places, taken())
            until("nor of its work: ${screen.jobs()}, $jobs at first") { screen.jobs() == jobs }
        }
        assertEquals("the long scan for zaps was done once", 1, asked("live-zap-scan-soup"))
        screen.cleanup(pool)
        assertEquals(0, taken())
    }

    @Test fun `while it's on screen it isn't asked for twice`() {
        val screen = screen()
        screen.shows()
        screen.shows()
        screen.isOpen()
        screen.shows()
        pause(500)
        assertEquals(1, asked("live-chat-soup"))
    }

    @Test fun `older messages can be loaded after going back`() {
        repeat(120) { message("Message $it", it.toLong()) }
        val screen = screen()
        screen.shows()
        screen.isOpen()
        until("the newest page") { screen.texts().size >= 50 }
        while (screen.hasMoreChatHistory.value) {
            screen.loadOlderMessages()
            until("loaded") { !screen.isLoadingOlder.value }
        }
        screen.cleanup(pool)
        screen.shows()
        assertTrue("there can be more again", screen.hasMoreChatHistory.value)
        screen.isOpen(visit = 2)
        screen.loadOlderMessages()
        until("loaded") { !screen.isLoadingOlder.value }
        assertEquals(120, screen.texts().size)
    }

    @Test fun `a stream that closes leaves the one on screen alone`() {
        message("In soup", 1)
        message("In bread", 1, "bread")
        val (soup, bread) = screen() to screen()
        soup.shows()
        soup.isOpen()
        // The next screen is there before the earlier one is gone, as in the app.
        bread.shows("bread")
        soup.cleanup(pool)
        until("the other stream's chat") { bread.texts() == listOf("In bread") }
        pause(300)
        assertEquals(listOf("In bread"), bread.texts())
        soup.shows()
        bread.cleanup(pool)
        soup.isOpen(visit = 2)
        until("the chat is back") { soup.texts() == listOf("In soup") }
        pause(300)
        assertEquals(listOf("In soup"), soup.texts())
    }

    @Test fun `leaving while it loads opens nothing afterwards`() {
        relays.lateMs[relay] = 1_000
        val screen = screen()
        screen.shows()
        until("the first page was asked") { relays.asked.any { "live-chat-hist" in it.second } }
        screen.cleanup(pool)
        pause(2_500)
        assertEquals(0, taken())
        assertFalse(relays.asked.any { "\"live-chat-soup\"" in it.second })

        // And straight back, while it still ends.
        screen.shows()
        screen.cleanup(pool)
        screen.shows()
        relays.lateMs.clear()
        message("Hello", 1)
        screen.isOpen()
        until("the chat") { screen.texts() == listOf("Hello") }
    }

    @Test fun `leaving while the host's relays are looked up closes that request`() {
        pool.updateRelays(listOf(RelayConfig("wss://$relay", read = true, write = true)))
        until("connected") { pool.connectedCount.value == 1 }
        relays.all = FakeRelays.Mode.SILENT
        val screen = screen()
        screen.shows(lists = relayListsFor())
        val lookup = "live-rl-${host.take(8)}"
        until("asked") { asked(lookup) == 1 }
        screen.cleanup(pool)
        until("closed") { relays.closed.any { it == relay to lookup } }
        assertEquals(0, taken())
    }
}
