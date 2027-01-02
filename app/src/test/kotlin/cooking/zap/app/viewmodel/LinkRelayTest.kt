package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    private val ownWork = OwnWork(this)
    private val cookKeys = Keys.generate()
    private val cook = cookKeys.pubkey.toHex()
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
        ownWork.of(vm)
        ownWork.of("scope", scope)
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private val article = NostrEvent.create(
        cookKeys.privkey, cookKeys.pubkey, 30023, "How I learned to cook.", listOf(listOf("d", "pasta"), listOf("title", "Pasta")),
    )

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
    fun copyWithABadSignature_doesntEndTheWaitForTheRealOne() {
        val bad = NostrEvent.createUnsigned(
            cook, 30023, "Something else.", article.tags, article.created_at + 100,
        ).withSignature("0".repeat(128))
        relays.events += topHost to bad
        relays.modes[linkHost] = FakeRelays.Mode.SILENT
        open()
        until("both asked") { asked(linkHost) > 0 && asked(topHost) > 0 }
        until("the relay that is done is closed") { relays.closed.any { it.first == topHost && it.second.startsWith("addr-") } }
        Thread.sleep(500)
        assertFalse("the link's relay was cut off", relays.closed.any { it.first == linkHost && it.second.startsWith("addr-") })
        assertNull(vm.article.value)

        events.removeBadCopy(bad) // the app does this once the pool has checked it
        answerLate(linkHost)
        assertEquals(article, runBlocking { withTimeout(5_000) { vm.article.first { it != null } } })
    }

    private val badCopy = NostrEvent.createUnsigned(
        cook, 30023, "Something else.", article.tags, article.created_at + 100,
    ).withSignature("0".repeat(128))

    private fun shown() = runBlocking { withTimeout(12_000) { vm.article.first { it != null } } }

    @Test
    fun badCopyInMemory_theRealArticleBehindItIsShown() {
        events.cacheEvent(badCopy)
        events.cacheEvent(article)
        open()
        assertEquals(article, shown())
    }

    @Test
    fun badCopyThatStaysInMemory_doesntHideTheRealArticleFromARelay() {
        events.cacheEvent(badCopy)
        relays.events += linkHost to article
        open()
        assertEquals(article, shown())
    }

    @Test
    fun badCopyThatArrivesAfterItsRemoval_isntShown() {
        events.removeBadCopy(badCopy)
        events.cacheEvent(badCopy)
        assertNull(events.getEvent(badCopy.id))
        events.cacheEvent(article)
        open()
        assertEquals(article, shown())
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
        until("loading ends") { !vm.isLoading.value } // a moment after the article is there
    }
}
