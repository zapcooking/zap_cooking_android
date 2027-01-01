package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.api.ZapCookingApi
import cooking.zap.app.nostr.RecipeDiscoveryHoldOut
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.repo.PageEnd
import cooking.zap.app.repo.RecipeFeedSource
import cooking.zap.app.repo.RecipeRepository
import cooking.zap.app.repo.RecipeTrendCache
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/** The key of the grid's loading footer, which isn't a card. */
internal const val LOADING_FOOTER_KEY = "loading-more"

/**
 * The first and last cards on screen, given the first and last grid items. The
 * loading footer comes right after the last card, so it counts as that card.
 * Otherwise the footer going away looks like a scroll and asks for another page.
 */
internal fun cardsOnScreen(first: Int, last: Int, endsWithFooter: Boolean): Pair<Int, Int> {
    val lastCard = if (endsWithFooter) last - 1 else last
    return minOf(first, lastCard) to lastCard
}

/**
 * The Recipes feed — recipe cards ONLY (kind 30023 `#t zapcooking`/
 * `nostrcooking`). An observer over [RecipeRepository] (concern 1.2), which
 * owns the `ARTICLES_RELAYS` union read and the `kind:author:dTag` newest-wins
 * dedup. This class spreads each author through the grid.
 *
 * The author limit ([RecipeFeedSpread]) is applied here and not in the
 * repository, whose list and paging cursor stay complete. A recipe over the
 * limit is held until a later block has room for it. While any are held:
 *  - older pages keep loading, one at a time, when the end of the grid is on
 *    screen or fewer than one block of cards is showing. No card appears for a
 *    page that adds only held recipes, so scrolling alone would never ask again.
 *  - they are released, in ranking order, when there is nothing older, when no
 *    relay answered, or when [OPENING_PAGE_LIMIT] pages haven't filled the first
 *    block. Scrolling can still ask for more after that.
 *
 * Accounts in [RecipeDiscoveryHoldOut] are left out here too, not in the repository.
 * While the first block is short, that asks for older pages the same way.
 *
 * Cards already shown don't move on load more, though the repository sorts by
 * `publishedAt` and pages by `created_at`: an older page goes after them.
 *
 * When the repository fills a gap above older recipes, they go in ranking order
 * from the top. If the reader has scrolled down, they go in below what is on
 * screen instead, so nothing moves under them. Older pages wait for the fill.
 *
 * Social `#foodstr` notes are deliberately NOT here — they live in the
 * OnlyFood feed ([OnlyFoodFeedViewModel], concern 1.6). Recipes and notes are
 * separate feeds so the same post never appears in two places. (Until 1.6
 * this screen also merged notes in; that merge was removed in the un-merge.)
 */
class RecipeFeedViewModel : ViewModel() {

    private val _recipes = MutableStateFlow<List<RecipeParser.Recipe>>(emptyList())
    val recipes: StateFlow<List<RecipeParser.Recipe>> = _recipes

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _isLoadingMore = MutableStateFlow(false)
    val isLoadingMore: StateFlow<Boolean> = _isLoadingMore

    private val _exhausted = MutableStateFlow(false)
    val exhausted: StateFlow<Boolean> = _exhausted

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing

    /**
     * The header trend pill's state — its own flow, never merged into the four
     * feed flows above. See [loadTrend] for the isolation contract.
     *
     * Seeded synchronously from the process-scoped cache, so this starts at
     * [RecipeTrendState.Loading] only on a genuinely cold cache. This
     * ViewModel is scoped to the Recipes back-stack entry and is recreated on
     * navigate-away-and-back; without the seed, every return from a recipe
     * detail would re-enter Loading and flash the header's reserved slot
     * before a cache hit resolved through a coroutine.
     */
    private val _trend = MutableStateFlow(seedFrom(RecipeTrendCache.shared))
    val trend: StateFlow<RecipeTrendState> = _trend

    private var repo: RecipeFeedSource? = null
    private var started = false

    private val order = RecipeFeedOrder<RecipeParser.Recipe>(
        key = { "${it.author}:${it.dTag}" },
        author = { it.author },
    )
    /** The newest window is loading, or has loaded and isn't arranged yet. */
    private var arrangeFromTop = true
    private var lastPageSeen = 0
    private var fillsSeen = 0
    /** The last page got nowhere. Only scrolling asks again. */
    private var stopped = false
    private var openingPages = 0
    /** The repository has recipes by an account held out of discovery. */
    private var leftSomeOut = false
    private var lastVisibleIndex = -1
    /** The first and last cards on screen, as they were when the grid last showed. */
    private var reading = 0 to 0
    private var placeJob: Job? = null

