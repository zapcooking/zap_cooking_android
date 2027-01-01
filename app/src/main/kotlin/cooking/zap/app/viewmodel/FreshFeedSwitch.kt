package cooking.zap.app.viewmodel

import cooking.zap.app.FeatureFlags
import cooking.zap.app.nostr.NostrEvent

/**
 * The Fresh feed as [FeedSubscriptionManager] sees it. Fresh has its own
 * socket and its own list (`fresh/FreshFeedController`); the manager only
 * tells it when it is shown, and reads its rows for the engagement queries.
 */
interface FreshFeedHooks {
    /** Fresh became the selected feed. */
    fun selected()

    /** Another feed was picked. */
    fun deselected()

    /** The rows Fresh shows now. */
    fun posts(): List<NostrEvent>

    /** Account switch: drop the list and close the socket. */
    fun reset()
}

/**
 * What changes on the shared relay pool when Fresh is picked. Pure, so the
 * hermetic suite can check it for every feed type: the manager itself needs
 * a live pool.
 */
internal object FreshFeedSwitch {

    /**
     * Whether the content filter (All / Notes / Gallery / Polls) applies to
     * [type]. Not to Fresh: its rows, the divider's count and the paging and
     * engagement indexes are all built from the unfiltered posts, so a filter
     * would make them disagree. The button is hidden there and a filter
     * stored from another feed is ignored.
     */
    fun appliesContentFilter(type: FeedType): Boolean = type != FeedType.FRESH

    /**
     * The list `FeedViewModel.feed` exposes for [type] (the body of its
     * combine, moved here unchanged for the other feeds so it can be tested).
     *
     * Fresh: [freshPosts] as they are, whatever [contentFilter] is stored.
     *
     * ONLY_FOOD is relay-backed (a dedicated #t query), like RELAY/TRENDING.
     * [main] (`eventRepo.feed`) already has the content filter baked in
     * (`setKindFilter`), but [relay] (`relayFeed`) doesn't go through that
     * path, so the notes/gallery/polls toggle silently did nothing on
     * relay-backed feed types: `kinds()` is applied here only for those,
     * leaving the already-filtered main path untouched (no redundant
     * per-emission pass).
     */
    fun shownFeed(
        type: FeedType,
        main: List<NostrEvent>,
        relay: List<NostrEvent>,
        contentFilter: FeedContentFilter,
        freshPosts: List<NostrEvent>,
    ): List<NostrEvent> {
        if (!appliesContentFilter(type)) return freshPosts
        val relayBacked = type == FeedType.RELAY || type == FeedType.TRENDING || type == FeedType.ONLY_FOOD
        if (!relayBacked) return main
        val kinds = contentFilter.kinds()
        return if (kinds == null) relay else relay.filter { it.kind in kinds }
    }

    /**
     * Subscription ids whose events `EventRouter` puts into a feed list
     * whatever the current generation is, plus the list feed's prefetches. An older
     * page of a relay-backed feed has a name of its own, and the switch stops it first.
     */
    val FIXED_FEED_SUB_IDS = listOf("loadmore", "feed-backfill", "list-prefetch", "list-prefetch-more")

    /**
     * Every pool subscription to close when Fresh becomes the selected feed,
     * whatever feed was showing: the author feed ([feedSubId]: For You,
     * Follows, Extended, List; it keeps running under a relay-backed feed
     * too), the relay-backed feed ([relayFeedSubId]: a relay or relay set,
     * Trending, OnlyFood), their paging, and the previous feed's engagement
     * queries. Nothing from the pool streams into a feed list after this.
     */
    fun poolSubscriptionsToClose(
        feedSubId: String,
        relayFeedSubId: String,
        engagementSubIds: Collection<String>,
    ): List<String> = (listOf(feedSubId, relayFeedSubId) + FIXED_FEED_SUB_IDS + engagementSubIds).distinct()

    /** May [type] be selected at all? */
    fun selectable(
        type: FeedType,
        freshEnabled: Boolean = FeatureFlags.FRESH_FEED_ENABLED,
        onlyFoodEnabled: Boolean = FeatureFlags.ONLY_FOOD_ENABLED,
        trendingEnabled: Boolean = FeatureFlags.TRENDING_FEED_ENABLED,
        forYouEnabled: Boolean = FeatureFlags.FOR_YOU_FEED_ENABLED,
    ): Boolean = when (type) {
        FeedType.FRESH -> freshEnabled
        FeedType.ONLY_FOOD -> onlyFoodEnabled
        FeedType.TRENDING -> trendingEnabled
        FeedType.FOR_YOU -> forYouEnabled
        else -> true
    }
}
