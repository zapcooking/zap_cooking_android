package cooking.zap.app.viewmodel

import cooking.zap.app.fresh.FreshFeedLayout
import cooking.zap.app.fresh.FreshFeedState

/** When the loading screen hands over to the feed the app opens on. */
internal object StartupFeed {

    /**
     * The feed screen has something to say without any posts: that there are none, or that they
     * couldn't be loaded. Waiting for posts would only keep that from the reader.
     */
    fun hasOwnMessage(type: FeedType, status: RelayFeedStatus, fresh: FreshFeedState, initDone: Boolean): Boolean = when (type) {
        FeedType.FRESH -> FreshFeedLayout.settled(fresh)
        FeedType.TRENDING, FeedType.ONLY_FOOD, FeedType.RELAY -> when (status) {
            RelayFeedStatus.Idle, RelayFeedStatus.Connecting, RelayFeedStatus.Subscribing, RelayFeedStatus.Streaming -> false
            RelayFeedStatus.NoEvents, RelayFeedStatus.TimedOut, RelayFeedStatus.RateLimited, RelayFeedStatus.Disconnected,
            is RelayFeedStatus.BadRelay, is RelayFeedStatus.Cooldown, is RelayFeedStatus.ConnectionFailed -> true
        }
        // Lists streams, not posts, and says so when nobody is live.
        FeedType.LIVE_VIDEO -> initDone
        // Nobody followed, or nobody who posted lately: the feed says so once loading is done.
        FeedType.FOLLOWS -> initDone
        FeedType.FOR_YOU, FeedType.EXTENDED_FOLLOWS, FeedType.LIST -> false
    }

    enum class Next { WAIT, OPEN, OPEN_AFTER_A_MOMENT }

    /** [minTimeElapsed] and [timedOut]: the loading screen has been up for its shortest, and its longest, time. */
    fun next(minTimeElapsed: Boolean, timedOut: Boolean, initDone: Boolean, posts: Int, ownMessage: Boolean): Next = when {
        timedOut && (initDone || posts > 0 || ownMessage) -> Next.OPEN
        // A relay that can't be used never gets as far as done.
        minTimeElapsed && (ownMessage || (initDone && posts > 0)) -> Next.OPEN_AFTER_A_MOMENT
        // Enough to show a useful feed. The rest arrives while it's open.
        minTimeElapsed && posts >= 5 -> Next.OPEN
        else -> Next.WAIT
    }
}
