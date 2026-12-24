package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.RecipeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Issue #438: a link's own relay gets time to answer, and a link that was still loading when
 * the app was left is asked for again. All events are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkRelayTest {
    private val cook = "cd".repeat(32)
    private val linkHost = "link.example.com"
    private val linkRelay = "wss://$linkHost"
    private val topHost = "top.example.com"
    private val topRelay = "wss://$topHost"

    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getFilesDir(): File = dir
    }
    private val dir: File = kotlin.io.path.createTempDirectory("link-relay").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relays = FakeRelays()
    private val pool = relays.pool
    private val events = EventRepository()
    private val subs = SubscriptionManager(pool)
    private val recipes = RecipeRepository(pool, events, subs, scope)
    private val vm = ArticleViewModel()

    @Before
    fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        events.metadataFetcher = MetadataFetcher(
            pool, relays.outboxRouter(), subs, ProfileRepository(app), events, scope, Dispatchers.Default,
        ).apply { quoteRelayProvider = { listOf(topRelay) } }
        // The app keeps whatever these requests bring in.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pool.relayEvents.collect { if (it.subscriptionId.startsWith("addr-")) events.cacheEvent(it.event) }
        }
    }

    @After
    fun down() {
        vm.viewModelScope.cancel()
        scope.cancel()
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private val article = NostrEvent.createUnsigned(
        cook, 30023, "How I learned to cook.", listOf(listOf("d", "pasta"), listOf("title", "Pasta")),
    ).withSignature("0".repeat(128))

    private fun open() = vm.loadArticle(30023, cook, "pasta", events, recipes, pool, listOf(linkRelay))

    private fun asked(host: String) = relays.requests.count { it.first == host && it.second.startsWith("addr-") }

    private fun until(what: String, ms: Long = 10_000, check: () -> Boolean) = runBlocking {
        val end = System.nanoTime() + ms * 1_000_000
        while (!check()) {
            assertTrue(what, System.nanoTime() < end)
            delay(20)
        }
    }

    /** Answers a request that the made-up relay left open, as a slow relay would. */
    private fun answerLate(host: String) {
        relays.events += host to article
        relays.modes[host] = FakeRelays.Mode.ANSWERS
        relays.answerOpen(host)
    }

    @Test
    fun relayInTheLink_isAsked() {
        relays.events += linkHost to article
        open()
        assertEquals(article, runBlocking { withTimeout(10_000) { vm.article.first { it != null } } })
    }

    @Test
    fun anotherRelayDoneFirst_leavesTheLinksRelayTimeToAnswer() {
        relays.modes[linkHost] = FakeRelays.Mode.SILENT
        open()
        until("both asked") { asked(linkHost) > 0 && asked(topHost) > 0 }
        until("the relay that is done is closed") { relays.closed.any { it.first == topHost && it.second.startsWith("addr-") } }
        Thread.sleep(500)
        assertFalse("the link's relay was cut off", relays.closed.any { it.first == linkHost && it.second.startsWith("addr-") })

        answerLate(linkHost)
        assertEquals(article, runBlocking { withTimeout(5_000) { vm.article.first { it != null } } })
        until("closed once it came", 3_000) { relays.closed.any { it.first == linkHost && it.second.startsWith("addr-") } }
    }

    @Test
    fun linksRelayThatNeverAnswers_isClosedInTime() {
        relays.modes[linkHost] = FakeRelays.Mode.SILENT
        open()
        until("closed after its time is up", 12_000) {
            relays.closed.any { it.first == linkHost && it.second.startsWith("addr-") }
        }
    }

    @Test
    fun comingBackWhileLoading_asksAgain() {
        relays.all = FakeRelays.Mode.SILENT
        open()
        until("asked") { asked(linkHost) > 0 }

        relays.events += linkHost to article
        relays.all = FakeRelays.Mode.ANSWERS
        pool.reconnectAll()
        assertEquals(article, runBlocking { withTimeout(6_000) { vm.article.first { it != null } } })
    }

    @Test
    fun comingBackAfterItGaveUp_asksAgain() {
        open()
        runBlocking { withTimeout(20_000) { vm.isLoading.first { !it } } }
        assertNull(vm.article.value)

        relays.events += linkHost to article
        pool.forceReconnectAll()
        assertEquals(article, runBlocking { withTimeout(6_000) { vm.article.first { it != null } } })
        assertFalse(vm.isLoading.value)
    }
}
