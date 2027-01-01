package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.RecipeFeedCoverage.Span
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Recipes between the newest page and the ones already on the phone are never
 * skipped, even when the app is closed while they load.
 *
 * Runs the real repository and relay pool against relays in this test.
 */
class RecipeFeedGapTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private val relays = FakeRelays()

    /** What stays on the phone between launches. */
    private class Phone : RecipeFeedStore {
        val events = ConcurrentHashMap<String, NostrEvent>()
        val writes = AtomicInteger()
        @Volatile var isFull = false
        override fun recipes(limit: Int) = events.values.sortedByDescending { it.created_at }.take(limit)
        override fun store(events: List<NostrEvent>) {
            check(!isFull) { "disk full" }
            events.forEach { this.events[it.id] = it }
            writes.incrementAndGet()
        }
        @Volatile override var coverage = RecipeFeedCoverage()
        @Volatile override var prunedBefore = 0L
    }

    private val phone = Phone()
    private var clock = 2_000_000L
    private val scopes = ArrayList<CoroutineScope>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        relays.close()
    }

    /** Really signed: the loader checks what relays send. */
    private fun recipe(index: Int, at: Long = 1_000_000L - index, isRecipe: Boolean = true) =
        signed.getOrPut(Triple(index, at, isRecipe)) {
            val cook = cooks[index % cooks.size]
            NostrEvent.create(
                privkey = cook.privkey,
                pubkey = cook.pubkey,
                kind = 30023,
                content = if (isRecipe) "## Ingredients\n\n- flour\n\n## Directions\n\n1. Mix." else "An article.",
                tags = listOf(listOf("d", "r$index"), listOf("t", "zapcooking"), listOf("title", "Recipe $index")),
                createdAt = at,
            )
        }

    /** The same id, but the words are someone else's. */
    private fun NostrEvent.tampered() = copy(content = content.replace("flour", "sawdust"))

    /** The same id, but not what the cook signed. */
    private fun NostrEvent.badCopy(at: Long = created_at) =
        copy(created_at = at, tags = tags.map { if (it[0] == "title") listOf("title", BAD_TITLE) else it })

    private fun relaysHold(indexes: Iterable<Int>, host: String = NOS) {
        relays.events.removeAll { it.first == host }
        relays.events.addAll(indexes.map { host to recipe(it) })
    }

    private fun launchApp(
        fillMs: Long = 20_000,
        olderMs: Long = 8_000,
        newestMs: Long = 10_000,
        processing: CoroutineContext = Dispatchers.Default,
        isGenuine: (NostrEvent) -> Boolean = NostrEvent::verifySignature,
    ): RecipeRepository {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        return RecipeRepository(
            relays.pool, EventRepository(), SubscriptionManager(relays.pool), scope, processing, store = phone,
            timeouts = RecipeRepository.FeedTimeouts(newestMs, olderMs, fillMs), now = { clock }, isGenuine = isGenuine,
        )
    }

    private fun closeApp() {
        scopes.removeAt(scopes.lastIndex).cancel()
        relays.appRestarted()
    }

    private suspend fun RecipeRepository.idle() = withTimeout(30_000) {
        while (isLoading.value || isRefreshing.value || isLoadingMore.value || isFilling.value) delay(5)
    }

    private suspend fun open(fillMs: Long = 20_000, olderMs: Long = 8_000, newestMs: Long = 10_000) =
        launchApp(fillMs, olderMs, newestMs).also { it.loadFeed(); it.idle() }

    private suspend fun RecipeRepository.loadToTheEnd() {
        var pages = 0
        while (!exhausted.value && pages++ < 40) {
            loadMore()
            idle()
        }
        assertTrue("never reached the end", exhausted.value)
    }

    private val RecipeRepository.indexes get() = recipes.value.map { it.dTag.drop(1).toInt() }.toSet()
    private val Phone.indexes get() = events.values.map { RecipeParser.dTag(it).drop(1).toInt() }.toSet()

    /** A phone that has fetched exactly these, down to the last. */
    private suspend fun phoneHas(indexes: IntRange) {
        relaysHold(indexes)
        open().loadToTheEnd()
        closeApp()
        assertEquals(indexes.toSet(), phone.indexes)
    }

    // ---- Nothing is skipped

    @Test
    fun firstLoadOverStoredRecipes_skipsNothing() = runBlocking {
        relaysHold(0 until 500)
        (250 until 400).forEach { phone.store(listOf(recipe(it))) }
        val repo = open()
        assertEquals((0 until 400).toSet(), repo.indexes.filter { it < 400 }.toSet())
        repo.loadToTheEnd()
        assertEquals((0 until 500).toSet(), repo.indexes)
    }

    @Test
    fun refreshOverNewRecipes_skipsNothing() = runBlocking {
        relaysHold(250 until 500)
        val repo = open()
        relaysHold(0 until 500)
        repo.refresh()
        repo.idle()
        repo.loadToTheEnd()
        assertEquals((0 until 500).toSet(), repo.indexes)
    }

    /** Stored by another screen, and painted. Load more still starts where the pages stopped. */
    @Test
    fun oldRecipeOpenedFromALink_doesNotMoveLoadMore() = runBlocking {
        relaysHold(0 until 500)
        val repo = open()
        phone.store(listOf(recipe(450)))
        repo.loadFeed()
        repo.idle()
        // Stored recipes are painted on their own.
        withTimeout(10_000) { repo.recipes.first { list -> list.any { it.dTag == "r450" } } }
        repo.loadToTheEnd()
        assertEquals((0 until 500).toSet(), repo.indexes)
    }

    @Test
    fun pageOfRecipesWeHad_isNotTheEnd() = runBlocking {
        relaysHold(0 until 500)
        val repo = open()
        (100 until 350).forEach { phone.store(listOf(recipe(it))) }
        repo.loadFeed()
        repo.idle()
        repo.loadMore()
        repo.idle()
        assertEquals(PageEnd.MOVED, repo.lastPage.value.end)
        assertFalse(repo.exhausted.value)
        repo.loadToTheEnd()
        assertEquals((0 until 500).toSet(), repo.indexes)
    }

    /** The pool drops events the app has seen before. These were seen by another search. */
    @Test
    fun recipesSeenElsewhere_stillCount() = runBlocking {
        relaysHold(0 until 300)
        val other = launchApp()
        other.loadTagFeed("italian", limit = 500)
        withTimeout(30_000) { other.isTagLoading.first { !it } }
        val repo = open()
        repo.loadToTheEnd()
        assertEquals((0 until 300).toSet(), repo.indexes)
    }

    /** Search loads the whole catalog, starting below what was fetched rather than what is stored. */
    @Test
    fun preloadCatalog_skipsNothing() = runBlocking {
        relaysHold(0 until 500)
        phone.store(listOf(recipe(450)))
        val repo = launchApp()
        repo.preloadCatalog()
        withTimeout(30_000) { while (phone.events.size < 500) delay(5) }
        assertEquals((0 until 500).toSet(), phone.indexes)
    }

    /** Search or a category opened before the Recipes tab. */
    @Test
    fun preloadCatalogFirst_getsTheNewestRecipes() = runBlocking {
        phoneHas(150 until 400)
        relaysHold(0 until 400)
        launchApp().preloadCatalog()
        withTimeout(30_000) { while (phone.events.size < 400) delay(5) }
        assertEquals((0 until 400).toSet(), phone.indexes)
    }

    // ---- What relays send

    /** The second relay's recipes are far apart, so its page reaches much further down. */
    @Test
    fun relaysStoppingAtDifferentDates_skipNothing() = runBlocking {
        relaysHold((0 until 600).filter { it % 4 != 0 })
        relaysHold((0 until 600).filter { it % 4 == 0 }, PRIMAL)
        val repo = open()
        repo.loadToTheEnd()
        assertEquals((0 until 600).toSet(), repo.indexes)
    }

    @Test
    fun pagesOfOtherArticles_areNotTheEnd() = runBlocking {
        relays.events.addAll((0 until 600).map { NOS to recipe(it, isRecipe = it < 80 || it >= 400) })
        val repo = open()
        repo.loadToTheEnd()
        assertEquals((0 until 80).toSet() + (400 until 600), repo.indexes)
    }

    @Test
    fun recipesInTheSameSecond_skipNothing() = runBlocking {
        relays.events.addAll((0 until 500).map { NOS to recipe(it, at = 1_000_000L - it / 7) })
        val repo = open()
        repo.loadToTheEnd()
        assertEquals((0 until 500).toSet(), repo.indexes)
    }

    /** Dated years ahead. It mustn't make everything since then look fetched. */
    @Test
    fun futureDatedRecipe_doesNotHideAGap() = runBlocking {
        phoneHas(300 until 400)
        val future = PRIMAL to recipe(5_000, at = 50_000_000)
        relays.events += future
        open()
        closeApp()
        relaysHold(0 until 400)
        assertEquals((0 until 400).toSet() + 5_000, open().indexes)
    }

    @Test
    fun noRelayAnswers_isNotCountedAsFetched() = runBlocking {
        phoneHas(250 until 400)
        relaysHold(0 until 400)
        relays.all = FakeRelays.Mode.REFUSES
        val offline = open()
        offline.loadMore()
        offline.idle()
        assertEquals(PageEnd.FAILED, offline.lastPage.value.end)
        assertEquals(150, offline.indexes.size)
        closeApp()
        relays.all = FakeRelays.Mode.ANSWERS
        assertEquals((0 until 400).toSet(), open().indexes)
    }

    /** The silent one may still have older recipes, so the next scroll asks again. */
    @Test
    fun nothingOlderWithASilentRelay_isNotTheEnd() = runBlocking {
        relaysHold(0 until 40)
        relays.modes[PRIMAL] = FakeRelays.Mode.SILENT
        val repo = open(olderMs = 500, newestMs = 500)
        repo.loadMore()
        repo.idle()
        assertEquals(PageEnd.NOTHING_OLDER, repo.lastPage.value.end)
        assertFalse(repo.exhausted.value)
    }

    /** It sends its newest 100 for every page. */
    @Test
    fun relayThatIgnoresUntil_doesNotHoldPagingBack() = runBlocking {
        relaysHold(0 until 500)
        relaysHold(0 until 100, PRIMAL)
        relays.modes[PRIMAL] = FakeRelays.Mode.IGNORES_UNTIL
        val repo = open()
        repeat(6) {
            repo.loadMore()
            repo.idle()
        }
        assertEquals((0 until 500).toSet(), repo.indexes)
    }

    // ---- Copies with a bad signature

    /** NOS sends the bad copy of each first, and only that relay has them. */
    @Test
    fun badCopyFirst_doesNotKeepTheGenuineOneOut() = runBlocking {
        relays.events.addAll((0 until 20).flatMap { listOf(NOS to recipe(it).tampered(), NOS to recipe(it)) })
        val repo = open()
        assertEquals((0 until 20).toSet(), repo.indexes)
        assertEquals((0 until 20).toSet(), phone.indexes)
        assertTrue("a bad copy was shown", repo.recipes.value.none { "sawdust" in it.content.toString() })
        assertTrue("a bad copy was saved", phone.events.values.all { it.verifySignature() })
    }

    /**
     * NOS has a bad copy in every page, and PRIMAL one very old recipe. NOS's page is full, but
     * looks short without that copy. Down to the very old one would then look fetched.
     */
    @Test
    fun fullPageWithABadCopy_skipsNothing() = runBlocking {
        relays.events.addAll((0 until 500).map { NOS to if (it % 50 == 25) recipe(it).tampered() else recipe(it) })
        relaysHold(listOf(VERY_OLD), PRIMAL)
        val repo = open()
        val genuine = (0 until 500).filter { it % 50 != 25 }.toSet() + VERY_OLD
        repo.loadToTheEnd()
        assertEquals(genuine, repo.indexes)
        assertEquals(genuine, phone.indexes)
    }

    /** The same while filling the gap down to stored recipes. */
    @Test
    fun fullPageWithABadCopy_inAFill_skipsNothing() = runBlocking {
        phoneHas(499..499)
        relays.events.clear()
        relays.events.addAll((0 until 500).map { NOS to if (it % 50 == 25) recipe(it).tampered() else recipe(it) })
        relaysHold(listOf(VERY_OLD), PRIMAL)
        open()
        assertEquals((0 until 500).filter { it % 50 != 25 }.toSet() + VERY_OLD, phone.indexes)
    }

    /** A date nobody signed says nothing about how far a page got. */
    @Test
    fun badCopyWithAnOldDate_doesNotHideAGap() = runBlocking {
        phoneHas(250 until 251)
        relaysHold(0 until 60)
        relays.events += NOS to recipe(61).copy(created_at = 1_000)
        open()
        assertTrue("fetched down to the made-up date", phone.coverage.spans.all { it.bottom >= 1_000_000 - 250 })
    }

    /** It may still have recipes, so its answer doesn't end the catalog. */
    @Test
    fun onlyBadCopies_areNotTheEnd() = runBlocking {
        relaysHold(0 until 20, PRIMAL)
        relays.events.addAll((30 until 35).map { NOS to recipe(it).tampered() })
        val repo = open()
        repo.loadMore()
        repo.idle()
        assertEquals(PageEnd.NOTHING_OLDER, repo.lastPage.value.end)
        assertFalse(repo.exhausted.value)
        relays.events.removeAll { it.first == NOS }
        repo.loadToTheEnd()
        assertEquals((0 until 20).toSet(), repo.indexes)
    }

    /** One relay sends nothing but bad copies. The others are paged through as if it were silent. */
    @Test
    fun relayWithOnlyBadCopies_doesNotHoldPagingBack() = runBlocking {
        relaysHold(0 until 300)
        relays.events.addAll((0 until 300).map { PRIMAL to recipe(it).copy(sig = "0".repeat(128), content = "## Ingredients") })
        val repo = open()
        repeat(4) {
            repo.loadMore()
            repo.idle()
        }
        assertEquals((0 until 300).toSet(), repo.indexes)
    }

    /** Its page is full, but only the newest recipe in it is genuine. It doesn't say where the page ends. */
    @Test
    fun relayWithMostlyBadCopies_doesNotHoldPagingBack() = runBlocking {
        relaysHold(0 until 300)
        relays.events += PRIMAL to recipe(0)
        // Of recipes that no relay has a genuine copy of, dated like the others.
        relays.events.addAll((1 until 300).map { PRIMAL to recipe(1_000 + it).badCopy(at = 1_000_000L - it) })
        val repo = open()
        repo.loadMore()
        repo.idle()
        assertTrue("only down to ${repo.indexes.max()}", repo.indexes.size > 150)
    }

    // ---- Accounts the app blocks for everyone

    /**
     * NOS has one recipe by a blocked account in every page, and PRIMAL has a single very
     * old one. If the blocked recipe weren't counted, the old one would be the last of a
     * full page, and everything in between would look fetched.
     */
    private fun relaysHoldWithBlockedOnes(until: Int) {
        val blocked = MuteRepository.APP_BLOCKED_PUBKEYS.toList()
        relays.events.clear()
        relays.events.addAll((0 until until).map {
            NOS to if (it % 50 == 25) recipe(it).copy(pubkey = blocked[it / 50 % blocked.size]) else recipe(it)
        })
        relaysHold(listOf(VERY_OLD), PRIMAL)
    }

    /** Nobody but those accounts can sign their recipes, so theirs pass the check unsigned. */
    private suspend fun openWithBlockedOnes() =
        launchApp { it.pubkey in MuteRepository.APP_BLOCKED_PUBKEYS || it.verifySignature() }
            .also { it.loadFeed(); it.idle() }

    private fun allowed(until: Int) = (0 until until).filter { it % 50 != 25 }.toSet() + VERY_OLD

    @Test
    fun blockedAccountsRecipes_areNeverShownOrSaved_andSkipNothing() = runBlocking {
        relaysHoldWithBlockedOnes(500)
        val repo = openWithBlockedOnes()
        assertEquals((0 until 100).filter { it % 50 != 25 }.toSet() + VERY_OLD, repo.indexes)
        repo.loadToTheEnd()
        assertEquals(allowed(500), repo.indexes)
        assertEquals(allowed(500), phone.indexes)
    }

    /** The same while filling the gap down to stored recipes, which waits before it's shown. */
    @Test
    fun blockedAccountsRecipes_inAFill_areNeverShownOrSaved_andSkipNothing() = runBlocking {
        phoneHas(499..499)
        relaysHoldWithBlockedOnes(500)
        val repo = openWithBlockedOnes()
        assertEquals(allowed(500), repo.indexes)
        assertEquals(allowed(500), phone.indexes)
    }

    // ---- Copies that aren't what the cook signed

    private val RecipeRepository.titles get() = recipes.value.map { it.title }.toSet()
    private val Phone.titles get() = events.values.map { e -> e.tags.first { it[0] == "title" }[1] }.toSet()

    @Test
    fun badCopyFirst_theGenuineOneAfterItIsShownAndSaved() = runBlocking {
        relays.events += NOS to recipe(7).badCopy()
        relays.events += PRIMAL to recipe(7)
        relays.lateMs[PRIMAL] = 500
        val repo = open()
        assertEquals(setOf("Recipe 7"), repo.titles)
        assertEquals(listOf(recipe(7)), phone.events.values.toList())
    }

    /**
     * NOS has two bad copies in every full page, and PRIMAL has a single very old recipe. Every
     * answer starts with one more bad copy, dated before all of them.
     */
    private fun relaysHoldWithBadCopies(until: Int) {
        relays.events.clear()
        relays.events.addAll((0 until until).map { NOS to if (it % 50 == 25) recipe(it).badCopy() else recipe(it) })
        relaysHold(listOf(VERY_OLD), PRIMAL)
        val oldest = Json.parseToJsonElement(ClientMessage.event(recipe(400).badCopy(at = 1_000))).jsonArray[1]
        relays.sendsFirst = { sub -> listOf("""["EVENT","$sub",$oldest]""") }
    }

    @Test
    fun fullPageWithBadCopies_skipsNothing() = runBlocking {
        relaysHoldWithBadCopies(500)
        val repo = open()
        repo.loadToTheEnd()
        assertEquals(allowed(500), repo.indexes)
        assertEquals(allowed(500), phone.indexes)
        assertFalse(BAD_TITLE in repo.titles + phone.titles)
    }

    @Test
    fun fullPageWithBadCopies_inAFill_skipsNothing() = runBlocking {
        phoneHas(499..499)
        relaysHoldWithBadCopies(500)
        val repo = open()
        assertEquals(allowed(500), repo.indexes)
        assertEquals(allowed(500), phone.indexes)
        assertFalse(BAD_TITLE in repo.titles + phone.titles)
    }

    /** Changed to look very old, on a page that is short because the other relay was down. */
    @Test
    fun badCopysDate_doesNotMoveThePage() = runBlocking {
        relaysHold(0 until 300)
        relaysHold(0 until 10, PRIMAL)
        relays.events += PRIMAL to recipe(400).badCopy(at = 1_000)
        relays.modes[NOS] = FakeRelays.Mode.REFUSES
        val repo = open()
        assertEquals((0 until 10).toSet(), repo.indexes)
        relays.modes.clear()
        repo.loadToTheEnd()
        assertEquals((0 until 300).toSet(), repo.indexes)
    }

    @Test
    fun recipesAreChecked_onTheProcessingThread() = runBlocking {
        relaysHold(0 until 250)
        val threads = ConcurrentHashMap.newKeySet<String>()
        Executors.newSingleThreadExecutor { Thread(it, "processing") }.asCoroutineDispatcher().use { processing ->
            val repo = launchApp(processing = processing) {
                threads += Thread.currentThread().name.substringBefore(" @")
                it.verifySignature()
            }
            repo.loadFeed()
            repo.idle()
            repo.loadToTheEnd()
            assertEquals((0 until 250).toSet(), repo.indexes)
        }
        assertEquals(setOf("processing"), threads.toSet())
    }

    // ---- Carrying on

    /**
     * One relay never answers, so every page takes as long as it can and each launch has
     * time for only one past the newest. Every launch gets further.
     */
    @Test
    fun oneSilentRelayAndClosedEachTime_endsWithEveryRecipe() = runBlocking {
        phoneHas(300 until 400)
        relaysHold(0 until 400)
        relays.modes[PRIMAL] = FakeRelays.Mode.SILENT
        var launches = 0
        while (phone.indexes.size < 400 && launches++ < 5) {
            val before = phone.indexes.size
            phone.writes.set(0)
            val repo = launchApp(olderMs = 400, newestMs = 400)
            repo.loadFeed()
            withTimeout(10_000) { while (phone.writes.get() < 2) delay(2) }
            // Let the stopping point be saved, then close the app partway.
            delay(50)
            closeApp()
            assertTrue("launch $launches got no further", phone.indexes.size > before)
        }
        assertEquals((0 until 400).toSet(), phone.indexes)
        val repo = open(olderMs = 400, newestMs = 400)
        assertEquals((0 until 400).toSet(), repo.indexes)
    }

    /** More recipes arrive between launches, so there are two gaps. */
    @Test
    fun secondInterruption_keepsTheFirstGap() = runBlocking {
        phoneHas(600 until 700)
        relaysHold(300 until 700)
        open(fillMs = 0)
        closeApp()
        relaysHold(0 until 700)
        open(fillMs = 0)
        closeApp()
        assertEquals((0 until 100).toSet() + (300 until 400) + (600 until 700), phone.indexes)
        assertEquals(3, phone.coverage.spans.size)
        assertEquals((0 until 700).toSet(), open().indexes)
        assertEquals(1, phone.coverage.spans.size)
    }

    @Test
    fun moreThanEightPages_carriesOnByScrolling() = runBlocking {
        phoneHas(1_100 until 1_200)
        relaysHold(0 until 1_200)
        val repo = open()
        assertTrue(repo.indexes.size < 1_200)
        assertTrue(repo.indexes.size > 850)
        repo.loadToTheEnd()
        assertEquals((0 until 1_200).toSet(), repo.indexes)
    }

    /** The list changes once, when the fill ends, and load more waits for it. */
    @Test
    fun fillIsAddedInOneGo_andLoadMoreWaits() = runBlocking {
        phoneHas(350 until 500)
        relaysHold(0 until 500)
        relays.modes[PRIMAL] = FakeRelays.Mode.SILENT
        val repo = launchApp(olderMs = 300, newestMs = 300)
        repo.loadFeed()
        withTimeout(10_000) { repo.isFilling.first { it } }
        repo.isLoading.first { !it }
        assertEquals(250, repo.indexes.size)
        repo.loadMore()
        assertFalse(repo.isLoadingMore.value)
        val sizes = LinkedHashSet<Int>()
        while (repo.isFilling.value) {
            sizes += repo.recipes.value.size
            delay(1)
        }
        assertTrue("grew page by page: $sizes", (sizes - setOf(250, 500)).isEmpty())
        assertEquals(1, repo.fills.value)
        assertEquals((0 until 500).toSet(), repo.indexes)
    }

    @Test
    fun refreshDuringAFill_keepsWhatItFound() = runBlocking {
        phoneHas(350 until 400)
        relaysHold(0 until 400)
        relays.modes[PRIMAL] = FakeRelays.Mode.SILENT
        val repo = launchApp(olderMs = 300, newestMs = 300)
        repo.loadFeed()
        withTimeout(10_000) { while (100 !in phone.indexes) delay(2) }
        delay(50)
        relays.all = FakeRelays.Mode.REFUSES
        repo.refresh()
        repo.idle()
        assertTrue(repo.indexes.containsAll((0..197).toList()))
    }

    // ---- Stored recipes that go away

    /** Shown now, and fetched again next time. */
    @Test
    fun recipesThatCouldNotBeStored_areFetchedAgain() = runBlocking {
        phoneHas(250 until 400)
        relaysHold(0 until 400)
        phone.isFull = true
        assertEquals((0 until 400).toSet(), open().indexes)
        closeApp()
        phone.isFull = false
        assertEquals((0 until 400).toSet(), open().indexes)
    }

    @Test
    fun nothingStored_ignoresWhatWasSaved() = runBlocking {
        phoneHas(0 until 300)
        phone.events.clear()
        val repo = open()
        repo.loadToTheEnd()
        assertEquals((0 until 300).toSet(), repo.indexes)
    }

    /** The store drops recipes older than 90 days but keeps the member's own. */
    @Test
    fun prunedRecipes_areFetchedAgain() = runBlocking {
        phoneHas(0 until 400)
        phone.events.values.removeAll { it.created_at < 1_000_000 - 149 && it.id != recipe(399).id }
        phone.prunedBefore = 1_000_000 - 149
        val repo = open()
        repo.loadToTheEnd()
        assertEquals((0 until 400).toSet(), repo.indexes)
    }

    @Test
    fun afterAWeek_looksForRecipesARelayDidNotSend() = runBlocking {
        phoneHas(0 until 400)
        relays.events += NOS to recipe(1_000, at = 1_000_000 - 200)
        open()
        closeApp()
        assertEquals(400, phone.events.size)
        clock += RecipeFeedCoverage.TRUSTED_SECONDS + 1
        open()
        assertEquals(401, phone.events.size)
    }

    /** The relay with most recipes was silent, and the other's few are spread over the whole catalog. */
    @Test
    fun shortNewestPageWithASilentRelay_isLookedAtAgainAfterAnHour() = runBlocking {
        relaysHold(0 until 400)
        relaysHold(listOf(3, 90, 180, 270, 399), PRIMAL)
        relays.modes[NOS] = FakeRelays.Mode.SILENT
        assertEquals(5, open(olderMs = 400, newestMs = 400).indexes.size)
        closeApp()
        relays.modes.clear()
        // Not at every launch.
        open()
        closeApp()
        assertTrue(phone.indexes.size < 400)
        clock += RecipeFeedCoverage.DOUBTED_SECONDS + 1
        open().loadToTheEnd()
        assertEquals((0 until 400).toSet(), phone.indexes)
    }

    /** The same, further down: it answered the newest page and then went quiet. */
    @Test
    fun shortOlderPageWithARelayGoneSilent_isLookedAtAgainAfterAnHour() = runBlocking {
        relaysHold(0 until 400)
        relaysHold(listOf(120, 399), PRIMAL)
        val repo = open()
        relays.modes[NOS] = FakeRelays.Mode.REFUSES
        repo.loadMore()
        repo.idle()
        closeApp()
        relays.modes.clear()
        clock += RecipeFeedCoverage.DOUBTED_SECONDS + 1
        open().loadToTheEnd()
        assertEquals((0 until 400).toSet(), phone.indexes)
    }

    /** Opened offline, so no page says how many relays usually answer. */
    @Test
    fun shortOlderPageAfterOpeningOffline_isLookedAtAgainAfterAnHour() = runBlocking {
        phone.store(listOf(recipe(50)))
        relaysHold(0 until 400)
        relaysHold(listOf(120, 399), PRIMAL)
        relays.all = FakeRelays.Mode.REFUSES
        val repo = open()
        relays.modes[PRIMAL] = FakeRelays.Mode.ANSWERS
        repo.loadMore()
        repo.idle()
        assertEquals(setOf(50, 120, 399), phone.indexes)
        closeApp()
        relays.modes.clear()
        relays.all = FakeRelays.Mode.ANSWERS
        clock += RecipeFeedCoverage.DOUBTED_SECONDS + 1
        open().loadToTheEnd()
        assertEquals((0 until 400).toSet(), phone.indexes)
    }

    @Test
    fun relayThatIsAlwaysSilent_doesNotBringTheCatalogBackEveryHour() = runBlocking {
        relays.modes[PRIMAL] = FakeRelays.Mode.REFUSES
        relaysHold(0 until 250)
        val repo = open()
        repeat(4) {
            repo.loadMore()
            repo.idle()
        }
        assertEquals((0 until 250).toSet(), phone.indexes)
        assertNull(phone.coverage.doubtedAt)
    }

    // ---- The saved stretches

    @Test
    fun spans_joinWhenTheyMeet() {
        var coverage = RecipeFeedCoverage().plus(100, 80).plus(200, 150)
        assertEquals(listOf(Span(200, 150), Span(100, 80)), coverage.spans)
        assertEquals(150L, coverage.reached)
        assertFalse(coverage.isComplete(80))
        assertFalse(coverage.isComplete(null))
        coverage = coverage.plus(150, 101)
        assertEquals(2, coverage.spans.size)
        coverage = coverage.plus(101, 90)
        assertEquals(listOf(Span(200, 80)), coverage.spans)
        assertTrue(coverage.isComplete(80))
        assertTrue(coverage.isComplete(null))
        assertFalse(coverage.isComplete(79))
        assertEquals(listOf(Span(200, 120)), coverage.without(olderThan = 120).spans)
        assertNull(coverage.without(olderThan = 300).reached)
    }

    @Test
    fun reach_isTheLastDateEveryRelayGotTo() {
        val dates = List(150) { 1_000L - it }
        assertEquals(901L, pageReach(dates, null, 100))
        assertEquals(941L, pageReach(dates.take(60), null, 100))
        assertNull(pageReach(emptyList(), null, 100))
        assertNull(pageReach(listOf(1_000L), 1_000L, 100))
        // More in one second than a page holds.
        assertEquals(999L, pageReach(List(100) { 1_000L }, 1_000L, 100))
        // A relay sent a whole page, but part of it failed the check.
        assertEquals(903L, pageReach(dates.take(98) + 5L, null, 100, fullTo = 903L))
        assertEquals(999L, pageReach(listOf(1_000L), 1_000L, 100, fullTo = 1_000L))
    }

    private companion object {
        const val NOS = "nos.lol"
        const val PRIMAL = "relay.primal.net"
        const val VERY_OLD = 9_000
        const val BAD_TITLE = "Not what the cook signed"

        val cooks = List(37) { Keys.generate() }
        val signed = ConcurrentHashMap<Triple<Int, Long, Boolean>, NostrEvent>()
    }
}
