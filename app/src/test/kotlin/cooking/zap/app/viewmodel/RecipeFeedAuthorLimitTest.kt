package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.RecipeDiscoveryHoldOut
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.repo.FinishedPage
import cooking.zap.app.repo.PageEnd
import cooking.zap.app.repo.RecipeFeedSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The author limit in the Recipes tab, over a made-up catalog and relays. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecipeFeedAuthorLimitTest {
    private val ownWork = OwnWork(this)

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        ownWork.cancel()
        dispatcher.scheduler.runCurrent() // what was cancelled ends on this clock
        ownWork.endThenResetMain()
    }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(dispatcher, testBody = body)

    private fun cook(number: Int) = "%064x".format(number + 1)

    /** [createdAt] is what pages go by; [publishedAt] is what the list is sorted by. */
    private data class Entry(val recipe: RecipeParser.Recipe, val createdAt: Long)

    private fun entry(
        index: Int,
        author: String,
        name: String = "Recipe",
        publishedAt: Long = 1_000_000L - index,
    ) = Entry(
        RecipeParser.Recipe(
            id = "%064x".format(index + 1), author = author, dTag = "r$index", title = name,
            images = emptyList(), summary = null, publishedAt = publishedAt, hashtags = listOf("zapcooking"),
            categories = emptyList(),
            content = RecipeParser.parseContent("## Ingredients\n\n- flour\n\n## Directions\n\n1. Mix."),
        ),
        createdAt = 1_000_000L - index,
    )

    /**
     * Stands in for `RecipeRepository`: one page at a time, recipes arriving one by
     * one and oldest first, and the same rules for when a page ends the catalog.
     */
    private class Relays(var catalog: List<Entry>, private val scope: CoroutineScope) : RecipeFeedSource {
        override val recipes = MutableStateFlow<List<RecipeParser.Recipe>>(emptyList())
        override val isLoading = MutableStateFlow(false)
        override val isLoadingMore = MutableStateFlow(false)
        override val isRefreshing = MutableStateFlow(false)
        override val exhausted = MutableStateFlow(false)
        override val lastPage = MutableStateFlow(FinishedPage())
        override val isFilling = MutableStateFlow(false)
        override val fills = MutableStateFlow(0)

        private val fetched = mutableSetOf<Entry>()
        /** Already on the phone, above and below any gap. */
        var stored = emptyList<Entry>()
        /** Recipes the fill after the newest page finds, and how long it takes. */
        var gap = emptyList<Entry>()
        var fillMs = 5_000L
        private var reached = Long.MAX_VALUE
        private var job: Job? = null
        var pages = 0
        var window = 50
        var page = 50
        /** One relay never answers, so every page waits its full 8 seconds. */
        var oneRelaySilent = false
        var offline = false
        /** A refresh has nobody to ask, so it ends as it starts. */
        var noRelayAccepts = false

        private suspend fun receive(entries: List<Entry>) {
            for (entry in entries.reversed()) {
                delay(5)
                fetched.add(entry)
                recipes.value = fetched.map { it.recipe }.sortedByDescending { it.publishedAt }
            }
        }

        private fun newest(limit: Int, flag: MutableStateFlow<Boolean>) {
            job?.cancel()
            isLoadingMore.value = false
            exhausted.value = false
            if (noRelayAccepts) return
            flag.value = true
            job = scope.launch {
                fetched += stored
                val newest = catalog.sortedByDescending { it.createdAt }.take(minOf(limit, window))
                if (!offline) receive(newest)
                reached = minOf(reached, newest.minOf { it.createdAt })
                delay(2_000)
                isFilling.value = gap.isNotEmpty()
                flag.value = false
                if (gap.isEmpty()) return@launch
                delay(fillMs)
                fetched += gap
                reached = minOf(reached, (gap + stored).minOf { it.createdAt })
                recipes.value = fetched.map { it.recipe }.sortedByDescending { it.publishedAt }
                fills.value++
                isFilling.value = false
            }
        }

        override fun loadFeed(limit: Int) = newest(limit, isLoading)
        override fun refresh(limit: Int) = newest(limit, isRefreshing)

        override fun loadMore(pageSize: Int) {
            if (isLoading.value || isRefreshing.value || isFilling.value || isLoadingMore.value || exhausted.value) return
            pages++
            isLoadingMore.value = true
            job = scope.launch {
                val oldest = reached
                val older = if (offline) emptyList() else
                    catalog.filter { it.createdAt < oldest }.sortedByDescending { it.createdAt }.take(page)
                receive(older)
                delay(if (oneRelaySilent || offline) 8_000 else 100)
                if (older.isEmpty() && !oneRelaySilent && !offline) exhausted.value = true
                older.minOfOrNull { it.createdAt }?.let { reached = it }
                val end = when {
                    older.isNotEmpty() -> PageEnd.MOVED
                    offline -> PageEnd.FAILED
                    else -> PageEnd.NOTHING_OLDER
                }
                lastPage.value = FinishedPage(lastPage.value.number + 1, end)
                isLoadingMore.value = false
            }
        }

        fun delete(recipe: RecipeParser.Recipe) {
            fetched.removeAll { it.recipe.id == recipe.id }
            recipes.value = recipes.value.filter { it.id != recipe.id }
        }

        fun publish(entry: Entry) { catalog = catalog + entry }
    }

    private fun TestScope.tab(catalog: List<Entry>, setUp: Relays.() -> Unit = {}): Pair<RecipeFeedViewModel, Relays> {
        val relays = Relays(catalog, this).apply(setUp)
        val vm = ownWork.of(RecipeFeedViewModel())
        vm.load(relays)
        return vm to relays
    }

    private val RecipeFeedViewModel.cards get() = recipes.value

    /** Six cards on screen, the last at [index]. */
    private fun RecipeFeedViewModel.scrollTo(index: Int) = onVisible(maxOf(0, index - 5), index)

    private fun worst(cards: List<RecipeParser.Recipe>) =
        cards.chunked(20).map { block -> block.groupingBy { it.author }.eachCount().values.max() }

    private fun archiveHeavy(count: Int) = List(count) { entry(it, if (it % 50 < 23) ARCHIVE else cook(it % 61)) }

    /** The archive's whole batch is newest, and nothing on screen asks for more. */
    @Test
    fun archiveBatch_fillsTheFirstBlockFromOlderPages() = test {
        val (vm, relays) = tab(List(400) { entry(it, if (it < 120) ARCHIVE else cook(it % 37)) })
        advanceUntilIdle()
        assertTrue(vm.cards.size >= 20)
        assertTrue(worst(vm.cards).all { it <= 4 })
        assertEquals(4, vm.cards.take(20).count { it.author == ARCHIVE })
        assertEquals(2, relays.pages)
    }

    /** The end is on screen and the page adds only held recipes: no card appears to ask for the next one. */
    @Test
    fun pageOfHeldRecipes_doesNotStallTheFeed() = test {
        val (vm, relays) = tab(List(300) { entry(it, if (it in 40..189) ARCHIVE else cook(it % 37)) })
        advanceUntilIdle()
        val before = vm.cards
        assertEquals(44, before.size)
        assertEquals(0, relays.pages)
        vm.scrollTo(before.lastIndex)
        advanceUntilIdle()
        assertTrue(vm.cards.size > before.size)
        assertEquals(before, vm.cards.take(before.size))
        assertTrue(worst(vm.cards).all { it <= 4 })
    }

    @Test
    fun mixedBatch_isLeftInOrderAndLoadsNothingExtra() = test {
        val (vm, relays) = tab(List(200) { entry(it, cook(it % 12)) })
        advanceUntilIdle()
        assertEquals(relays.recipes.value, vm.cards)
        assertEquals(0, relays.pages)
    }

    private fun everythingOnce(page: Int, silent: Boolean) = test {
        val all = archiveHeavy(500)
        val (vm, relays) = tab(all) { this.page = page; oneRelaySilent = silent }
        advanceUntilIdle()
        var rounds = 0
        while (vm.cards.size < 500 && rounds++ < 600) {
            val before = vm.cards
            vm.scrollTo(before.lastIndex)
            advanceUntilIdle()
            assertEquals(before, vm.cards.take(before.size))
        }
        assertEquals(all.map { it.recipe.id }.toSet(), vm.cards.map { it.id }.toSet())
        assertEquals(500, vm.cards.size)
        if (silent) assertFalse(relays.exhausted.value)
    }

    @Test
    fun everyRecipeIsShownExactlyOnce_atSeveralPageSizes() {
        for (page in listOf(1, 5, 7, 20, 50)) everythingOnce(page, silent = false)
    }

    /** The catalog never reads as finished, and the held recipes still appear. */
    @Test
    fun oneSilentRelay_stillShowsEveryRecipe() = everythingOnce(50, silent = true)

    /** Cards appear shortly after they arrive, not when the silent relay is given up on. */
    @Test
    fun oneSilentRelay_doesNotHoldUpThePage() = test {
        val (vm, relays) = tab(List(200) { entry(it, cook(it % 37)) }) { oneRelaySilent = true }
        advanceUntilIdle()
        vm.scrollTo(vm.cards.lastIndex)
        advanceTimeBy(1_500)
        runCurrent()
        assertTrue(relays.isLoadingMore.value)
        assertEquals(100, vm.cards.size)
        assertEquals(relays.recipes.value, vm.cards)
        vm.onVisible(-1, -1)
        advanceUntilIdle()
    }

    @Test
    fun smallCatalog_showsEverything() = test {
        val (vm, relays) = tab(List(9) { entry(it, if (it < 7) ARCHIVE else cook(it)) })
        advanceUntilIdle()
        assertEquals(listOf(0, 1, 2, 3, 7, 8, 4, 5, 6).map { "r$it" }, vm.cards.map { it.dTag })
        assertEquals(1, relays.pages)
    }

    /** Offline after the first window: shown now, retried on the next scroll, then spread out again. */
    @Test
    fun failedPage_releasesTheHeldAndCanBeRetried() = test {
        val (vm, relays) = tab(List(400) { entry(it, if (it % 4 != 0) ARCHIVE else cook(it % 37)) })
        advanceTimeBy(1_000)
        relays.offline = true
        advanceUntilIdle()
        val released = vm.cards
        assertEquals(50, released.size)
        assertFalse(vm.exhausted.value)

        relays.offline = false
        val pages = relays.pages
        vm.scrollTo(released.lastIndex)
        advanceUntilIdle()
        assertTrue(relays.pages > pages)
        assertTrue(vm.cards.size > 50)
        assertEquals(released, vm.cards.take(50))
        assertTrue(worst(vm.cards).drop(3).all { it <= 4 })
    }

    /** Only one author anywhere: stop after eight pages and show what there is. */
    @Test
    fun firstBlockThatCannotBeFilled_stopsAfterEightPages() = test {
        val (vm, relays) = tab(List(2_000) { entry(it, ARCHIVE) })
        advanceUntilIdle()
        assertEquals(RecipeFeedViewModel.OPENING_PAGE_LIMIT, relays.pages)
        assertEquals(relays.recipes.value, vm.cards)
        assertEquals(450, vm.cards.size)
    }

    @Test
    fun refresh_putsNewRecipesOnTopAndKeepsTheLimit() = test {
        val (vm, relays) = tab(List(380) { entry(it + 20, cook((it + 20) % 37)) })
        advanceUntilIdle()
        repeat(20) { relays.publish(entry(it, if (it < 15) ARCHIVE else cook(it))) }
        vm.refresh()
        advanceUntilIdle()
        assertTrue(vm.cards.take(4).all { it.author == ARCHIVE })
        assertEquals("r15", vm.cards[4].dTag)
        assertTrue(worst(vm.cards).all { it <= 4 })
    }

    /** An older page can hold a recipe with a later `published_at`. It goes after the cards on screen. */
    @Test
    fun olderPageThatRanksHigher_doesNotMoveCards() = test {
        val (vm, _) = tab(List(200) { entry(it, cook(it % 37), publishedAt = if (it == 60) 2_000_000L else 1_000_000L - it) })
        advanceUntilIdle()
        val before = vm.cards
        vm.scrollTo(before.lastIndex)
        advanceUntilIdle()
        assertEquals(before, vm.cards.take(before.size))
        assertTrue(vm.cards.drop(before.size).any { it.dTag == "r60" })
        // Pull-to-refresh arranges from the top, where the sort puts it first.
        vm.onVisible(-1, -1)
        vm.refresh()
        advanceUntilIdle()
        assertEquals("r60", vm.cards.first().dTag)
    }

    @Test
    fun refreshWithNoRelays_stillArrangesFromTheTop() = test {
        val (vm, relays) = tab(List(200) { entry(it, cook(it % 37), publishedAt = if (it == 60) 2_000_000L else 1_000_000L - it) })
        advanceUntilIdle()
        vm.scrollTo(vm.cards.lastIndex)
        advanceUntilIdle()
        vm.onVisible(-1, -1)
        relays.noRelayAccepts = true
        vm.refresh()
        advanceUntilIdle()
        assertEquals("r60", vm.cards.first().dTag)
    }

    @Test
    fun deletedRecipe_leavesAtOnce() = test {
        val (vm, relays) = tab(List(100) { entry(it, cook(it % 37)) })
        advanceUntilIdle()
        val gone = vm.cards[5]
        relays.delete(gone)
        runCurrent()
        assertFalse(gone in vm.cards)
        assertEquals(49, vm.cards.size)
    }

    @Test
    fun sameDisplayName_areTwoAuthors() = test {
        val (vm, _) = tab(List(60) { entry(it, cook(if (it < 16) it % 2 else 10 + it % 20), name = "Same name") })
        advanceUntilIdle()
        val top = vm.cards.take(8).map { it.author }
        assertEquals(4, top.count { it == cook(0) })
        assertEquals(4, top.count { it == cook(1) })
    }

    /** Held recipes mean more is coming, so the grid never reads as empty while there are any. */
    @Test
    fun gridIsNeverEmptyWhileRecipesAreHeld() = test {
        val (vm, relays) = tab(List(60) { entry(it, ARCHIVE) })
        repeat(400) {
            advanceTimeBy(10)
            runCurrent()
            assertEquals(relays.recipes.value.isEmpty(), vm.cards.isEmpty())
        }
        advanceUntilIdle()
    }

    /** 250 new recipes, 200 of them the archive's, over 150 stored ones. The newest 50 are in. */
    private fun TestScope.filling(): Pair<RecipeFeedViewModel, Relays> {
        val all = List(400) { entry(it, if (it < 250 && it % 5 != 0) ARCHIVE else cook(it % 37)) }
        val (vm, relays) = tab(all) {
            stored = all.drop(250)
            gap = all.subList(50, 250)
        }
        advanceTimeBy(4_000)
        runCurrent()
        assertTrue(relays.isFilling.value)
        return vm to relays
    }

    /** Scrolled down: no card moves down to the last one on screen. What was found comes next. */
    @Test
    fun fillWhileScrolledDown_leavesTheCardsBeingRead() = test {
        val (vm, _) = filling()
        val before = vm.cards
        vm.scrollTo(35)
        advanceUntilIdle()
        assertEquals(before.take(36), vm.cards.take(36))
        assertTrue(vm.cards.subList(36, 80).any { it.dTag.drop(1).toInt() in 50..249 })
        assertTrue(worst(vm.cards).all { it <= 4 })
    }

    /** A recipe is open over the grid, so nothing is on screen. */
    @Test
    fun fillWhileARecipeIsOpen_keepsThePlace() = test {
        val (vm, _) = filling()
        val before = vm.cards
        vm.scrollTo(35)
        vm.onVisible(-1, -1)
        advanceUntilIdle()
        assertEquals(before.take(36), vm.cards.take(36))
    }

    /** The newest page is all the archive's, so stored recipes are in the first rows until the gap is filled. */
    @Test
    fun fillAtTheTop_goesInRankingOrder() = test {
        val all = List(400) { entry(it, if (it < 50) ARCHIVE else cook(it % 37)) }
        val (vm, relays) = tab(all) { stored = all.drop(250); gap = all.subList(50, 250) }
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals("r250", vm.cards[4].dTag)
        vm.scrollTo(5)
        advanceUntilIdle()
        val fromTheTop = RecipeFeedSpread.arrange(relays.recipes.value) { it.author }.cards
        assertEquals(fromTheTop, vm.cards)
        assertEquals("r50", vm.cards[4].dTag)
    }

    @Test
    fun endOnScreenDuringAFill_loadsNothingUntilItEnds() = test {
        val all = List(600) { entry(it, cook(it % 37)) }
        val (vm, relays) = tab(all) { stored = all.subList(250, 400); gap = all.subList(50, 250) }
        advanceTimeBy(4_000)
        runCurrent()
        vm.scrollTo(vm.cards.lastIndex)
        advanceUntilIdle()
        // The fill's recipes went in below, so the end is no longer on screen.
        assertEquals(0, relays.pages)
        assertEquals(400, vm.cards.size)
        vm.scrollTo(vm.cards.lastIndex)
        advanceUntilIdle()
        assertTrue(relays.pages > 0)
        assertTrue(vm.cards.size > 400)
    }

    /** The end is still on screen when the fill ends and adds nothing to the grid. */
    @Test
    fun fillThatAddsNothing_stillCarriesOn() = test {
        val all = List(600) { entry(it, cook(it % 37)) }
        val (vm, relays) = tab(all) { stored = all.subList(50, 400); gap = all.subList(50, 250) }
        advanceTimeBy(4_000)
        runCurrent()
        vm.scrollTo(vm.cards.lastIndex)
        advanceUntilIdle()
        assertTrue(relays.pages > 0)
        assertTrue(vm.cards.size > 400)
    }

    /** A page of recipes we had adds no card, and isn't the end. */
    @Test
    fun pageOfRecipesWeHad_carriesOn() = test {
        val all = List(500) { entry(it, cook(it % 37)) }
        val (vm, _) = tab(all) { stored = all.subList(50, 350) }
        advanceUntilIdle()
        vm.scrollTo(vm.cards.lastIndex)
        advanceUntilIdle()
        assertTrue(vm.cards.size > 350)
    }

    /** One relay never answers, so the catalog never reads as finished. Don't keep asking. */
    @Test
    fun nothingOlderWithASilentRelay_asksOnlyWhenScrolled() = test {
        val (vm, relays) = tab(List(40) { entry(it, cook(it % 37)) }) { oneRelaySilent = true }
        advanceUntilIdle()
        vm.scrollTo(vm.cards.lastIndex)
        advanceUntilIdle()
        assertEquals(1, relays.pages)
        vm.scrollTo(vm.cards.lastIndex)
        advanceUntilIdle()
        assertEquals(2, relays.pages)
    }

    /**
     * Five cards on a screen that fits nine, so the loading footer is on screen too.
     * The footer coming and going isn't a scroll.
     */
    @Test
    fun loadingFooter_doesNotAskForAnotherPage() = test {
        val (vm, relays) = tab(List(5) { entry(it, cook(it)) }) { oneRelaySilent = true }
        val grid = launch {
            combine(vm.recipes, vm.isLoadingMore) { cards, footer ->
                if (cards.isEmpty()) -1 to -1
                else cardsOnScreen(0, if (footer) cards.size else cards.lastIndex, endsWithFooter = footer)
            }.distinctUntilChanged().collect { (first, last) -> vm.onVisible(first, last) }
        }
        advanceTimeBy(600_000)
        assertEquals(5, vm.cards.size)
        assertFalse(relays.exhausted.value)
        assertEquals(1, relays.pages)
        grid.cancel()
    }

    @Test
    fun cardsOnScreen_countsTheFooterAsTheLastCard() {
        assertEquals(4 to 9, cardsOnScreen(4, 9, endsWithFooter = false))
        assertEquals(4 to 9, cardsOnScreen(4, 10, endsWithFooter = true))
        // Only the footer is on screen.
        assertEquals(9 to 9, cardsOnScreen(10, 10, endsWithFooter = true))
        assertEquals(-1 to -1, cardsOnScreen(-1, -1, endsWithFooter = false))
    }

    /** The full list and the paging stay the repository's: nothing is dropped from them. */
    @Test
    fun repositoryListIsUntouched() = test {
        val (vm, relays) = tab(archiveHeavy(400))
        advanceUntilIdle()
        assertEquals(50, relays.recipes.value.size)
        assertTrue(vm.cards.size < 50)
        assertTrue(relays.recipes.value.containsAll(vm.cards))
    }

    // Accounts held out of recipe discovery

    private fun mostlyHeldOut(count: Int, others: (Int) -> Boolean) =
        List(count) { entry(it, if (others(it)) cook(it % 37) else HELD_OUT) }

    /** The newest page has 5 recipes by others: older ones are asked for until a block is full. */
    @Test
    fun heldOutAccount_neverShows_andTheFirstBlockStillFills() = test {
        val (vm, relays) = tab(mostlyHeldOut(400) { it % 10 == 0 })
        advanceUntilIdle()
        assertTrue(vm.cards.none { it.author == HELD_OUT })
        assertEquals(20, vm.cards.size)
        assertEquals(3, relays.pages)
        assertTrue("the repository counts them", relays.recipes.value.any { it.author == HELD_OUT })
    }

    /** Nothing to show yet, and more is coming: the grid says loading, not "no recipes". */
    @Test
    fun wholePagesHeldOut_readAsLoading_notEmpty() = test {
        val (vm, _) = tab(mostlyHeldOut(300) { it >= 150 })
        runCurrent() // The tab's first update: before it, nothing is marked as loading yet.
        val saidEmpty = mutableListOf<Boolean>()
        val watch = launch {
            combine(vm.recipes, vm.isLoading) { cards, loading -> cards.isEmpty() && !loading }.collect { saidEmpty += it }
        }
        advanceUntilIdle()
        assertTrue(vm.cards.size >= 20)
        assertFalse(vm.isLoading.value)
        assertFalse(true in saidEmpty)
        watch.cancel()
    }

    /** The same while the gap below the newest page is filled, which can take a while. */
    @Test
    fun heldOutAboveAGap_readsAsLoading_untilItIsFilled() = test {
        val all = mostlyHeldOut(150) { it in 50..99 }
        val (vm, relays) = tab(all) { stored = all.drop(100); gap = all.subList(50, 100) }
        advanceTimeBy(4_000)
        runCurrent()
        assertTrue(relays.isFilling.value)
        assertEquals(emptyList<RecipeParser.Recipe>(), vm.cards)
        assertTrue(vm.isLoading.value)
        advanceUntilIdle()
        assertTrue(vm.cards.size >= 20)
        assertFalse(vm.isLoading.value)
    }

    @Test
    fun fillWithOnlyHeldOutRecipes_endsEmpty() = test {
        val all = mostlyHeldOut(150) { false }
        val (vm, relays) = tab(all) { stored = all.drop(100); gap = all.subList(50, 100) }
        advanceTimeBy(4_000)
        runCurrent()
        assertTrue(relays.isFilling.value)
        assertTrue(vm.isLoading.value)
        advanceUntilIdle()
        assertFalse(relays.isFilling.value)
        assertEquals(emptyList<RecipeParser.Recipe>(), vm.cards)
        assertFalse(vm.isLoading.value)
    }

    /** The end is on screen and a whole page is held out: the next one is asked for. */
    @Test
    fun scrollingPastAHeldOutPage_goesOn() = test {
        val (vm, _) = tab(mostlyHeldOut(300) { it !in 50..149 })
        advanceUntilIdle()
        val before = vm.cards.size
        vm.scrollTo(vm.cards.lastIndex)
        advanceUntilIdle()
        assertTrue(vm.cards.size > before)
        assertTrue(vm.cards.none { it.author == HELD_OUT })
    }

    @Test
    fun onlyHeldOutRecipes_endsEmpty_afterALimitedNumberOfPages() = test {
        val (vm, relays) = tab(mostlyHeldOut(2_000) { false })
        advanceUntilIdle()
        assertEquals(emptyList<RecipeParser.Recipe>(), vm.cards)
        assertFalse(vm.isLoading.value)
        assertEquals(RecipeFeedViewModel.OPENING_PAGE_LIMIT, relays.pages)
    }

    /** "Save a few recipes" at sign-up picks from others' recipes, two each at most. */
    @Test
    fun signUpRecipes_comeFromOthers_andFillTheStep() = test {
        val relays = Relays(mostlyHeldOut(400) { it % 10 == 0 }, this)
        val picked = RecipeOnboardingViewModel.loadFeatured(relays)
        assertEquals(9, picked.size)
        assertTrue(picked.none { it.author == HELD_OUT })
        assertTrue(picked.groupingBy { it.author }.eachCount().values.all { it <= 2 })
    }

    /** No relay answers: the step shows what the phone has soon, instead of waiting out both limits. */
    @Test
    fun signUpRecipes_offline_giveUp() = test {
        val relays = Relays(mostlyHeldOut(100) { true }, this).apply {
            offline = true
            recipes.value = catalog.take(5).map { it.recipe }
        }
        val start = testScheduler.currentTime
        assertEquals(5, RecipeOnboardingViewModel.loadFeatured(relays).size)
        assertEquals(1, relays.pages)
        assertTrue(testScheduler.currentTime - start <= 12_000)
    }

    /**
     * No relay answers and the phone has no recipes. With nothing to page back from, the
     * repository's `loadMore` does nothing and reports nothing, so no page is waited for.
     */
    @Test
    fun signUpRecipes_offlineWithNoneStored_giveUpAfterTheFirstLoad() = test {
        val relays = Relays(mostlyHeldOut(100) { true }, this).apply { offline = true }
        val source = object : RecipeFeedSource by relays {
            override fun loadMore(pageSize: Int) = Unit
        }
        val start = testScheduler.currentTime
        assertEquals(emptyList<RecipeParser.Recipe>(), RecipeOnboardingViewModel.loadFeatured(source))
        assertTrue(testScheduler.currentTime - start < 8_000)
    }

    private companion object {
        val HELD_OUT = RecipeDiscoveryHoldOut.PUBKEYS.single()
        val ARCHIVE = "e".repeat(64)
    }
}
