package cooking.zap.app.fresh

import cooking.zap.app.fresh.FreshFeedLayout.Item
import cooking.zap.app.fresh.FreshFeedLayout.Screen
import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the Fresh screen draws for a state: the screen choice, the list's
 * items and keys, and the index translation for paging and engagement.
 * Pure: no socket, no Compose.
 */
class FreshFeedLayoutTest {

    private var n = 0

    private fun event(createdAt: Long, kind: Int = 1, tags: List<List<String>> = emptyList()): NostrEvent {
        n += 1
        return NostrEvent(
            id = n.toString(16).padStart(64, '0'), pubkey = "a".repeat(64), created_at = createdAt,
            kind = kind, tags = tags, content = "post $n", sig = "",
        )
    }

    private fun recipe(createdAt: Long, d: String) =
        event(createdAt, kind = 30023, tags = listOf(listOf("d", d), listOf("t", "zapcooking")))

    /** A loaded state showing [posts], newest first, with the divider placed by [mark]. */
    private fun loaded(
        posts: List<NostrEvent>,
        mark: Long? = null,
        finished: Boolean = false,
        recipes: List<NostrEvent> = emptyList(),
        isPaging: Boolean = false,
        pending: Int = 0,
    ) = FreshFeedState(
        posts = posts,
        rows = FreshDivider.withDivider(posts.map(::FreshRow), mark),
        hasLoaded = true,
        isPaging = isPaging,
        finishLine = FreshFinishLine.of(finished),
        recipePicks = recipes,
        visitMark = mark,
        pendingNewCount = pending,
        showsPendingPill = pending > 0,
    )

    // Screen choice

    @Test
    fun `before the first answer the spinner shows, not an empty list`() {
        assertEquals(Screen.LOADING, FreshFeedLayout.screen(FreshFeedState()))
        assertEquals(Screen.LOADING, FreshFeedLayout.screen(FreshFeedState(isLoading = true)))
    }

    @Test
    fun `a first page that failed with nothing to show is the failure message`() {
        val state = FreshFeedState(hasLoaded = true, loadFailed = true)
        assertEquals(Screen.FAILURE, FreshFeedLayout.screen(state))
        // Retrying: the message stays under the refresh indicator, no flash of the spinner.
        assertEquals(Screen.FAILURE, FreshFeedLayout.screen(state.copy(isRefreshing = true)))
    }

    @Test
    fun `a first page that answered with nothing is the empty message`() {
        assertEquals(Screen.EMPTY, FreshFeedLayout.screen(FreshFeedState(hasLoaded = true)))
    }

    @Test
    fun `the startup screen hands over once Fresh has anything to say, posts or not`() {
        assertFalse(FreshFeedLayout.settled(FreshFeedState()))
        assertFalse(FreshFeedLayout.settled(FreshFeedState(isLoading = true)))
        assertTrue("offline: Fresh's own failure message", FreshFeedLayout.settled(FreshFeedState(hasLoaded = true, loadFailed = true)))
        assertTrue(FreshFeedLayout.settled(FreshFeedState(hasLoaded = true)))
        assertTrue(FreshFeedLayout.settled(loaded(listOf(event(10)))))

        // StartupFeedTest checks the rules. This checks that the screen uses them.
        val loading = sequenceOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app")
            .map { java.io.File(it, "ui/screen/LoadingScreen.kt") }.first { it.isFile }.readText()
        assertTrue(loading.contains("val ownMessage = StartupFeed.hasOwnMessage(feedType, relayFeedStatus, freshState, initDone)"))
        assertTrue(loading.contains("ownMessage = ownMessage,"))
    }

    @Test
    fun `posts show the list, also while a refresh runs or after one failed`() {
        val posts = listOf(event(30), event(20))
        assertEquals(Screen.LIST, FreshFeedLayout.screen(loaded(posts)))
        assertEquals(Screen.LIST, FreshFeedLayout.screen(loaded(posts).copy(isRefreshing = true)))
        assertEquals(Screen.LIST, FreshFeedLayout.screen(loaded(posts).copy(loadFailed = true)))
        assertEquals(Screen.LIST, FreshFeedLayout.screen(loaded(posts).copy(isLoading = true)))
    }