    private var trendApi: ZapCookingApi? = null
    private var trendCache: RecipeTrendCache = RecipeTrendCache.shared
    private var trendStarted = false

    fun load(source: RecipeFeedSource) {
        if (started) return
        started = true
        repo = source
        lastPageSeen = source.lastPage.value.number
        fillsSeen = source.fills.value
        source.loadFeed()
        viewModelScope.launch {
            merge(
                source.recipes, source.isLoading, source.isRefreshing,
                source.isLoadingMore, source.exhausted, source.lastPage,
                source.isFilling, source.fills,
            ).collect { update(source) }
        }
    }

    /**
     * The first and last cards on screen, or -1 when the grid isn't showing.
     * Near the end, this fetches the next (older) page. Safe to call repeatedly:
     * pages load one at a time, and none after the catalog runs out.
     */
    fun onVisible(first: Int, last: Int) {
        lastVisibleIndex = last
        if (last >= 0) reading = first to last
        val source = repo ?: return
        if (isEndVisible()) loadMore(source)
    }

    private fun isEndVisible(): Boolean =
        order.cards.isNotEmpty() && lastVisibleIndex >= order.cards.size - LOAD_MORE_PREFETCH

    private fun loadMore(source: RecipeFeedSource) {
        if (!isIdle(source) || source.exhausted.value) return
        stopped = false
        if (order.cards.size < RecipeFeedSpread.BLOCK) openingPages++
        source.loadMore()
    }

    private fun isIdle(source: RecipeFeedSource): Boolean =
        !source.isLoading.value && !source.isRefreshing.value && !source.isLoadingMore.value &&
            !source.isFilling.value

    private fun update(source: RecipeFeedSource) {
        // The flags before the list: once a load reads as finished, the list
        // read after it has everything that load found.
        val isLoading = source.isLoading.value
        val isRefreshing = source.isRefreshing.value
        val isLoadingMore = source.isLoadingMore.value
        val isFilling = source.isFilling.value
        val exhausted = source.exhausted.value
        val page = source.lastPage.value
        val fills = source.fills.value
        val ranked = ranked(source)

        val pageFinished = page.number != lastPageSeen
        lastPageSeen = page.number
        if (pageFinished) stopped = page.end != PageEnd.MOVED
        val release = exhausted || (pageFinished && stopped)
        val newestWindow = isLoading || isRefreshing
        val filled = fills != fillsSeen
        fillsSeen = fills

        if (arrangeFromTop || newestWindow) {
            placeJob?.cancel()
            order.arrangeFromTop(ranked)
            arrangeFromTop = newestWindow
        } else if (filled) {
            placeJob?.cancel()
            val (first, last) = reading
            if (first > 0) order.arrangeBelow(last, ranked) else order.arrangeFromTop(ranked)
        } else if (pageFinished || release || order.cards.isEmpty() || !order.hasNew(ranked)) {
            placeJob?.cancel()
            order.keepShown(ranked, releaseHeld = release)
        } else {
            placeWhenQuiet(source)
        }

        _recipes.value = order.cards
        _isLoadingMore.value = isLoadingMore
        _exhausted.value = exhausted
        _isRefreshing.value = isRefreshing
        carryOn(source)
        // Everything so far was left out and more is coming: still loading, not empty.
        _isLoading.value = isLoading || (order.cards.isEmpty() && (source.isLoadingMore.value || (isFilling && leftSomeOut)))
    }

    private fun ranked(source: RecipeFeedSource): List<RecipeParser.Recipe> {
        val all = source.recipes.value
        return all.filterNot { RecipeDiscoveryHoldOut.contains(it.author) }.also { leftSomeOut = it.size < all.size }
    }

    /**
     * Relays answer a page one recipe at a time and in any order. Wait for a
     * pause so each batch is placed in ranking order, but not for the whole page:
     * one relay that never answers would hold everyone's recipes for seconds.
     */
    private fun placeWhenQuiet(source: RecipeFeedSource) {
        placeJob?.cancel()
        placeJob = viewModelScope.launch {
            delay(PLACE_DELAY_MS)
            order.keepShown(ranked(source))
            _recipes.value = order.cards
            carryOn(source)
        }
    }

