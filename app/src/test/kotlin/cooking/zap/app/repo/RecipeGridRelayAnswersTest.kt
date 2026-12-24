package cooking.zap.app.repo

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #480: the recipe grid, a tag's recipes and the fill before a search only stop at the end
 * of the recipes when every relay said so, not when one relay said it twice. The app's real
 * relay pool against made-up relays and events.
 */
class RecipeGridRelayAnswersTest {
    private val cook = "cd".repeat(32)
    private val slowHost = "relay.noswhere.com"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relays = FakeRelays().apply { pages = true }
    private val recipes = RecipeRepository(relays.pool, EventRepository(), SubscriptionManager(relays.pool), scope)

    @After
    fun down() {
        scope.cancel()
        relays.close()
    }

    private fun recipe(name: String, createdAt: Long) = NostrEvent.createUnsigned(
        cook, 30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
        listOf(listOf("d", name), listOf("title", name), listOf("t", "zapcooking"), listOf("t", "zapcooking-dinner")),
        createdAt,
    ).withSignature("0".repeat(128))

    private val older = recipe("older", 1_000)

    private fun hasOlder() = recipes.recipes.value.any { it.dTag == "older" } ||
        recipes.tagRecipes.value.any { it.dTag == "older" }

    private suspend fun until(what: String, ready: () -> Boolean) =
        withTimeoutOrNull(12_000) { while (!ready()) delay(20) } ?: throw AssertionError("never happened: $what")

    /** The newest recipe is on every relay, and shown. */
    private suspend fun openGrid() {
        relays.events += "*" to recipe("newest", 2_000)
        recipes.loadFeed()
        until("grid opened") { !recipes.isLoading.value && recipes.recipes.value.size == 1 }
    }

    private suspend fun openTag() {
        // A tag starts the fill too, which would race it for the same recipes. Not what's tested here.
        recipes.preloadCatalog(maxPages = 0)
        // Its own recipe: the pool passes on each one only once.
        relays.events += "*" to recipe("newest-tagged", 2_100)
        recipes.loadTagFeed("dinner")
        until("tag opened") { !recipes.isTagLoading.value && recipes.tagRecipes.value.size == 1 }
    }

    /** Only [slowHost] has the older recipe, and it answers well after the others said they're done. */
    private suspend fun slowRelayStillCounts(name: String, start: () -> Unit) {
        relays.modes[slowHost] = FakeRelays.Mode.SILENT
        start()
        until("slow relay asked") { relays.requests.any { it.first == slowHost && it.second.startsWith(name) } }
        delay(2_000)
        relays.events += slowHost to older
        relays.modes[slowHost] = FakeRelays.Mode.ANSWERS
        relays.answerOpen(slowHost, name)
        withTimeoutOrNull(3_000) { while (!hasOlder()) delay(20) }
        assertTrue("the slow relay's recipe is missing", hasOlder())
    }

    @Test
    fun grid_relaysDoneTwice_dontEndItEarly() = runBlocking {
        openGrid()
        relays.endsTwice = true
        slowRelayStillCounts("recipe-more-") { recipes.loadMore() }
        assertFalse(recipes.exhausted.value)
    }

    @Test
    fun tag_relaysDoneTwice_dontEndItEarly() = runBlocking {
        openTag()
        relays.endsTwice = true
        slowRelayStillCounts("recipe-tag-more-") { recipes.loadMoreTagFeed() }
        assertFalse(recipes.tagExhausted.value)
    }

    @Test
    fun fill_relaysDoneTwice_dontEndItEarly() = runBlocking {
        relays.endsTwice = true
        slowRelayStillCounts("recipe-preload-") { recipes.preloadCatalog() }
    }

    /** Nothing made up about the double "done" here: the pool asks twice while a relay connects. */
    @Test
    fun fill_relaysStillConnecting_dontEndItEarly() = runBlocking {
        relays.connectMs = 300
        slowRelayStillCounts("recipe-preload-") { recipes.preloadCatalog() }
    }

    @Test
    fun grid_relaysConnectingAgain_dontEndItEarly() = runBlocking {
        openGrid()
        relays.requests.map { it.first }.distinct().forEach { relays.pool.disconnectRelay("wss://$it") }
        relays.connectMs = 300
        slowRelayStillCounts("recipe-more-") { recipes.loadMore() }
        assertFalse(recipes.exhausted.value)
    }

    /** "Try later" isn't "no more recipes". */
    @Test
    fun grid_refusal_isntTheEnd() = runBlocking {
        openGrid()
        relays.endsTwice = true
        relays.modes[slowHost] = FakeRelays.Mode.REFUSES
        recipes.loadMore()
        until("page ended") { !recipes.isLoadingMore.value }
        assertFalse(recipes.exhausted.value)
    }

    @Test
    fun tag_refusal_isntTheEnd() = runBlocking {
        openTag()
        relays.endsTwice = true
        relays.modes[slowHost] = FakeRelays.Mode.REFUSES
        recipes.loadMoreTagFeed()
        until("page ended") { !recipes.isTagLoadingMore.value }
        assertFalse(recipes.tagExhausted.value)
    }

    @Test
    fun everyRelayDone_isTheEnd() = runBlocking {
        openGrid()
        recipes.loadMore()
        withTimeout(6_000) { while (!recipes.exhausted.value) delay(20) }
        openTag()
        recipes.loadMoreTagFeed()
        withTimeout(6_000) { while (!recipes.tagExhausted.value) delay(20) }
    }

    /** A relay that never answers holds a page up for 8 seconds, as before, and isn't the end. */
    @Test
    fun silentRelay_endsThePageInTime() = runBlocking {
        openGrid()
        relays.modes[slowHost] = FakeRelays.Mode.SILENT
        recipes.loadMore()
        withTimeout(9_500) { while (recipes.isLoadingMore.value) delay(20) }
        assertFalse(recipes.exhausted.value)
    }
}