    @Test
    fun `no post but posts waiting behind the pill shows the list, so the pill can be tapped`() {
        assertEquals(Screen.LIST, FreshFeedLayout.screen(loaded(emptyList(), pending = 2)))
        assertEquals(Screen.LIST, FreshFeedLayout.screen(loaded(emptyList(), pending = 2).copy(loadFailed = true)))
    }

    @Test
    fun `no post at the end of the window shows the list, for the caught-up card`() {
        assertEquals(Screen.LIST, FreshFeedLayout.screen(loaded(emptyList(), finished = true)))
    }

    // Items

    @Test
    fun `the list is the teaser, the rows with the divider, the spinner, the card, the recipe row`() {
        val posts = listOf(event(50), event(40), event(30), event(20))
        val recipes = listOf(recipe(5, "soup"), recipe(4, "bread"))
        val state = loaded(posts, mark = 30, finished = true, recipes = recipes, isPaging = true)
        val items = FreshFeedLayout.items(state, showTeaser = true)
        assertEquals(
            listOf(
                Item.Teaser,
                Item.Post(posts[0], rowIndex = 0),
                Item.Post(posts[1], rowIndex = 1),
                Item.Divider(newCount = 2, rowIndex = 2),
                Item.Post(posts[2], rowIndex = 3),
                Item.Post(posts[3], rowIndex = 4),
                Item.Paging,
                Item.CaughtUp,
                Item.RecipeRow(recipes),
            ),
            items,
        )
        assertEquals(Item.Post(posts[0], 0), FreshFeedLayout.items(state, showTeaser = false).first())
        assertEquals("the line about a feed that is gone tops it all", listOf(Item.MovedLine) + items, FreshFeedLayout.items(state, showTeaser = true, showMovedLine = true))
    }

    @Test
    fun `no card and no recipe row before the end, no spinner unless paging`() {
        val items = FreshFeedLayout.items(loaded(listOf(event(30), event(20)), recipes = listOf(recipe(5, "soup"))), showTeaser = false)
        assertTrue(items.all { it is Item.Post })
    }

    @Test
    fun `the recipe row is hidden when there is no recipe to show`() {
        val state = loaded(listOf(event(30)), finished = true, recipes = emptyList())
        assertFalse(FreshFeedLayout.showsRecipeRow(state))
        val items = FreshFeedLayout.items(state, showTeaser = false)
        assertEquals(Item.CaughtUp, items.last())
        assertTrue(items.none { it is Item.RecipeRow })
        assertTrue(FreshFeedLayout.showsRecipeRow(state.copy(recipePicks = listOf(recipe(5, "soup")))))
    }

    @Test
    fun `an article row and a note row have different content types`() {
        assertEquals("article", Item.Post(recipe(5, "soup"), 0).contentType)
        assertEquals("post", Item.Post(event(5), 0).contentType)
        assertEquals("post", Item.Post(event(5, kind = 1068), 0).contentType)
    }

    // Rider a: keys

    @Test
    fun `keys are unique over a post, the divider, the caught-up card and a recipe row`() {
        val posts = listOf(event(50), event(40), event(30))
        val recipes = listOf(recipe(5, "soup"), recipe(4, "bread"))
        val state = loaded(posts, mark = 40, finished = true, recipes = recipes, isPaging = true)
        val items = FreshFeedLayout.items(state, showTeaser = true)
        assertTrue(items.any { it is Item.Divider } && items.any { it is Item.CaughtUp } && items.any { it is Item.RecipeRow })

        val listKeys = items.map { it.key }
        assertEquals("list keys", listKeys.size, listKeys.toSet().size)
        val all = FreshFeedLayout.allKeys(items)
        assertEquals(listKeys.size + recipes.size, all.size)
        assertEquals("list and tile keys", all.size, all.toSet().size)

        // Posts by event id; the rest fixed; tiles in their own space.
        assertEquals(posts.map { it.id }, items.filterIsInstance<Item.Post>().map { it.key })
        assertEquals(FreshFeedLayout.KEY_DIVIDER, items.first { it is Item.Divider }.key)
        assertEquals(FreshFeedLayout.KEY_CAUGHT_UP, Item.CaughtUp.key)
        assertEquals(FreshFeedLayout.KEY_RECIPE_ROW, Item.RecipeRow(recipes).key)
        assertEquals("recipe:${recipes[0].id}", FreshFeedLayout.recipeTileKey(recipes[0]))
    }

