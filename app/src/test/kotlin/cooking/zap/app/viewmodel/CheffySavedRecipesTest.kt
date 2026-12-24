package cooking.zap.app.viewmodel

import cooking.zap.app.mealplan.MealPlanCandidates
import cooking.zap.app.mealplan.MealPlanGeneration.RecipeSource
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MealPlanCandidateSource
import cooking.zap.app.repo.RecipeBookmarkRepository
import cooking.zap.app.repo.RecipeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plan with Cheffy on saved recipes, through the real repositories and relay pool. */
class CheffySavedRecipesTest {
    private val keys = Keys.generate()
    private val me = keys.pubkey.toHex()
    private val cook = "cd".repeat(32)
    private val slowHost = "relay.noswhere.com"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relays = FakeRelays()
    private val subs = SubscriptionManager(relays.pool)
    private val events = EventRepository()
    private val bookmarks = RecipeBookmarkRepository(
        relayPool = relays.pool, outboxRouter = relays.outboxRouter(), eventRepo = events,
        subManager = subs, scope = scope, userPubkeyProvider = { me }, signerProvider = { null },
    )
    private val recipes = RecipeRepository(relays.pool, events, subs, scope)
    private val candidates = MealPlanCandidateSource(recipes, events, bookmarks, relays.pool, subs, scope)

    @After
    fun down() {
        scope.cancel()
        relays.close()
    }

    private fun coord(dTag: String) = "30023:$cook:$dTag"

    private fun recipe(dTag: String, title: String = "Pasta", at: Long = 1_000) = NostrEvent.createUnsigned(
        cook, 30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
        listOf(listOf("d", dTag), listOf("title", title), listOf("t", "zapcooking"), listOf("t", "dinner")), at,
    ).withSignature("0".repeat(128))

    private fun savedList(vararg dTags: String, at: Long = 1_000) = NostrEvent.create(
        keys.privkey, keys.pubkey, 30001, "",
        listOf(listOf("d", RecipeBookmarkRepository.DEFAULT_LIST_DTAG)) + dTags.map { listOf("a", coord(it)) }, at,
    )

    // ---- 1. How long saved recipes take (issue #356) -------------------------

    private suspend fun loadSaved(): MealPlanCandidates.Discovery =
        withTimeout(110_000) { candidates.collect(RecipeSource.SAVED, me, Int.MAX_VALUE) }

    /** 8 rounds of 8 lookups, and each gives the silent relay 2 seconds after the recipe came. */
    @Test
    fun sixtyFourRecipes_dontWaitTheFullTimeForASilentRelay() = runBlocking {
        val dTags = (1..64).map { "r$it" }
        dTags.forEach { relays.events += "*" to recipe(it) }
        relays.modes[slowHost] = Mode.SILENT
        bookmarks.applyEvent(savedList(*dTags.toTypedArray()))

        val start = System.nanoTime()
        val found = loadSaved()
        val took = "took %.1f seconds".format((System.nanoTime() - start) / 1e9)
        println("64 saved recipes with one silent relay $took")
        assertEquals(dTags.map(::coord), found.candidates.map { it.a })
        assertTrue(took, System.nanoTime() - start < 26_000_000_000)
    }

    /** [slowHost] answers only [afterMs] after it was asked for [requests] recipes. */
    private fun loadWithSlowRelay(requests: Int, afterMs: Long): MealPlanCandidates.Discovery = runBlocking {
        relays.modes[slowHost] = Mode.SILENT
        val found = async(Dispatchers.Default) { loadSaved() }
        withTimeout(5_000) { while (relays.requests.count { it.first == slowHost } < requests) delay(20) }
        delay(afterMs)
        relays.modes[slowHost] = Mode.ANSWERS
        relays.answerOpen(slowHost)
        found.await()
    }

    @Test
    fun newerCopy_withinTheTwoSeconds_isUsed() {
        relays.events += "nos.lol" to recipe("pasta", title = "Old")
        relays.events += slowHost to recipe("pasta", title = "New", at = 2_000)
        bookmarks.applyEvent(savedList("pasta"))
        assertEquals(listOf("New"), loadWithSlowRelay(requests = 1, afterMs = 1_000).candidates.map { it.title })
    }

    /** By then the other relays are done, and the other recipe came long ago. */
    @Test
    fun recipeOnlyASlowRelayHas_isntLost() {
        relays.events += "nos.lol" to recipe("pasta")
        relays.events += slowHost to recipe("soup")
        bookmarks.applyEvent(savedList("pasta", "soup"))
        val found = loadWithSlowRelay(requests = 2, afterMs = 5_000)
        assertEquals(listOf(coord("pasta"), coord("soup")), found.candidates.map { it.a })
    }
}
