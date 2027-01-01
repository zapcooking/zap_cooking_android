package cooking.zap.app.viewmodel

import cooking.zap.app.FeatureFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rider a: switching to Fresh closes the previous feed's live subscription
 * whatever its type, and nothing from the pool streams into a feed list
 * while Fresh is selected.
 *
 * [FeedSubscriptionManager] needs a live relay pool, so it is not built
 * here. What is checked instead: the pure list of subscriptions the switch
 * closes, for every feed type as the manager names its subscriptions; and,
 * in the manager's source, that the switch uses that list, that every path
 * that could reopen a pool feed stops while Fresh is selected, and that the
 * ids `EventRouter` routes into a feed list are all covered. The device
 * checklist has the end-to-end line (Follows → Fresh → Follows).
 */
class FreshFeedSwitchTest {

    private val mainDir: File = sequenceOf("src/main/kotlin/cooking/zap/app", "app/src/main/kotlin/cooking/zap/app")
        .map(::File).first { it.isDirectory }
    private val manager = File(mainDir, "viewmodel/FeedSubscriptionManager.kt").readText()

    private fun body(signature: String): String {
        val start = manager.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        val next = Regex("""\n    (private |internal )?fun """).find(manager, start + signature.length)
        return manager.substring(start, next?.range?.first ?: manager.length)
    }

    /** The live subscription each feed type holds, as the manager names it. */
    private data class Live(val type: FeedType, val feedSubId: String, val relayFeedSubId: String, val liveId: String)

    private val live = listOf(
        Live(FeedType.FOLLOWS, "feed-3", "relay-feed", "feed-3"),
        Live(FeedType.FOR_YOU, "feed-3", "relay-feed", "feed-3"),
        Live(FeedType.EXTENDED_FOLLOWS, "feed-3", "relay-feed", "feed-3"),
        Live(FeedType.LIST, "feed-4", "relay-feed", "feed-4"),
        Live(FeedType.RELAY, "feed-3", "relay-feed-2", "relay-feed-2"),
        Live(FeedType.TRENDING, "feed-3", "trending-feed-5", "trending-feed-5"),
        Live(FeedType.ONLY_FOOD, "feed", "onlyfood-feed-1", "onlyfood-feed-1"),
    )

    @Test
    fun `every feed type is covered by a case`() {
        // LIVE_VIDEO joins FRESH as the exception: both are overlay feeds with
        // no note subscription underneath (discovery rows / curated relay).
        assertEquals(
            FeedType.entries.toSet() - FeedType.FRESH - FeedType.LIVE_VIDEO,
            live.map { it.type }.toSet()
        )
    }

    @Test
    fun `switching to Fresh closes the previous feed's live subscription whatever its type`() {
        val engagement = listOf("engage-7", "engage-poll-votes", "engage-notif")
        for (case in live) {
            val closing = FreshFeedSwitch.poolSubscriptionsToClose(case.feedSubId, case.relayFeedSubId, engagement)
            assertTrue("${case.type}: ${case.liveId} must be closed", case.liveId in closing)
            // The author feed keeps running under a relay-backed feed, so both go every time.
            assertTrue("${case.type}: the author feed", case.feedSubId in closing)
            assertTrue("${case.type}: the relay-backed feed", case.relayFeedSubId in closing)
            assertTrue("${case.type}: paging and prefetches", closing.containsAll(FreshFeedSwitch.FIXED_FEED_SUB_IDS))
            assertTrue("${case.type}: the previous feed's engagement", closing.containsAll(engagement))
            assertEquals("${case.type}: each id once", closing.size, closing.toSet().size)
        }
    }

