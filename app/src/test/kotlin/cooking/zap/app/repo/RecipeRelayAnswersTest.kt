package cooking.zap.app.repo

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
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
    private val cook = "cd".repeat(32)
    private val slowHost = "relay.noswhere.com"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relays = FakeRelays()
    private val recipes = RecipeRepository(relays.pool, EventRepository(), SubscriptionManager(relays.pool), scope)

    @After
    fun down() {
        scope.cancel()
        relays.close()
    }

    private val recipe = NostrEvent.createUnsigned(
        cook, 30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
        listOf(listOf("d", "pasta"), listOf("title", "Pasta"), listOf("t", "zapcooking")),
    ).withSignature("0".repeat(128))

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
