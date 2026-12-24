package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.PostRead
import cooking.zap.app.relay.PostReader
import cooking.zap.app.relay.PostRelays
import cooking.zap.app.relay.RelayHealthTracker
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SavedPostPages
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.MuteRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

/**
 * Older pages of OnlyFood and of a relay's feed, when a relay answers a page twice. The pool
 * can ask twice while a relay connects, so the second answer can arrive during the next page.
 */
class OlderRelayPagesTest {
    private val cook = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 100_000
    private val app = object : Application() {
        private val files = HashMap<String, SharedPreferences>()
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    }
    private val relays = FakeRelays().apply { pages = true }
    private val repo = EventRepository(null, MuteRepository(app))
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private lateinit var manager: FeedSubscriptionManager

    @Before fun up() {
        manager = manager()
        // What EventRouter does with the posts of these pages.
        scope.launch(Dispatchers.Default) {
            relays.pool.relayEvents.collect { (event, _, subId) ->
                if (subId.startsWith("relay-loadmore")) repo.addHashtagFeedEvent(event)
            }
        }
    }

    @After fun down() {
        scope.cancel()
        relays.close()
        main.close()
    }

    @Test fun `a late answer to one OnlyFood page doesn't end the next one`() {
        // Three pages: 100, 100 and 50.
        val posts = (0 until 251).map { post(now - it * 60L) }
        posts.forEach { relays.events += "*" to it }
        show(FeedType.ONLY_FOOD, posts[0])
        // The first page was read when the feed opened.
        get<SavedPostPages>("onlyFoodPages").newestRead(PostRelays.HASHTAGS.associateWith { PostRead(true, 1, now) })

        loadOlderPage()
        assertEquals(posts.take(101), repo.relayFeed.value)

        val firstPage = pageRequests().first()
        // The relays are slow with the second page, and meanwhile end the first one again.
        relays.all = FakeRelays.Mode.SILENT
        val before = pageRequests().size
        val page = startOlderPage()
        until("both relays are asked") { pageRequests().size >= before + 2 }
        endedAgain(firstPage)
        until("the page ends") { !page.isActive }

        // That page brought nothing, but it isn't the end: scrolling again finds the rest.
        relays.all = FakeRelays.Mode.ANSWERS
        repeat(3) { loadOlderPage() }
        assertEquals(posts.size, repo.relayFeed.value.size)
        assertEquals(posts, repo.relayFeed.value)
    }

    @Test fun `a late answer to one page of a relay doesn't end the next one`() {
        val url = "wss://relay.example.com"
        relays.events += "*" to post(now - 60)
        show(FeedType.RELAY, post(now))
        get<MutableStateFlow<String?>>("_selectedRelay").value = url
        loadOlderPage()
        val firstPage = pageRequests().first()

        relays.all = FakeRelays.Mode.SILENT
        val before = pageRequests().size
        val page = startOlderPage()
        until("the second page is asked for") { pageRequests().size > before }
        val secondPage = pageRequests().last()
        repeat(10) {
            ended(firstPage)
            Thread.sleep(30)
        }
        assertTrue("the second page waits for its own answer", page.isActive)

        until("the second page ends") { ended(secondPage); !page.isActive }
    }

    @Test fun `leaving the feed stops the page being read, and a new one can start`() {
        show(FeedType.RELAY, post(now))
        get<MutableStateFlow<String?>>("_selectedRelay").value = "wss://relay.example.com"
        relays.all = FakeRelays.Mode.SILENT
        val page = startOlderPage()
        until("asked") { pageRequests().isNotEmpty() }

        onMain { call("stopRelayLoadMore") }
        until("stopped") { page.isCompleted }
        assertTrue(page.isCancelled)

        relays.all = FakeRelays.Mode.ANSWERS
        loadOlderPage()
        val names = pageRequests().toSet()
        assertEquals("each page has its own name", 2, names.size)
        assertTrue(names.all(FeedSubscriptionManager::isRelayLoadMore))
        assertFalse("the author feeds' pages are not these", FeedSubscriptionManager.isRelayLoadMore("loadmore"))
    }

