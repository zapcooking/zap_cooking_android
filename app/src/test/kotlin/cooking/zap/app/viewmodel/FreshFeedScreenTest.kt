package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * How the Fresh screen sits in `FeedScreen`: the content filter does not
 * apply to it, and the parts that are view code (no Compose runs in this
 * suite) are pinned in the source: where the state is collected, what the
 * pill's visibility depends on, which list the chrome follows, and that the
 * composer opened from Fresh is the plain one.
 */
class FreshFeedScreenTest {

    private val mainDir: File = sequenceOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app")
        .map(::File).first { it.isDirectory }
    private val screen = File(mainDir, "ui/screen/FeedScreen.kt").readText()
    private val fresh = File(mainDir, "ui/screen/FreshFeed.kt").readText()

    private fun event(id: Int, kind: Int) = NostrEvent(
        id = id.toString(16).padStart(64, '0'), pubkey = "a".repeat(64), created_at = 1_000L - id,
        kind = kind, tags = emptyList(), content = "post $id", sig = "",
    )

    private val notes = listOf(event(1, 1), event(2, 30023), event(3, 1068), event(4, 1))

    // Ruling 2: the content filter

    @Test
    fun `a stored non-default filter changes nothing on Fresh`() {
        val main = listOf(event(10, 1))
        val relay = listOf(event(11, 1))
        for (filter in FeedContentFilter.entries) {
            val shown = FreshFeedSwitch.shownFeed(FeedType.FRESH, main, relay, filter, notes)
            assertSame("$filter: the posts as the controller holds them", notes, shown)
        }
        // The filters do hold something back elsewhere, so the loop above is not vacuous.
        assertTrue(FeedContentFilter.entries.any { it.kinds() != null && notes.any { post -> post.kind !in it.kinds()!! } })
    }

    @Test
    fun `the filter applies to every other feed, as before`() {
        assertFalse(FreshFeedSwitch.appliesContentFilter(FeedType.FRESH))
        for (type in FeedType.entries - FeedType.FRESH) assertTrue("$type", FreshFeedSwitch.appliesContentFilter(type))

        val main = listOf(event(10, 1), event(12, 1068))
        for (filter in FeedContentFilter.entries) {
            // Pool feeds: eventRepo.feed already has the filter baked in, so it passes through untouched.
            for (type in listOf(FeedType.FOLLOWS, FeedType.FOR_YOU, FeedType.EXTENDED_FOLLOWS, FeedType.LIST)) {
                assertSame("$type $filter", main, FreshFeedSwitch.shownFeed(type, main, notes, filter, emptyList()))
            }
            // Relay-backed feeds: filtered here.
            val kinds = filter.kinds()
            val expected = if (kinds == null) notes else notes.filter { it.kind in kinds }
            for (type in listOf(FeedType.RELAY, FeedType.TRENDING, FeedType.ONLY_FOOD)) {
                assertEquals("$type $filter", expected, FreshFeedSwitch.shownFeed(type, main, notes, filter, emptyList()))
            }
        }
        assertEquals(listOf(notes[2]), FreshFeedSwitch.shownFeed(FeedType.ONLY_FOOD, main, notes, FeedContentFilter.POLLS_ONLY, emptyList()))
    }

    @Test
    fun `the view model's feed is that function, and the filter button is hidden on Fresh`() {
        val vm = File(mainDir, "viewmodel/FeedViewModel.kt").readText()
        assertTrue(vm.contains("FreshFeedSwitch.shownFeed(type, main, relay, contentFilter, fresh.posts)"))
        val button = screen.indexOf("viewModel.setFeedContentFilter(next)")
        val gate = screen.lastIndexOf("if (FreshFeedSwitch.appliesContentFilter(feedType)) {", button)
        assertTrue("the filter button is inside the check", gate in 0 until button && button - gate < 1200)
        assertEquals(1, Regex("""setFeedContentFilter\(""").findAll(screen).count())
        // Engagement and paging read the controller's own posts and rows, never the filtered list.
        val manager = File(mainDir, "viewmodel/FeedSubscriptionManager.kt").readText()
        assertTrue(manager.contains("_feedType.value == FeedType.FRESH -> freshHooks?.posts() ?: emptyList()"))
    }

    // Rider c: the other feeds do not see Fresh

    private fun freshBranch(): String {
        val start = screen.indexOf("} else if (feedType == FeedType.FRESH) {")
        val end = screen.indexOf("} else if (feed.isEmpty()) {", start)
        assertTrue("the Fresh branch comes before the empty state", start in 0 until end)
        return screen.substring(start, end)
    }

    @Test
    fun `Fresh state is collected only inside the Fresh branch`() {
        assertEquals(1, Regex("""viewModel\.freshState""").findAll(screen).count())
        assertTrue(freshBranch().contains("val freshState by viewModel.freshState.collectAsState()"))
        for (call in listOf("freshShowPending()", "freshDismissPendingPill()", "freshRowAppeared(", "freshListState,")) {
            assertEquals(call, 1, screen.split(call).size - 1)
            assertTrue(call, freshBranch().contains(call))
        }
    }

