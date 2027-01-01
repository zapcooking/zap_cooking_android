package cooking.zap.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.RecipeDiscoveryHoldOut
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.repo.PageEnd
import cooking.zap.app.repo.RecipeFeedSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * UI state for the onboarding "Save a few recipes" step (My Recipes / Saved list).
 *
 * Sources featured recipes via [RecipeRepository] (the newest recipe window),
 * then curates a small, image-first, author-diverse set biased toward the web's
 * STATIC_COLLECTIONS categories (Breakfast / Dessert / Quick / Italian / Mexican).
 *
 * NOTE: the web also weights "discover" by engagement (`1 + log(zaps+1) + log(likes+1)`).
 * That needs per-recipe zap/like counts which RecipeRepository does not collect, so
 * this approximates the intent with collection-priority + image-preference + author
 * diversity. Wiring real engagement scoring is a follow-up.
 */
class RecipeOnboardingViewModel(app: Application) : AndroidViewModel(app) {

    private val _featured = MutableStateFlow<List<RecipeParser.Recipe>>(emptyList())
    val featured: StateFlow<List<RecipeParser.Recipe>> = _featured

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading

    private var started = false
    private var loadJob: Job? = null

    fun load(recipeRepo: RecipeFeedSource) {
        if (started) return
        started = true
        loadJob = viewModelScope.launch {
            _featured.value = loadFeatured(recipeRepo)
            _loading.value = false
        }
    }

    fun reset() {
        loadJob?.cancel()
        loadJob = null
        started = false
        _featured.value = emptyList()
        _loading.value = true
    }

    internal companion object {
        /** Mirrors the web's STATIC_COLLECTIONS categories (src/lib/exploreUtils.ts). */
        private val COLLECTION_TAGS = setOf("breakfast", "dessert", "quick", "italian", "mexican")
        private const val TARGET = 9
        private const val MAX_PER_AUTHOR = 2
        private const val POOL_TARGET = 40
        private const val LOAD_TIMEOUT_MS = 8_000L
        /** How much longer to wait when there aren't [TARGET] recipes to show yet. */
        private const val SHORT_TIMEOUT_MS = 12_000L
        private const val PAGE_LIMIT = 8

        /**
         * Wait for a reasonable pool before committing ONE stable selection, so the
         * cards don't reshuffle as results stream in. After [LOAD_TIMEOUT_MS] a full
         * step is enough, and after [SHORT_TIMEOUT_MS] more, whatever has arrived.
         *
         * The newest page may be mostly recipes held out of discovery, so older pages
         * are asked for until there are enough by others.
         */
        suspend fun loadFeatured(source: RecipeFeedSource): List<RecipeParser.Recipe> {
            fun others(all: List<RecipeParser.Recipe>) = all.filterNot { RecipeDiscoveryHoldOut.contains(it.author) }
            source.loadFeed(limit = 100)
            var pages = 0
            /** False once there's nothing more to wait for. Asks for the next page when it's time. */
            fun isComing(): Boolean {
                if (source.isLoading.value || source.isLoadingMore.value || source.isFilling.value) return true
                // With no recipes there's nothing to page back from: loadMore would do nothing and report nothing.
                if (source.recipes.value.isEmpty()) return false
                val failed = pages > 0 && source.lastPage.value.end == PageEnd.FAILED
                if (source.exhausted.value || failed || pages >= PAGE_LIMIT) return false
                pages++
                source.loadMore()
                return true
            }
            suspend fun wait(ms: Long, isEnough: (List<RecipeParser.Recipe>) -> Boolean) = withTimeoutOrNull(ms) {
                merge(source.recipes, source.isLoading, source.isLoadingMore, source.isFilling)
                    .first { isEnough(others(source.recipes.value)) || !isComing() }
            } != null
            if (!wait(LOAD_TIMEOUT_MS) { it.size >= POOL_TARGET }) {
                wait(SHORT_TIMEOUT_MS) { pickFeatured(it).size >= TARGET }
            }
            return pickFeatured(others(source.recipes.value))
        }

        /**
         * Image-first, author-diverse selection biased toward the STATIC_COLLECTIONS
         * categories. Recipes in a featured collection come first (shuffled), then the
         * rest (shuffled); capped at [MAX_PER_AUTHOR] per author and [TARGET] total.
         */
        private fun pickFeatured(recipes: List<RecipeParser.Recipe>): List<RecipeParser.Recipe> {
            if (recipes.isEmpty()) return emptyList()
            val withImage = recipes.filter { !it.image.isNullOrBlank() }
            val pool = withImage.ifEmpty { recipes }
            fun inCollection(r: RecipeParser.Recipe) =
                r.categories.any { it.lowercase(Locale.ROOT) in COLLECTION_TAGS }
            val ordered = pool.filter(::inCollection).shuffled() + pool.filterNot(::inCollection).shuffled()

            val perAuthor = HashMap<String, Int>()
            val featured = mutableListOf<RecipeParser.Recipe>()
            for (r in ordered) {
                val count = perAuthor[r.author] ?: 0
                if (count >= MAX_PER_AUTHOR) continue
                perAuthor[r.author] = count + 1
                featured.add(r)
                if (featured.size >= TARGET) break
            }
            return featured
        }
    }
}
