package cooking.zap.app.viewmodel

import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeDiscoveryHoldOut
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.RecipeFeedCoverage
import cooking.zap.app.repo.RecipeFeedStore
import cooking.zap.app.repo.RecipeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.ConcurrentHashMap

/**
 * The account held out of recipe discovery, with the screens on the real page loader and relay
 * pool. It fills whole pages here. They count, so nothing behind them is skipped or taken for the end.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecipeHoldOutPagesTest {
    @get:Rule val limit: Timeout = Timeout.seconds(90)

    private val heldOut = RecipeDiscoveryHoldOut.PUBKEYS.single()
    private val relays = FakeRelays()
    private val scopes = ArrayList<CoroutineScope>()

    /** What stays on the phone between launches. */
    private val phone = object : RecipeFeedStore {
        val events = ConcurrentHashMap<String, NostrEvent>()
        override fun recipes(limit: Int) = events.values.sortedByDescending { it.created_at }.take(limit)
        override fun store(events: List<NostrEvent>) = events.forEach { this.events[it.id] = it }
        @Volatile override var coverage = RecipeFeedCoverage()
        @Volatile override var prunedBefore = 0L
    }

    @Before fun up() = Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))

    @After
    fun down() {
        scopes.forEach { it.cancel() }
        relays.close()
        Dispatchers.resetMain()
        assertEquals("shown for a moment", emptySet<String>(), shownOfTheirs)
    }

    /** One in twenty is by someone else, each by another cook. */
    private fun isOthers(index: Int) = index % 20 == 19

    private fun relayHolds(indexes: IntRange) {
        relays.events.clear()
        relays.events += indexes.map { index ->
            "nos.lol" to NostrEvent.createUnsigned(
                if (isOthers(index)) "%064x".format(index + 1) else heldOut, 30023,
                "## Ingredients\n\n- flour\n\n## Directions\n\n1. Mix.",
                listOf(listOf("d", "r$index"), listOf("title", "Recipe $index"), listOf("t", "zapcooking"), listOf("t", "zapcooking-dinner")),
                1_000_000L - index,
            ).withSignature("0".repeat(128))
        }
    }

    private fun others(indexes: IntRange) = indexes.filter(::isOthers).map { "r$it" }.toSet()

    /** Nobody but that account can sign its recipes, so everything passes the check here. */
    private fun launchApp(): RecipeRepository {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        return RecipeRepository(
            relays.pool, EventRepository(), SubscriptionManager(relays.pool), scope, store = phone,
            now = { 2_000_000L }, isGenuine = { true },
        )
    }

    private suspend fun until(what: String, ready: () -> Boolean) =
        withTimeoutOrNull(30_000) { while (!ready()) delay(20) } ?: throw AssertionError("never happened: $what")

    private fun List<RecipeParser.Recipe>.names() = map { it.dTag }.toSet()

    /** Every list a screen showed is looked at, also one that is replaced right away. */
    private val shownOfTheirs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun watch(shown: StateFlow<List<RecipeParser.Recipe>>) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scopes += it }
        scope.launch { shown.collect { list -> list.filter { it.author == heldOut }.forEach { shownOfTheirs += it.dTag } } }
    }

    private suspend fun RecipeFeedViewModel.open(repo: RecipeRepository) {
        scopes += viewModelScope
        watch(recipes)
        withContext(Dispatchers.Main) { load(repo) }
        until("opened") { !isLoading.value && !repo.isFilling.value && !repo.isLoadingMore.value && recipes.value.isNotEmpty() }
    }

    private suspend fun RecipeFeedViewModel.scrollToTheEnd() {
        until("the end, with ${recipes.value.size}") {
            runBlocking { withContext(Dispatchers.Main) { onVisible(0, recipes.value.lastIndex) } }
            exhausted.value && !isLoadingMore.value
        }
        delay(600) // The last ones are placed a moment later.
    }

    @Test
    fun firstLoadAndOlderPages_fillTheScreenFromOthers_andSkipNobody() = runBlocking {
        relayHolds(0 until 700)
        val repo = launchApp()
        val vm = RecipeFeedViewModel()
        vm.open(repo)
        until("a full first block, not ${vm.recipes.value.size}") { vm.recipes.value.size >= RecipeFeedSpread.BLOCK }
        assertFalse("there's more", vm.exhausted.value)
        assertTrue("theirs were counted", repo.recipes.value.count { it.author == heldOut } > 300)
        vm.scrollToTheEnd()
        assertEquals(others(0 until 700), vm.recipes.value.names())
        assertEquals(700, repo.recipes.value.size)
    }

    @Test
    fun fillingAGap_skipsNobody() = runBlocking {
        relayHolds(400 until 500)
        RecipeFeedViewModel().apply {
            open(launchApp())
            scrollToTheEnd()
        }
        scopes.forEach { it.cancel() }
        relays.appRestarted()

        // 400 newer ones since: the newest page, and a gap of three pages down to the stored ones.
        relayHolds(0 until 500)
        val repo = launchApp()
        val vm = RecipeFeedViewModel()
        vm.open(repo)
        until("the gap is filled, not ${repo.recipes.value.size}") { repo.recipes.value.size == 500 }
        assertTrue("by filling", relays.requests.any { it.second.startsWith("recipe-fill") })
        vm.scrollToTheEnd()
        assertEquals(others(0 until 500), vm.recipes.value.names())
    }

    @Test
    fun aTagsPages_fillTheScreenFromOthers_andSkipNobody() = runBlocking {
        relayHolds(0 until 700)
        relays.pages = true
        val repo = launchApp()
        repo.preloadCatalog(maxPages = 0)
        val vm = RecipeTagFeedViewModel()
        scopes += vm.viewModelScope
        watch(vm.recipes)
        withContext(Dispatchers.Main) { vm.load("dinner", repo) }
        until("a full screen, not ${vm.recipes.value.size}") { vm.recipes.value.size >= RecipeTagFeedViewModel.FIRST_CARDS }
        assertFalse("there's more", vm.exhausted.value)
        until("the end") {
            runBlocking { withContext(Dispatchers.Main) { vm.loadMore() } }
            vm.exhausted.value
        }
        assertEquals(others(0 until 700), vm.recipes.value.names())
        assertEquals(700, repo.tagRecipes.value.size)
    }
}