    @Test
    fun `the chrome follows the list that is shown, and only Fresh uses the second list`() {
        assertTrue(screen.contains("val activeListState = if (feedType == FeedType.FRESH) freshListState else listState"))
        // The shared list keeps its own state: the feed-change jump to the top never touches Fresh's.
        assertEquals(1, Regex("""state = listState,""").findAll(screen).count())
        assertFalse(screen.contains("freshListState.scrollToItem"))
        val jump = screen.indexOf("if (feedTypeChanged || listChanged")
        assertTrue(screen.substring(jump, jump + 900).contains("listState.scrollToItem(0)"))
        assertFalse(screen.substring(jump, jump + 900).contains("activeListState"))
    }

    @Test
    fun `both lists draw a post with the same row`() {
        assertEquals(1, Regex("""FeedItem\(\n""").findAll(screen.substringBefore("private fun FeedItem(")).count())
        assertEquals(1, Regex("""FeedArticleItem\(\n""").findAll(screen.substringBefore("private fun FeedItem(")).count())
        assertTrue(screen.contains("feedRow(event)"))
        assertTrue(freshBranch().contains("post = feedRow,"))
    }

    @Test
    fun `no live-now row on Fresh, the memories teaser yes`() {
        assertFalse(freshBranch().contains("LiveNowRow"))
        assertTrue(freshBranch().contains("MemoriesCard("))
        assertFalse(fresh.contains("LiveNowRow"))
    }

    // The pill

    @Test
    fun `the pill shows whenever posts wait, at the top too and whatever Hide forever says`() {
        assertTrue(fresh.contains("visible = state.showsPendingPill,"))
        for (other in listOf("isAtTop", "newNotesButtonHidden", "hideNewNotesButton", "NewNotesButton(")) {
            assertFalse(other, fresh.contains(other))
        }
        assertFalse(freshBranch().contains("newNotesButtonHidden"))
    }

    @Test
    fun `the tap asks for the posts and scrolls only when the state holds them, with no delay`() {
        val tap = fresh.substring(fresh.indexOf("onClick = {\n                scrollWhenShown = true"))
        assertTrue(tap.startsWith("onClick = {\n                scrollWhenShown = true\n                onShowPending()\n            },"))
        val effect = fresh.substring(fresh.indexOf("LaunchedEffect(scrollWhenShown, state.pendingNewCount, state.posts)"))
        assertTrue(effect.contains("if (scrollWhenShown && FreshFeedLayout.pendingShown(state)) {\n            listState.scrollToItem(0)"))
        assertEquals("the only scroll in the file", 1, Regex("""scrollToItem\(|animateScrollToItem\(""").findAll(fresh).count())
        assertFalse(fresh.contains("delay("))
        // Nothing inserts posts but the tap.
        assertEquals(1, Regex("""onShowPending\(\)""").findAll(fresh).count())
    }

    // Rider d: TalkBack

    @Test
    fun `the divider reads its count, the pill has a separate Close action, the card and the recipe row have headings`() {
        val divider = fresh.substring(fresh.indexOf("internal fun FreshNewSinceDivider"), fresh.indexOf("internal fun FreshCaughtUpCard"))
        assertTrue(divider.contains("pluralStringResource(R.plurals.fresh_new_since_last_visit, newCount, newCount)"))
        assertTrue(divider.contains(".clearAndSetSemantics { contentDescription = label }"))

        val card = fresh.substring(fresh.indexOf("internal fun FreshCaughtUpCard"), fresh.indexOf("internal fun FreshRecipeRow"))
        assertTrue(Regex("""fresh_caught_up_title\),.*?Modifier\.semantics \{ heading\(\) \}""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(card))

        val row = fresh.substring(fresh.indexOf("internal fun FreshRecipeRow"), fresh.indexOf("internal fun FreshNewPostsPill"))
        assertTrue(Regex("""fresh_recipes_heading\),.*?\.semantics \{ heading\(\) \}""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(row))

        val pill = fresh.substring(fresh.indexOf("internal fun FreshNewPostsPill"))
        assertTrue(pill.contains(".clickable(role = Role.Button, onClick = onClick)"))
        assertTrue(pill.contains("pluralStringResource(R.plurals.fresh_new_posts, shownCount, shownCount)"))
        val close = pill.substring(pill.indexOf("IconButton(onClick = onDismiss"))
        assertTrue(close.contains("contentDescription = stringResource(R.string.cd_close)"))
        assertTrue("the count's tap target comes first, the Close button is its sibling", pill.indexOf("onClick = onClick") < pill.indexOf("onClick = onDismiss"))
    }

    // The composer

    @Test
    fun `only the composer opened from Fresh offers food tags, and it never asks about them`() {
        val nav = File(mainDir, "Navigation.kt").readText()
        val call = Regex("""composeViewModel\.setFoodTagSuggestions\(\s*feedViewModel\.feedType\.value == FeedType\.FRESH\s*\)""")
        assertEquals("food-tag pills are offered for Fresh only", 1, call.findAll(nav).count())
        assertEquals("and nowhere else", 1, Regex("""setFoodTagSuggestions\(""").findAll(nav).count())
        assertFalse(File(mainDir, "ui/screen/ComposeScreen.kt").readText().contains("FoodTagConfirm"))
    }
}
