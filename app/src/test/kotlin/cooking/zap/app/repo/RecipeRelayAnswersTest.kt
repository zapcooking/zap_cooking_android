package cooking.zap.app.repo

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/**
 * Issue #474: looking up one recipe waits for every relay it asked, also when another relay
 * says it's done twice. The app's real relay pool against made-up relays and events.
 */
class RecipeRelayAnswersTest {
    private val cookKeys = Keys.generate()
    private val cook = cookKeys.pubkey.toHex()
    private val slowHost = "relay.noswhere.com"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relays = FakeRelays()
    private val events = EventRepository()
    private val recipes = RecipeRepository(relays.pool, events, SubscriptionManager(relays.pool), scope)

    @After
    fun down() {
        scope.cancel()
        relays.close()
    }

    private val tags = listOf(listOf("d", "pasta"), listOf("title", "Pasta"), listOf("t", "zapcooking"))
    private val recipe = NostrEvent.create(
        cookKeys.privkey, cookKeys.pubkey, 30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.", tags, 1_000,
    )

    /** Newer, and at the same address, but the cook never signed it. */
    private val bad = NostrEvent.createUnsigned(
        cook, 30023, "## Ingredients\n- sand\n\n## Directions\n1. Boil.", tags, 2_000,
    ).withSignature("0".repeat(128))

    private suspend fun byLink() = recipes.requestRecipe(cook, "pasta")?.id
    private suspend fun byAddress() = recipes.requestRecipeEventByCoordinate(30023, cook, "pasta")?.id

    /** Only [slowHost] has the recipe, and it answers well after all the others are done. */
    private fun found(before: suspend () -> Unit = {}, lookUp: suspend () -> Any?): Any? = runBlocking {
        relays.modes[slowHost] = FakeRelays.Mode.SILENT
        before()
        val result = scope.async { lookUp() }
        withTimeout(5_000) { while (relays.requests.none { it.first == slowHost }) delay(20) }
        // Longer than the two seconds a lookup waits for stragglers once it has every answer.
        delay(2_800)
        relays.events += slowHost to recipe
        relays.modes[slowHost] = FakeRelays.Mode.ANSWERS
        relays.answerOpen(slowHost)
        withTimeout(12_000) { result.await() }
    }

    @Test
    fun relaysDoneTwice_dontEndALinksLookupEarly() {
        relays.endsTwice = true
        assertNotNull(found { recipes.requestRecipe(cook, "pasta") })
    }

    @Test
    fun relaysDoneTwice_dontEndASavedRecipesLookupEarly() {
        relays.endsTwice = true
        assertNotNull(found { recipes.requestRecipeEventByCoordinate(30023, cook, "pasta") })
    }

    /** The second lookup's requests wait in line on relays the first one is still connecting to. */
    @Test
    fun relaysAnotherLookupIsConnectingTo_areWaitedForToo() {
        relays.connectMs = 500
        val first: suspend () -> Unit = {
            scope.async { recipes.requestRecipe(cook, "soup") }
            delay(100)
        }
        assertNotNull(found(first) { recipes.requestRecipe(cook, "pasta") })
    }

    private fun lookUpInTime(): Any? {
        val start = System.nanoTime()
        val result = runBlocking { recipes.requestRecipe(cook, "pasta") }
        assertTrue("waited for its time limit", (System.nanoTime() - start) / 1_000_000 < 6_000)
        return result
    }

    @Test
    fun everyRelayDone_endsTheLookup() {
        relays.endsTwice = true
        assertNull(lookUpInTime())
    }

    @Test
    fun relayThatRefuses_isntWaitedFor() {
        relays.modes[slowHost] = FakeRelays.Mode.REFUSES
        assertNull(lookUpInTime())
    }

    /** One relay that never answers must not hold up a recipe that another one sent. */
    @Test
    fun recipeThatCame_isntHeldUpByASilentRelay() {
        relays.events += "nos.lol" to recipe
        relays.modes[slowHost] = FakeRelays.Mode.SILENT
        assertNotNull(lookUpInTime())
    }

    // ---- ZC-SEC-127: only an event with a good signature counts ---------------

    @Test
    fun newerCopyWithABadSignature_theRealRecipeIsUsed() {
        relays.events += listOf("nos.lol" to bad, slowHost to recipe)
        assertEquals(recipe.id, runBlocking { byLink() })
        assertEquals(recipe.id, events.findAddressableEvent(30023, cook, "pasta")?.id)
    }

    @Test
    fun newerCopyWithABadSignature_theRealSavedRecipeIsUsed() {
        relays.events += listOf("nos.lol" to bad, slowHost to recipe)
        assertEquals(recipe.id, runBlocking { byAddress() })
        assertEquals(recipe.id, events.findAddressableEvent(30023, cook, "pasta")?.id)
    }

