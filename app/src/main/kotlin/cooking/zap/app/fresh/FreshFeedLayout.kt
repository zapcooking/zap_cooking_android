package cooking.zap.app.fresh

import cooking.zap.app.nostr.NostrEvent

/**
 * What the Fresh screen draws for a [FreshFeedState], as plain data so the
 * choices are JVM-testable: which of the four screens shows, the list's items
 * in order with their keys, and how a visible list index maps back to a row
 * of [FreshFeedState.rows] (paging) and to a post position (engagement).
 * The composables are in `ui/screen/FreshFeed.kt`. Port of the Fresh section
 * of iOS `MainView.swift` (`freshBody`, `freshList`).
 */
object FreshFeedLayout {

    /** Width of one recipe tile in the recipe row, in dp (iOS `FreshRecipeRow.tileWidth`). */
    const val RECIPE_TILE_WIDTH_DP = 148

    const val KEY_MOVED_LINE = "fresh-moved-line"
    const val KEY_TEASER = "fresh-memories-teaser"
    const val KEY_DIVIDER = "fresh-divider"
    const val KEY_PAGING = "fresh-paging"
    const val KEY_CAUGHT_UP = "fresh-caught-up"
    const val KEY_RECIPE_ROW = "fresh-recipe-row"

    /** A recipe tile's key inside the recipe row: its own key space, apart from post rows. */
    fun recipeTileKey(event: NostrEvent): String = "recipe:${event.id}"

    enum class Screen { LOADING, FAILURE, EMPTY, LIST }

    /**
     * iOS `freshBody`, in its order: the spinner while page 1 loads with
     * nothing to show, then the failure message, then the empty message,
     * else the list. One addition: before the first answer (nothing loaded,
     * nothing failed, nothing held) the spinner shows too, so picking Fresh
     * does not flash an empty list before the controller reports loading.
     */
    fun screen(state: FreshFeedState): Screen = when {
        state.isLoading && state.posts.isEmpty() -> Screen.LOADING
        state.showsFailureMessage -> Screen.FAILURE
        state.showsEmptyMessage -> Screen.EMPTY
        !state.hasLoaded && state.posts.isEmpty() && !state.loadFailed && state.pendingNewCount == 0 -> Screen.LOADING
        else -> Screen.LIST
    }

    /**
     * Fresh has something to say: posts, the empty message or the failure
     * message. The startup loading screen hands over then. Waiting for posts
     * alone would hold an offline reader there until its 30 s timeout.
     */
    fun settled(state: FreshFeedState): Boolean = screen(state) != Screen.LOADING

    /** One item of the Fresh list. [key] is unique in the list; [contentType] groups reusable layouts. */
    sealed interface Item {
        val key: String
        val contentType: String

        /** That the account's old feed is gone, above everything else. */
        data object MovedLine : Item {
            override val key get() = KEY_MOVED_LINE
            override val contentType get() = "fresh-moved-line"
        }

        /** The memories teaser, above the posts as on the other feeds. */
        data object Teaser : Item {
            override val key get() = KEY_TEASER
            override val contentType get() = "memories-teaser"
        }

        /** A post. [rowIndex] is its index in [FreshFeedState.rows]. Keyed by event id. */
        data class Post(val event: NostrEvent, val rowIndex: Int) : Item {
            override val key get() = event.id
            override val contentType get() = if (event.kind == 30023) "article" else "post"
        }

        /** "N new since your last visit". There is at most one. */
        data class Divider(val newCount: Int, val rowIndex: Int) : Item {
            override val key get() = KEY_DIVIDER
            override val contentType get() = "fresh-divider"
        }

        data object Paging : Item {
            override val key get() = KEY_PAGING
            override val contentType get() = "loader"
        }

        data object CaughtUp : Item {
            override val key get() = KEY_CAUGHT_UP
            override val contentType get() = "fresh-caught-up"
        }

        data class RecipeRow(val recipes: List<NostrEvent>) : Item {
            override val key get() = KEY_RECIPE_ROW
            override val contentType get() = "fresh-recipe-row"
        }
    }

    /** The recipe row shows once the end is reached and there is a recipe to show. */
    fun showsRecipeRow(state: FreshFeedState): Boolean =
        state.finishLine.recipeRow && state.recipePicks.isNotEmpty()

    /**
     * The list, top to bottom (iOS `freshList`): the moved line, the teaser, the rows, the
     * paging spinner, the caught-up card, the recipe row.
     */
    fun items(state: FreshFeedState, showTeaser: Boolean, showMovedLine: Boolean = false): List<Item> {
        val out = ArrayList<Item>(state.rows.size + 5)
        if (showMovedLine) out += Item.MovedLine
        if (showTeaser) out += Item.Teaser
        state.rows.forEachIndexed { index, row ->
            out += when (row) {
                is FreshDividedRow.Row -> Item.Post(row.row.event, index)
                is FreshDividedRow.Divider -> Item.Divider(row.newCount, index)
            }
        }
        if (state.isPaging) out += Item.Paging
        if (state.finishLine.caughtUp) out += Item.CaughtUp
        if (showsRecipeRow(state)) out += Item.RecipeRow(state.recipePicks)
        return out
    }

    /**
     * Every key the screen uses for [items]: the list's own keys plus the
     * recipe tiles' (a nested row, so a separate key space; a recipe shown
     * there must still never share a key with a post).
     */
    fun allKeys(items: List<Item>): List<String> = items.flatMap { item ->
        if (item is Item.RecipeRow) listOf(item.key) + item.recipes.map(::recipeTileKey) else listOf(item.key)
    }

    /**
     * The last post row among the list items [firstVisible]..[lastVisible],
     * as an index into [FreshFeedState.rows] (what `rowAppeared` takes).
     * Null when no post is visible. The last one is enough: paging asks
     * whether the reader is near the end.
     */
    fun lastVisibleRowIndex(items: List<Item>, firstVisible: Int, lastVisible: Int): Int? {
        for (i in minOf(lastVisible, items.lastIndex) downTo maxOf(firstVisible, 0)) {
            (items[i] as? Item.Post)?.let { return it.rowIndex }
        }
        return null
    }

    /**
     * The visible posts as positions in [FreshFeedState.posts], first to
     * last: what the engagement tracker indexes by. The list's own indexes
     * would be off by the teaser and the divider. Null when no post is
     * visible.
     */
    fun visiblePostRange(
        items: List<Item>,
        rows: List<FreshDividedRow<FreshRow>>,
        firstVisible: Int,
        lastVisible: Int,
    ): Pair<Int, Int>? {
        val from = maxOf(firstVisible, 0)
        val to = minOf(lastVisible, items.lastIndex)
        if (from > to) return null
        val positions = (from..to).mapNotNull { i ->
            (items[i] as? Item.Post)?.let { FreshFeedController.postPosition(it.rowIndex, rows) }
        }
        if (positions.isEmpty()) return null
        return positions.first() to positions.last()
    }

    /**
     * The pill was tapped and `showPending()` called: true once the state
     * holds no waiting post, which is the same emission that put them in
     * [FreshFeedState.posts]. The view scrolls to the top only then.
     */
    fun pendingShown(state: FreshFeedState): Boolean = state.pendingNewCount == 0
}
