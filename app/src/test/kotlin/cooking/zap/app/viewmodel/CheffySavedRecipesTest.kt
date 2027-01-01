package cooking.zap.app.viewmodel

import cooking.zap.app.api.MealPlanResult
import cooking.zap.app.mealplan.MealPlanCandidates
import cooking.zap.app.mealplan.MealPlanGeneration.RecipeSource
import cooking.zap.app.mealplan.Schema
import cooking.zap.app.mealplan.SlotEligibility
import cooking.zap.app.nostr.FakeNip98Signer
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Plan with Cheffy on saved recipes, through the real repositories and relay pool. */
@OptIn(ExperimentalCoroutinesApi::class)
class CheffySavedRecipesTest {
    private val ownWork = OwnWork(this)
    private val keys = Keys.generate()
    private val me = keys.pubkey.toHex()
    private val cookKeys = Keys.generate()
    private val cook = cookKeys.pubkey.toHex()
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

    @Before
    fun up() {
        // Not a test dispatcher: its clock stands still, so no timeout would ever end.
        Dispatchers.setMain(Dispatchers.Default)
    }

    @After
    fun down() {
        ownWork.of("scope", scope)
        ownWork.cancel()
        relays.close()
        ownWork.endThenResetMain()
    }

    private fun coord(dTag: String) = "30023:$cook:$dTag"

    private fun recipe(dTag: String, title: String = "Pasta", at: Long = 1_000) = NostrEvent.create(
        cookKeys.privkey, cookKeys.pubkey, 30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
        listOf(listOf("d", dTag), listOf("title", title), listOf("t", "zapcooking"), listOf("t", "dinner")), at,
    )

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

    // ---- 2. No match, with a list that came only from the phone (issue #357) --

    private val none = SlotEligibility.noEligibleRecipesMessage(listOf("dinner"))

    /** Plans dinners without pasta. Returns the recipes it would send, or else the message it shows. */
    private fun planWithoutPasta(): Pair<List<String>, String> = runBlocking {
        val cheffy = ownWork.of(CheffyPlanViewModel())
        cheffy.open("2026-W29", signedIn = true, readOnly = false)
        cheffy.setSource(RecipeSource.SAVED)
        cheffy.setExcludeText("pasta")
        var sent = emptyList<String>()
        withTimeout(60_000) {
            cheffy.generateOnce(
                plan = Schema.createEmptyMealPlan("2026-W29"),
                pubkey = me,
                signer = FakeNip98Signer(me),
                discover = { source, pubkey -> candidates.collect(source, pubkey, Int.MAX_VALUE) },
                request = { request, _, _ ->
                    sent = request.candidates.map { it.a }
                    MealPlanResult.Ok(emptyList())
                },
            )
        }
        cheffy.cancelInFlight()
        sent to if (sent.isEmpty()) cheffy.state.value.message else ""
    }

    private fun listRequests() = relays.requests.filter { it.second.startsWith("recipe-bookmarks-") }.map { it.second }.toSet().size

    private val soup get() = NostrEvent.create(
        cookKeys.privkey, cookKeys.pubkey, 30023, "## Ingredients\n- leek\n\n## Directions\n1. Boil.",
        listOf(listOf("d", "soup"), listOf("title", "Leek soup"), listOf("t", "zapcooking"), listOf("t", "dinner")), 1_000,
    )

    @Test
    fun emptyListOnThePhone_noConnection_saysNotLoaded() {
        bookmarks.applyEvent(savedList())
        relays.all = Mode.SILENT
        assertEquals(emptyList<String>() to CheffyPlanViewModel.RECIPES_NOT_LOADED_LINE, planWithoutPasta())
    }

    @Test
    fun recipesOnThePhoneDontFit_noConnection_saysNotLoaded() {
        bookmarks.applyEvent(savedList("pasta"))
        events.cacheEvent(recipe("pasta"))
        relays.all = Mode.DOWN
        assertEquals(emptyList<String>() to CheffyPlanViewModel.RECIPES_NOT_LOADED_LINE, planWithoutPasta())
    }

    @Test
    fun relayHasANewerList_itsRecipesAreUsed() {
        relays.events += "*" to savedList("pasta", "soup", at = 2_000)
        relays.events += "*" to soup
        bookmarks.applyEvent(savedList("pasta"))
        events.cacheEvent(recipe("pasta"))
        assertEquals(listOf(coord("soup")) to "", planWithoutPasta())
    }

    @Test
    fun relaysHaveTheSameList_saysNoneFit_andAsksOnlyOnce() {
        bookmarks.applyEvent(savedList("pasta"))
        relays.events += "*" to savedList("pasta")
        events.cacheEvent(recipe("pasta"))
        repeat(2) { assertEquals(emptyList<String>() to none, planWithoutPasta()) }
        assertEquals(1, listRequests())
    }

    @Test
    fun recipesOnThePhoneFit_doesntAskForTheList() {
        bookmarks.applyEvent(savedList("soup"))
        events.cacheEvent(soup)
        relays.all = Mode.SILENT
        assertEquals(listOf(coord("soup")) to "", planWithoutPasta())
        assertEquals(0, listRequests())
    }

    // ---- Explore recipes, with an account held out of discovery ----

    /** 200 of theirs are newest. Others' older ones are found, and a saved one of theirs stays. */
    @Test
    fun explore_leavesOutTheHeldOutAccount_butASavedOneStays() = runBlocking {
        val other = Keys.generate()
        val holdOut = MealPlanCandidateSource(recipes, events, bookmarks, relays.pool, subs, scope, isHeldOut = { it == cook })
        repeat(200) { relays.events += "*" to recipe("theirs$it", at = 5_000L + it) }
        repeat(3) {
            relays.events += "*" to NostrEvent.create(
                other.privkey, other.pubkey, 30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
                listOf(listOf("d", "o$it"), listOf("title", "Soup"), listOf("t", "zapcooking")), 1_000L + it,
            )
        }
        relays.pages = true
        suspend fun found(source: RecipeSource) =
            withTimeout(60_000) { holdOut.collect(source, me, Int.MAX_VALUE) }.candidates.map { it.a }
        val others = (2 downTo 0).map { "30023:${other.pubkey.toHex()}:o$it" }
        assertEquals(others, found(RecipeSource.EXPLORE))
        bookmarks.applyEvent(savedList("theirs7"))
        assertEquals(listOf(coord("theirs7")), found(RecipeSource.SAVED))
    }
}