    @Test
    fun `a recipe that is both a post and a tile still has two different keys`() {
        // The controller keeps a recipe the feed shows out of the picks; the keys must not depend on that.
        val soup = recipe(40, "soup")
        val state = loaded(listOf(soup), finished = true, recipes = listOf(soup))
        val all = FreshFeedLayout.allKeys(FreshFeedLayout.items(state, showTeaser = false))
        assertEquals(all.size, all.toSet().size)
    }

    // Index translation

    @Test
    fun `the last visible row index skips the teaser, the divider and the cards`() {
        val posts = listOf(event(50), event(40), event(30), event(20))
        val state = loaded(posts, mark = 30, finished = true, recipes = listOf(recipe(5, "soup")))
        val items = FreshFeedLayout.items(state, showTeaser = true)
        // items: 0 teaser, 1 post(row 0), 2 post(row 1), 3 divider(row 2), 4 post(row 3), 5 post(row 4), 6 card, 7 recipes
        assertEquals(0, FreshFeedLayout.lastVisibleRowIndex(items, 0, 1))
        assertEquals(1, FreshFeedLayout.lastVisibleRowIndex(items, 0, 3))
        assertEquals(3, FreshFeedLayout.lastVisibleRowIndex(items, 2, 4))
        assertEquals(4, FreshFeedLayout.lastVisibleRowIndex(items, 5, 7))
        assertNull(FreshFeedLayout.lastVisibleRowIndex(items, 0, 0))
        assertNull(FreshFeedLayout.lastVisibleRowIndex(items, 6, 7))
        // A stale range past the end of a list that shrank.
        assertEquals(4, FreshFeedLayout.lastVisibleRowIndex(items, 5, 40))
        assertNull(FreshFeedLayout.lastVisibleRowIndex(items, 30, 40))
        // The row index is what the controller's paging takes: it maps to the post's position.
        assertEquals(3, FreshFeedController.postPosition(4, state.rows))
    }

    @Test
    fun `the visible post range is in post positions, not list indexes`() {
        val posts = listOf(event(50), event(40), event(30), event(20))
        val state = loaded(posts, mark = 30)
        val items = FreshFeedLayout.items(state, showTeaser = true)
        // List indexes 1..5 are posts 0..3 with the divider between: the list's own indexes would be off by one, then two.
        assertEquals(0 to 3, FreshFeedLayout.visiblePostRange(items, state.rows, 0, 5))
        assertEquals(1 to 2, FreshFeedLayout.visiblePostRange(items, state.rows, 2, 4))
        assertEquals(2 to 3, FreshFeedLayout.visiblePostRange(items, state.rows, 3, 5))
        assertNull(FreshFeedLayout.visiblePostRange(items, state.rows, 0, 0))
        assertNull(FreshFeedLayout.visiblePostRange(items, state.rows, 3, 3))
        assertNull(FreshFeedLayout.visiblePostRange(items, state.rows, 9, 12))
        for ((from, to) in listOf(0 to 5, 2 to 4)) {
            val (first, last) = FreshFeedLayout.visiblePostRange(items, state.rows, from, to)!!
            assertEquals((items[maxOf(from, 1)] as Item.Post).event, state.posts[first])
            assertEquals((items[to] as Item.Post).event, state.posts[last])
        }
    }

    // Rider b: the pill

    @Test
    fun `the tap scrolls only once no post is waiting`() {
        val posts = listOf(event(30), event(20))
        val waiting = loaded(posts, pending = 2)
        assertFalse(FreshFeedLayout.pendingShown(waiting))
        val shown = loaded(listOf(event(50), event(40)) + posts)
        assertTrue(FreshFeedLayout.pendingShown(shown))
    }
}