    // ---- helpers ----------------------------------------------------------------

    private fun post(at: Long) =
        NostrEvent.create(cook.privkey, cook.pubkey, 1, "made-up food post $at", listOf(listOf("t", "foodstr")), at)

    /** [type] is the feed on screen, showing [newest]. */
    private fun show(type: FeedType, newest: NostrEvent) {
        get<MutableStateFlow<FeedType>>("_feedType").value = type
        repo.addHashtagFeedEvent(newest)
        until("the newest post is shown") { repo.relayFeed.value == listOf(newest) }
    }

    private fun startOlderPage(): Job = onMain {
        manager.loadMore()
        get<Job>("loadMoreJob")
    }

    private fun loadOlderPage() = startOlderPage().let { job ->
        until("the page ends") { !job.isActive }
        // Longer than posts take to get on screen.
        Thread.sleep(300)
    }

    /** The name of every request for an older page, in the order they arrived. */
    private fun pageRequests() = relays.requests.map { it.second }.filter { it.startsWith("relay-loadmore") }

    @Suppress("UNCHECKED_CAST")
    private fun ended(subId: String) {
        val signals = RelayPool::class.java.getDeclaredField("_eoseSignals").apply { isAccessible = true }.get(relays.pool)
        (signals as MutableSharedFlow<String>).tryEmit(subId)
    }

    /** Both relays say once more that they sent all of [subId], to whoever still reads that name. */
    private fun endedAgain(subId: String) {
        val watched = RelayPool::class.java.getDeclaredField("watched").apply { isAccessible = true }.get(relays.pool)
        @Suppress("UNCHECKED_CAST")
        val reader = (watched as Map<String, Channel<RelayPool.RelayAnswer>>)[subId] ?: return
        for (url in PostRelays.HASHTAGS) reader.trySend(RelayPool.RelayAnswer(url, event = null))
    }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(20_000) { while (!check()) delay(20) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }

    private fun <T> onMain(block: () -> T): T = runBlocking { withContext(main) { block() } }

    @Suppress("UNCHECKED_CAST")
    private fun <T> get(name: String): T =
        FeedSubscriptionManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(manager) as T

    private fun call(name: String) {
        FeedSubscriptionManager::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(manager)
    }

    /** The app's own manager. Paging uses only the parts named here, so the rest is left empty. */
    private fun manager(): FeedSubscriptionManager {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val constructor = FeedSubscriptionManager::class.java.constructors.single { c -> c.parameterTypes.none { it == Int::class.java } }
        val args = constructor.parameterTypes.map { p ->
            when (p) {
                RelayPool::class.java -> relays.pool
                KeyRepository::class.java -> KeyRepository(FakeSharedPreferences()) { app.getSharedPreferences(it, 0) }
                RelayHealthTracker::class.java -> RelayHealthTracker(app, null)
                SubscriptionManager::class.java -> SubscriptionManager(relays.pool)
                EventRepository::class.java -> repo
                CoroutineScope::class.java -> scope
                CoroutineContext::class.java -> main
                SharedPreferences::class.java -> FakeSharedPreferences()
                String::class.java -> null
                else -> type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, p)
            }
        }
        val made = constructor.newInstance(*args.toTypedArray()) as FeedSubscriptionManager
        set(made, "postReader", PostReader(relays.pool, timeoutMs = 2_000))
        // Reactions and zaps for new posts need the parts left empty, so none are asked for here.
        set(made, "engagedEventIds", object : LinkedHashSet<String>() { override fun add(element: String) = false })
        return made
    }

    private fun set(on: FeedSubscriptionManager, name: String, value: Any) =
        FeedSubscriptionManager::class.java.getDeclaredField(name).apply { isAccessible = true }.set(on, value)
}