    @Test
    fun onlyACopyWithABadSignature_isNotFound() {
        relays.events += "*" to bad
        assertNull(runBlocking { byLink() })
        assertNull(runBlocking { byAddress() })
        assertNull(events.findAddressableEvent(30023, cook, "pasta"))
    }

    /** The bad one comes first, and the real one only after the time given to a newer version. */
    @Test
    fun copyWithABadSignature_doesntEndTheWaitForASlowRelay() {
        relays.events += "nos.lol" to bad
        assertEquals(recipe.id, found { byLink() })
    }

    @Test
    fun copyWithABadSignature_doesntEndTheWaitForASavedRecipe() {
        relays.events += "nos.lol" to bad
        assertEquals(recipe.id, found { byAddress() })
    }

    /** What the app keeps in memory comes from its router. */
    @Test
    fun badCopyInMemory_theRealRecipeBehindItIsUsed() = runBlocking {
        events.cacheEvent(bad)
        events.cacheEvent(recipe)
        assertEquals(recipe.id, byLink())
        assertEquals(recipe.id, byAddress())
        assertEquals("the recipe page's own event", recipe.id, recipes.findRecipeEvent(cook, "pasta")?.id)
        assertEquals("nothing had to be asked", emptyList<Pair<String, String>>(), relays.requests.toList())
    }

    @Test
    fun onlyABadCopyInMemory_theRealRecipeIsLookedUp() {
        events.cacheEvent(bad)
        relays.events += slowHost to recipe
        assertEquals(recipe.id, runBlocking { byAddress() })
        assertEquals(recipe.id, runBlocking { byLink() })
    }

    /** The check can be done before the router has got to the event. */
    @Test
    fun badCopyThatArrivesAfterItsRemoval_isntKept() = runBlocking {
        events.cacheEvent(recipe)
        events.removeBadCopy(bad)
        events.cacheEvent(bad)
        events.addEvent(bad)
        events.addRelayFeedEvent(bad)
        assertEquals(recipe.id, events.findAddressableEvent(30023, cook, "pasta")?.id)
        assertNull(events.getEvent(bad.id))
        assertEquals(recipe.id, byLink())
        assertEquals(recipe.id, byAddress())
    }

    @Test
    fun genuineEvent_isKeptAfterABadCopyWithItsId() {
        // Another signature, and the genuine one on other words.
        for (copy in listOf(recipe.withSignature("0".repeat(128)), recipe.copy(content = "made-up words"))) {
            for (keep in listOf<(NostrEvent) -> Unit>(events::cacheEvent, events::addEvent)) {
                events.cacheEvent(copy)
                events.removeBadCopy(copy)
                keep(copy)
                assertNull(events.getEvent(recipe.id))
                keep(recipe)
                assertEquals(recipe, events.getEvent(recipe.id))
                events.removeBadCopy(copy) // the same copy again, from another relay
                assertEquals(recipe, events.getEvent(recipe.id))
                events.removeEvent(recipe.id)
            }
        }
    }

    /** A busy phone: what a lookup starts in the background before it asks a relay begins 400 ms late. */
    private inner class StartsLate : CoroutineDispatcher() {
        private val first = AtomicBoolean(true)
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (first.getAndSet(false) && relays.requests.isEmpty()) {
                thread(isDaemon = true) { Thread.sleep(400); block.run() }
            } else {
                Dispatchers.Default.dispatch(context, block)
            }
        }
    }

    @Test
    fun copyWithABadSignature_isntInTheAuthorsRecipes() = runBlocking {
        relays.events += listOf("*" to bad, "*" to recipe)
        recipes.loadProfileAuthoredRecipes(cook)
        withTimeout(30_000) { recipes.isProfileAuthoredLoading.first { !it } }
        assertEquals(listOf(recipe.id), recipes.profileAuthoredRecipes.value.map { it.id })
    }

    /** The relays answer at once, so a lookup that asks before it listens misses the recipe. */
    private fun foundOnABusyPhone(lookUp: suspend (RecipeRepository) -> Any?): Any? {
        relays.events += "nos.lol" to recipe
        val busy = RecipeRepository(relays.pool, EventRepository(), SubscriptionManager(relays.pool), scope, StartsLate())
        return runBlocking { withTimeout(15_000) { lookUp(busy) } }
    }

    @Test
    fun aLinksLookup_listensBeforeItAsks() {
        assertNotNull(foundOnABusyPhone { it.requestRecipe(cook, "pasta") })
    }

    @Test
    fun aSavedRecipesLookup_listensBeforeItAsks() {
        assertNotNull(foundOnABusyPhone { it.requestRecipeEventByCoordinate(30023, cook, "pasta") })
    }
}