    @Test
    fun `every subscription id the router puts into a feed list is closed or moved on`() {
        val router = File(mainDir, "viewmodel/EventRouter.kt").readText()
        val isFeedSub = router.substring(router.indexOf("val isFeedSub ="), router.indexOf("if (isRelayFeedSub) {"))
        val fixed = Regex("""subscriptionId == "([^"]+)"""").findAll(isFeedSub).map { it.groupValues[1] }.toList()
        assertEquals(listOf("loadmore", "feed-backfill"), fixed)
        assertTrue(FreshFeedSwitch.FIXED_FEED_SUB_IDS.containsAll(fixed))
        // An older page of a relay-backed feed is stopped before anything else is closed.
        assertTrue(isFeedSub.contains("FeedSubscriptionManager.isRelayLoadMore(subscriptionId)"))
        val suspend = body("private fun suspendPoolFeedsForFresh()")
        assertTrue(suspend.indexOf("stopRelayLoadMore()") in 0 until suspend.indexOf("relayPool.closeOnAllRelays"))
        assertTrue(body("private fun stopRelayLoadMore()").contains("relayPool.closeOnAllRelays(relayLoadMoreSubId)"))
        // The other two are the current feed ids, which the switch moves on.
        assertEquals(1, Regex("""subscriptionId == feedSubId""").findAll(isFeedSub).count())
        assertEquals(1, Regex("""subscriptionId == relayFeedSubId""").findAll(isFeedSub).count())
    }

    @Test
    fun `the switch closes what the list names, moves both feed ids on, and opens no feed`() {
        val suspend = body("private fun suspendPoolFeedsForFresh()")
        val take = suspend.indexOf("FreshFeedSwitch.poolSubscriptionsToClose(feedSubId, relayFeedSubId, activeEngagementSubIds)")
        val moveFeed = suspend.indexOf("feedSubId = \"feed-\$feedGeneration\"")
        val moveRelay = suspend.indexOf("relayFeedSubId = \"relay-feed-\$relayFeedGeneration\"")
        val close = suspend.indexOf("for (subId in closing) relayPool.closeOnAllRelays(subId)")
        assertTrue("ids are taken before they move on", take in 0 until moveFeed && take < moveRelay)
        assertTrue("and closed", close > take)
        for (job in listOf("feedEoseJob", "relayFeedEoseJob", "relayStatusMonitorJob", "forYouSupplementaryJob")) {
            assertTrue("$job is cancelled", suspend.contains("$job?.cancel()"))
        }
        assertTrue(suspend.contains("mainFeedSuspended = true"))
        for (opens in listOf("subscribeByAuthors", "sendToRelayOrEphemeral", "resubscribeFeed(", "restartRelayFeed(", "subscribeRelayFeed(")) {
            assertFalse("the switch must not call $opens", suspend.contains(opens))
        }

        val setFeedType = body("fun setFeedType(type: FeedType)")
        val branch = setFeedType.substring(setFeedType.indexOf("FeedType.FRESH -> {"), setFeedType.indexOf("FeedType.FOR_YOU, FeedType.FOLLOWS"))
        assertTrue(
            "pool feeds close before Fresh opens its socket",
            branch.indexOf("suspendPoolFeedsForFresh()") in 0 until branch.indexOf("freshHooks?.selected()"),
        )
    }

    @Test
    fun `no path reopens a pool feed while Fresh is selected`() {
        // resubscribeFeed is called from reconnects, follow changes and startup retries.
        val resubscribe = body("fun resubscribeFeed()")
        val guard = resubscribe.indexOf("if (_feedType.value == FeedType.FRESH) {")
        assertTrue(guard >= 0)
        assertTrue("the guard returns", resubscribe.substring(guard, guard + 500).contains("return"))
        for (later in listOf("feedGeneration++", "relayPool.closeOnAllRelays", "subscribeByAuthors")) {
            assertTrue("the guard comes before $later", guard < resubscribe.indexOf(later))
        }

        // Reconnect: subscribeFeed returns before resubscribeFeed and restartRelayFeed.
        val subscribe = body("fun subscribeFeed()")
        val afterLanding = subscribe.substring(subscribe.lastIndexOf("if (_feedType.value == FeedType.FRESH) {"))
        assertTrue(afterLanding.indexOf("return") in 0 until afterLanding.indexOf("resubscribeFeed()"))
        // Startup: a Fresh landing subscribes no pool feed.
        val landing = subscribe.substring(subscribe.indexOf("if (landing == FeedType.FRESH) {"), subscribe.indexOf("if (isRelayBackedFeed(landing))"))
        assertTrue(landing.contains("return"))
        for (opens in listOf("resubscribeFeed()", "restartRelayFeed(")) assertFalse(landing.contains(opens))

        // Paging and refresh on the pool do nothing for Fresh.
        assertTrue(body("fun loadMore()").contains("if (_feedType.value == FeedType.FRESH) return"))
        assertTrue(body("fun refreshFeed()").contains("if (type == FeedType.FRESH) return"))
        // Fresh is not a relay-backed feed: restartRelayFeed has no branch for it.
        assertFalse(body("private fun restartRelayFeed(").contains("FeedType.FRESH"))
    }

    @Test
    fun `an author feed picked after Fresh resubscribes, directly or through a relay-backed feed`() {
        val setFeedType = body("fun setFeedType(type: FeedType)")
        val author = setFeedType.substring(setFeedType.indexOf("FeedType.FOR_YOU, FeedType.FOLLOWS, FeedType.EXTENDED_FOLLOWS -> {"))
        val suspended = author.indexOf("if (mainFeedSuspended) {")
        assertTrue(suspended in 0 until author.indexOf("resubscribeFeed()"))
        // Only resubscribeFeed clears the mark, so Fresh → OnlyFood → Follows still resubscribes.
        assertEquals(1, Regex("""mainFeedSuspended = false\n""").findAll(body("fun resubscribeFeed()")).count())
        assertTrue(setFeedType.contains("freshHooks?.deselected()"))
    }

    @Test
    fun `engagement for Fresh rows reads Fresh's own list`() {
        val shown = body("private fun shownFeedEvents()")
        assertTrue(shown.contains("_feedType.value == FeedType.FRESH -> freshHooks?.posts() ?: emptyList()"))
        assertTrue(body("fun subscribeEngagementForFeed()").contains("val feedEvents = shownFeedEvents()"))
        assertTrue(body("fun onViewportChanged(").contains("val feedEvents = shownFeedEvents()"))
    }

    // Kind plumbing (iOS `kindPlumbing`, `shipsOn`)

    @Test
    fun `Fresh cannot be selected while the flag is off`() {
        fun selectable(type: FeedType, on: Boolean) = FreshFeedSwitch.selectable(type, freshEnabled = on, onlyFoodEnabled = on, trendingEnabled = on, forYouEnabled = on)
        val switched = setOf(FeedType.FRESH, FeedType.ONLY_FOOD, FeedType.TRENDING, FeedType.FOR_YOU)
        for (type in FeedType.entries) {
            assertTrue(selectable(type, on = true))
            assertEquals("$type", type !in switched, selectable(type, on = false))
        }
        val setFeedType = body("fun setFeedType(type: FeedType)")
        assertTrue(
            "the check is the first thing setFeedType does",
            setFeedType.indexOf("if (!FreshFeedSwitch.selectable(type)) return") in
                0 until setFeedType.indexOf("val prev"),
        )
        // The picker entry is behind the same flag.
        val screen = File(mainDir, "ui/screen/FeedScreen.kt").readText()
        val entry = screen.indexOf("viewModel.setFeedType(FeedType.FRESH)")
        val gate = screen.lastIndexOf("FeatureFlags.FRESH_FEED_ENABLED", entry)
        assertTrue(gate in 0 until entry && entry - gate < 600)
        assertEquals(1, Regex("""setFeedType\(FeedType\.FRESH\)""").findAll(screen).count())
    }

    @Test
    fun `ships on, without a login to the feed relay`() {
        assertTrue(FeatureFlags.FRESH_FEED_ENABLED)
        assertFalse(FeatureFlags.FEED_RELAY_LOGIN_ENABLED)
    }

    @Test
    fun `the author feed counts as closed whenever nothing subscribes it`() {
        // A relay-backed landing (OnlyFood) opens no author feed, and neither does
        // resubscribeFeed while a relay-backed feed or Live Video shows. The next
        // author feed picked must subscribe, or Follows shows only stored posts.
        val subscribe = body("fun subscribeFeed()")
        val landing = subscribe.substring(subscribe.indexOf("if (isRelayBackedFeed(landing)) {"), subscribe.indexOf("// Author / List landing"))
        assertTrue(landing.contains("mainFeedSuspended = true"))
        val resubscribe = body("fun resubscribeFeed()")
        for (branch in listOf("FeedType.RELAY, FeedType.TRENDING, FeedType.ONLY_FOOD, FeedType.FRESH -> {", "FeedType.LIVE_VIDEO -> {")) {
            val at = resubscribe.indexOf(branch)
            assertTrue(branch, at > 0)
            assertTrue(branch, resubscribe.substring(at, resubscribe.indexOf("return", at)).contains("mainFeedSuspended = true"))
        }
    }

    // The feed choice: the rules are in FeedChoiceStoreTest, the wiring is here.

    @Test
    fun `the landing feed and every pick are the signed-in account's`() {
        assertTrue(body("private fun resolveInitialFeedType()").contains("feedChoice.landing(keyRepo.getPubkeyHex())"))
        assertFalse("landing on a feed saves no choice", body("private fun resolveInitialFeedType()").contains("persistFeedSelection("))
        val persist = body("private fun persistFeedSelection(")
        assertTrue(persist.contains("val pubkey = keyRepo.getPubkeyHex() ?: return"))
        assertTrue(persist.contains("feedChoice.save(pubkey,"))
        assertTrue(body("fun setFeedType(type: FeedType)").contains("persistFeedSelection(type)"))
        // An account switch keeps what each account picked.
        val reset = body("fun reset()")
        assertTrue(reset.contains("hasResolvedInitialFeed = false"))
        for (erases in listOf("prefs.edit()", "feedChoice.")) assertFalse(erases, reset.contains(erases))
    }

    @Test
    fun `the one-time write runs when the app opens, and a removed account is forgotten`() {
        val vm = File(mainDir, "viewmodel/FeedViewModel.kt").readText()
        val migrate = vm.indexOf("migrate(accounts = keyRepo.getAccountList().map { it.pubkeyHex }, activePubkey = keyRepo.getPubkeyHex())")
        assertTrue("before the manager that resolves the landing feed", migrate in 1 until vm.indexOf("val feedSub: FeedSubscriptionManager"))
        val keys = File(mainDir, "repo/KeyRepository.kt").readText()
        val remove = keys.substring(keys.indexOf("fun removeAccount("), keys.indexOf("fun updateAccountMetadata("))
        assertTrue(remove.contains("feedChoice.forget(pubkeyHex)"))
        assertFalse("accounts are only removed one at a time", keys.contains(".clear()"))
    }

    @Test
    fun `OnlyFood, Trending and For You are out of the picker, the routes and Safety while switched off`() {
        val screen = File(mainDir, "ui/screen/FeedScreen.kt").readText()
        val menu = screen.substring(screen.indexOf("expanded = showFeedTypeDropdown"))
        for ((flag, type) in listOf("ONLY_FOOD_ENABLED" to "ONLY_FOOD", "TRENDING_FEED_ENABLED" to "TRENDING", "FOR_YOU_FEED_ENABLED" to "FOR_YOU")) {
            val guarded = Regex("""if \(cooking\.zap\.app\.FeatureFlags\.$flag\) \{\s*DropdownMenuItem\(\s*text = [^\n]*\n\s*onClick = \{\s*showFeedTypeDropdown = false\s*viewModel\.setFeedType\(FeedType\.$type\)""")
            assertEquals(type, 1, guarded.findAll(menu).count())
        }
        val order = Regex("""setFeedType\(FeedType\.(\w+)\)""").findAll(menu.substringBefore("showRelayPicker = true")).map { it.groupValues[1] }
        assertEquals(
            "what is left, Fresh first", listOf("FRESH", "FOLLOWS", "EXTENDED_FOLLOWS", "LIVE_VIDEO"),
            order.filter { FreshFeedSwitch.selectable(FeedType.valueOf(it)) }.toList(),
        )
        val nav = File(mainDir, "Navigation.kt").readText()
        assertTrue(nav.contains("if (FeatureFlags.ONLY_FOOD_ENABLED) composable(Routes.ONLY_FOOD) {"))
        assertEquals("nothing opens the route", 1, Regex("""Routes\.ONLY_FOOD\b""").findAll(nav).count())
        val safety = File(mainDir, "ui/screen/SafetyFiltersTab.kt").readText()
        assertTrue(safety.indexOf("if (FeatureFlags.ONLY_FOOD_ENABLED) {") in 1 until safety.indexOf("R.string.safety_onlyfood_wot_title"))
    }

    @Test
    fun `a line about a feed that is gone never shows over Fresh's own error`() {
        val fresh = File(mainDir, "ui/screen/FreshFeed.kt").readText()
        val failure = fresh.substring(fresh.indexOf("Screen.FAILURE ->"), fresh.indexOf("Screen.EMPTY ->"))
        assertTrue(failure.contains("movedLine = null"))
        assertTrue(File(mainDir, "viewmodel/FeedViewModel.kt").readText().contains("feedSub.movedToFreshLine.reopened(pausedMs)"))
        val resolve = body("private fun resolveInitialFeedType()")
        assertTrue(resolve.indexOf("feedChoice.landing(") in 0 until resolve.indexOf("movedToFreshLine.landed(keyRepo.getPubkeyHex())"))
        assertTrue(resolve.contains("FeedChoiceStore.opens(choice)"))
    }
}
