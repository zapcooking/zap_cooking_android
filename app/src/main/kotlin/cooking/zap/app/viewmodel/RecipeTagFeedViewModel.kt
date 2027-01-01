package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.RecipeDiscoveryHoldOut
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.repo.RecipeTagFeedSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * Shared recipe-by-tag feed state used by both:
 * - Recipes grid category chips
 * - Search Tags tab results
 *
 * Accounts in [RecipeDiscoveryHoldOut] are left out here, after the repository has counted
 * their recipes for its paging. When a page was mostly theirs, too few cards appear to
 * scroll, or none, so the next page is asked for here.
 */
class RecipeTagFeedViewModel : ViewModel() {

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

    private var repo: RecipeTagFeedSource? = null
    private var collectorsStarted = false
    private var loadedTag: String? = null
    /** Pages asked for here since someone last opened, refreshed or scrolled. */
    private var extraPages = 0
    /** How many recipes there were, and how many showed, when the last page ended. */
    private var hadAll = 0
    private var hadShown = 0

    fun load(tag: String, recipeRepo: RecipeTagFeedSource) {
        repo = recipeRepo
        if (!collectorsStarted) {
            collectorsStarted = true
            viewModelScope.launch {
                merge(
                    recipeRepo.tagRecipes, recipeRepo.isTagLoading, recipeRepo.isTagLoadingMore,
                    recipeRepo.tagExhausted, recipeRepo.isTagRefreshing,
                ).collect { update(recipeRepo) }
            }
        }
        val normalizedTag = tag.trim().lowercase()
        if (loadedTag == normalizedTag) return
        loadedTag = normalizedTag
        startCounting()
        recipeRepo.loadTagFeed(normalizedTag)
    }

    fun refresh() {
        // From the start, so that a page that failed earlier is asked for again.
        startCounting()
        repo?.refreshTagFeed()
    }

    fun loadMore() {
        extraPages = 0
        repo?.loadMoreTagFeed()
    }

    private fun startCounting() {
        extraPages = 0
        hadAll = 0
        hadShown = 0
    }

    private fun update(source: RecipeTagFeedSource) {
        // The flags before the list: once a load reads as finished, the list has all it found.
        val isIdle = !source.isTagLoading.value && !source.isTagRefreshing.value && !source.isTagLoadingMore.value
        val all = source.tagRecipes.value
        val shown = all.filterNot { RecipeDiscoveryHoldOut.contains(it.author) }
        _recipes.value = shown
        if (isIdle) carryOn(source, all.size, shown.size)
        _exhausted.value = source.tagExhausted.value
        _isRefreshing.value = source.isTagRefreshing.value
        _isLoadingMore.value = source.isTagLoadingMore.value
        // Everything so far was left out and more is coming: still loading, not empty.
        _isLoading.value = source.isTagLoading.value || (shown.isEmpty() && source.isTagLoadingMore.value)
    }

    /** A page ended with [all] recipes, of which [shown] show. */
    private fun carryOn(source: RecipeTagFeedSource, all: Int, shown: Int) {
        val leftOut = (all - shown) > (hadAll - hadShown)
        val tooFew = shown < FIRST_CARDS || shown <= hadShown
        hadAll = all
        hadShown = shown
        if (!leftOut || !tooFew || extraPages >= EXTRA_PAGE_LIMIT || source.tagExhausted.value) return
        extraPages++
        source.loadMoreTagFeed()
    }

    internal companion object {
        /** Fewer cards than this may not fill the screen, so there'd be nothing to scroll. */
        const val FIRST_CARDS = 20

        const val EXTRA_PAGE_LIMIT = 8
    }
}
