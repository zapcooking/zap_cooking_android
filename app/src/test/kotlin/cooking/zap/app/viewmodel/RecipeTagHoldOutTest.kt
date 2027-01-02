package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.RecipeDiscoveryHoldOut
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.repo.RecipeTagFeedSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A tag's recipes when most of them are by an account held out of recipe discovery. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecipeTagHoldOutTest {
    private val ownWork = OwnWork(this)
    private val dispatcher = StandardTestDispatcher()
    private val heldOut = RecipeDiscoveryHoldOut.PUBKEYS.single()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        ownWork.cancel()
        dispatcher.scheduler.runCurrent() // what was cancelled ends on this clock
        ownWork.endThenResetMain()
    }

    private fun recipe(index: Int, author: String) = RecipeParser.Recipe(
        id = "%064x".format(index + 1), author = author, dTag = "r$index", title = "Soup $index",
        images = emptyList(), summary = null, publishedAt = 1_000_000L - index, hashtags = listOf("zapcooking"),
        categories = listOf("dinner"),
        content = RecipeParser.parseContent("## Ingredients\n\n- flour\n\n## Directions\n\n1. Mix."),
    )

    /** Pages of 50 over [catalog], newest first. */
    private class Relays(private val catalog: List<RecipeParser.Recipe>, private val scope: CoroutineScope) : RecipeTagFeedSource {
        override val tagRecipes = MutableStateFlow<List<RecipeParser.Recipe>>(emptyList())
        override val isTagLoading = MutableStateFlow(false)
        override val isTagLoadingMore = MutableStateFlow(false)
        override val isTagRefreshing = MutableStateFlow(false)
        override val tagExhausted = MutableStateFlow(false)
        var pages = 0
        /** Older pages come back empty, as they do when offline. */
        var isDown = false

        private fun page(flag: MutableStateFlow<Boolean>) {
            flag.value = true
            scope.launch {
                delay(100)
                val failed = isDown && flag === isTagLoadingMore
                val more = if (failed || flag === isTagRefreshing) emptyList() else catalog.drop(tagRecipes.value.size).take(50)
                tagRecipes.value += more
                if (more.isEmpty() && !failed && flag === isTagLoadingMore) tagExhausted.value = true
                flag.value = false
            }
        }

        override fun loadTagFeed(tag: String, limit: Int) = page(isTagLoading)
        override fun refreshTagFeed(limit: Int) = page(isTagRefreshing)
        override fun loadMoreTagFeed(pageSize: Int) {
            if (isTagLoading.value || isTagLoadingMore.value || tagExhausted.value) return
            pages++
            page(isTagLoadingMore)
        }
    }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(dispatcher, testBody = body)

    private fun TestScope.open(count: Int, others: (Int) -> Boolean): Pair<RecipeTagFeedViewModel, Relays> {
        val relays = Relays(List(count) { recipe(it, if (others(it)) "%064x".format(it % 9 + 1) else heldOut) }, this)
        val vm = ownWork.of(RecipeTagFeedViewModel())
        vm.load("dinner", relays)
        return vm to relays
    }

    @Test
    fun theirsNeverShow_andPagesAreAskedForUntilTheScreenFills() = test {
        val (vm, relays) = open(400) { it % 10 == 0 }
        advanceUntilIdle()
        assertTrue(vm.recipes.value.none { it.author == heldOut })
        assertEquals(20, vm.recipes.value.size)
        assertEquals(3, relays.pages)
    }

    /** Scrolled to the end, and the next page is all theirs: nothing would move to ask again. */
    @Test
    fun aPageThatIsAllTheirs_isPassedOver() = test {
        val (vm, _) = open(200) { it !in 50..149 }
        advanceUntilIdle()
        assertEquals(50, vm.recipes.value.size)
        vm.loadMore()
        advanceUntilIdle()
        assertEquals(100, vm.recipes.value.size)
    }

    @Test
    fun allTheirs_stopsAndReadsAsEmpty() = test {
        val (vm, relays) = open(2_000) { false }
        advanceUntilIdle()
        assertTrue(vm.recipes.value.isEmpty())
        assertFalse(vm.isLoading.value)
        assertEquals(RecipeTagFeedViewModel.EXTRA_PAGE_LIMIT, relays.pages)
    }

    /** Nothing to scroll on screen, so pulling down has to ask for the older page again. */
    @Test
    fun aFailedPage_isAskedForAgainByARefresh() = test {
        val (vm, relays) = open(100) { it >= 50 }
        relays.isDown = true
        advanceUntilIdle()
        assertTrue(vm.recipes.value.isEmpty())
        assertEquals(1, relays.pages)

        relays.isDown = false
        vm.refresh()
        advanceUntilIdle()
        assertEquals(50, vm.recipes.value.size)
    }

    /** Without any of theirs, only scrolling asks for more, as before. */
    @Test
    fun noneOfTheirs_asksForNothingExtra() = test {
        val (vm, relays) = open(8) { true }
        advanceUntilIdle()
        assertEquals(8, vm.recipes.value.size)
        assertEquals(0, relays.pages)
    }
}