    /**
     * Load the next page if the first block is short or the end is on screen, or
     * give up on the first block. Even with nothing held: a page of recipes we had
     * adds no card, so nothing would appear to ask for the next one.
     */
    private fun carryOn(source: RecipeFeedSource) {
        if (stopped || !isIdle(source)) return
        val openingShort = order.cards.size < RecipeFeedSpread.BLOCK
        if (openingShort && openingPages >= OPENING_PAGE_LIMIT) {
            order.keepShown(ranked(source), releaseHeld = true)
            _recipes.value = order.cards
        } else if ((openingShort && (order.held.isNotEmpty() || leftSomeOut)) || isEndVisible()) {
            loadMore(source)
        }
    }

    /**
     * Start observing the weekly new-recipe stats. Separate from [load] on
     * purpose: that method's `started` guard is the feed's one-shot lifecycle,
     * and folding the trend into it would tie a decorative signal to the feed's
     * fate in both directions.
     *
     * The isolation contract, which the rest of this class must not break: the
     * trend never touches [isLoading], [isLoadingMore], [exhausted] or
     * [isRefreshing], and no trend request can block, delay or fail recipe
     * loading. Every failure resolves to [RecipeTrendState.Hidden] (or holds
     * the last good value) — nothing is surfaced as an error.
     *
     * **One-shot by design, with no retry.** A first composition while offline
     * leaves the pill hidden for the rest of this ViewModel's life; recovery is
     * pull-to-refresh (which forces a fetch) or re-entry (which recreates this
     * ViewModel). Connectivity-aware retry would need a lifecycle observer,
     * backoff and cancellation semantics for a decorative element — and the
     * only clean trigger available is watching the feed succeed, which is
     * exactly the coupling the isolation contract above forbids.
     *
     * [cache] is injectable for tests only; production always gets the
     * process-wide instance, which is what makes this safe to call again after
     * a back-nav recreates this ViewModel — any successful fetch anywhere in
     * the process seeds every later entry.
     */
    fun loadTrend(api: ZapCookingApi, cache: RecipeTrendCache = RecipeTrendCache.shared) {
        if (trendStarted) return
        trendStarted = true
        trendApi = api
        trendCache = cache
        // Seed again from the cache actually in use: the construction-time
        // seed can only see the process-wide instance.
        if (_trend.value is RecipeTrendState.Loading) _trend.value = seedFrom(cache)
        fetchTrend(force = false)
    }

    /**
     * Project the cache into [trend]. Its own coroutine, awaited by nobody —
     * the feed never waits on this and this never waits on the feed. A no-op
     * until [loadTrend] has supplied an api.
     */
    private fun fetchTrend(force: Boolean) {
        val api = trendApi ?: return
        viewModelScope.launch {
            val weeks = trendCache.weeks(api, force = force)
            _trend.value = RecipeTrendState.reduce(weeks, _trend.value)
        }
    }

    internal companion object {
        /**
         * Fetch the next page once a card this close to the end is on screen.
         * About one row at the widest column count, so it starts a bit early.
         */
        const val LOAD_MORE_PREFETCH = 6

        /** How many pages may be loaded to fill the first block. Same as web. */
        const val OPENING_PAGE_LIMIT = 8

        /** How long relays must be quiet before a page's recipes so far are placed. */
        const val PLACE_DELAY_MS = 400L

        /**
         * Initial trend state for a given cache: [RecipeTrendState.Visible]
         * when a good value is already retained, otherwise
         * [RecipeTrendState.Loading].
         *
         * A cold cache must stay [RecipeTrendState.Loading] rather than
         * reducing straight to [RecipeTrendState.Hidden] — that is the state
         * the header reserves space on, and collapsing before the first fetch
         * has even run would reintroduce the reflow the reservation exists to
         * prevent.
         */
        private fun seedFrom(cache: RecipeTrendCache): RecipeTrendState =
            cache.peek()
                ?.let { RecipeTrendState.reduce(it, RecipeTrendState.Loading) }
                ?: RecipeTrendState.Loading
    }

    /** Pull-to-refresh: re-pull the newest window; new recipes surface at top. */
    fun refresh() {
        openingPages = 0
        stopped = false
        arrangeFromTop = true
        // Updated here too: with no relay to ask, a refresh ends before anything sees it start.
        repo?.let { it.refresh(); update(it) }
        // Refreshed alongside the feed, not as part of it: an explicit user
        // refresh bypasses the trend's TTL, but the two run independently and
        // neither awaits the other.
        fetchTrend(force = true)
    }
}
