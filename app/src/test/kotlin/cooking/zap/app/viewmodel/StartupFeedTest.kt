package cooking.zap.app.viewmodel

import cooking.zap.app.fresh.FreshFeedState
import cooking.zap.app.viewmodel.StartupFeed.Next
import org.junit.Assert.assertEquals
import org.junit.Test

/** When the app stops showing its loading screen. */
class StartupFeedTest {
    private val ownStatus = listOf(FeedType.TRENDING, FeedType.ONLY_FOOD, FeedType.RELAY)
    private val underWay =
        listOf(RelayFeedStatus.Idle, RelayFeedStatus.Connecting, RelayFeedStatus.Subscribing, RelayFeedStatus.Streaming)
    private val over = listOf(
        RelayFeedStatus.NoEvents, RelayFeedStatus.TimedOut, RelayFeedStatus.RateLimited, RelayFeedStatus.Disconnected,
        RelayFeedStatus.BadRelay("made up"), RelayFeedStatus.Cooldown(9), RelayFeedStatus.ConnectionFailed("made up"),
    )

    /** With the shortest time over and no posts. */
    private fun next(type: FeedType, status: RelayFeedStatus, initDone: Boolean, fresh: FreshFeedState = FreshFeedState()) =
        StartupFeed.next(
            minTimeElapsed = true, timedOut = false, initDone = initDone, posts = 0,
            ownMessage = StartupFeed.hasOwnMessage(type, status, fresh, initDone),
        )

    @Test
    fun `a feed that says it failed, or has nothing, opens at once`() {
        for (type in ownStatus) for (status in over) for (done in listOf(true, false)) {
            assertEquals("$type $status, done $done", Next.OPEN_AFTER_A_MOMENT, next(type, status, done))
        }
    }

    @Test
    fun `a feed that is still loading waits for posts`() {
        for (type in ownStatus) for (status in underWay) for (done in listOf(true, false)) {
            assertEquals("$type $status, done $done", Next.WAIT, next(type, status, done))
        }
    }

    @Test
    fun `feeds without a message of their own wait for posts, whatever another feed left behind`() {
        for (type in listOf(FeedType.FOR_YOU, FeedType.EXTENDED_FOLLOWS, FeedType.LIST)) {
            for (status in underWay + over) assertEquals("$type $status", Next.WAIT, next(type, status, initDone = true))
        }
    }

    @Test
    fun `Follows without posts opens as soon as loading is done, not before`() {
        for (status in underWay + over) {
            assertEquals("$status", Next.OPEN_AFTER_A_MOMENT, next(FeedType.FOLLOWS, status, initDone = true))
            assertEquals("$status", Next.WAIT, next(FeedType.FOLLOWS, status, initDone = false))
        }
    }

    @Test
    fun `Fresh goes by its own state, and live video has no posts to wait for`() {
        assertEquals(Next.WAIT, next(FeedType.FRESH, RelayFeedStatus.NoEvents, initDone = true))
        val failed = FreshFeedState(loadFailed = true)
        assertEquals(Next.OPEN_AFTER_A_MOMENT, next(FeedType.FRESH, RelayFeedStatus.Idle, initDone = true, fresh = failed))
        assertEquals(Next.OPEN_AFTER_A_MOMENT, next(FeedType.LIVE_VIDEO, RelayFeedStatus.Idle, initDone = true))
    }

    @Test
    fun `after a switch from live video, the new account's feed is picked first`() {
        for (status in underWay + over) assertEquals("$status", Next.WAIT, next(FeedType.LIVE_VIDEO, status, initDone = false))
    }

    @Test
    fun `everything else is as it was`() {
        fun next(min: Boolean, late: Boolean, done: Boolean, posts: Int) = StartupFeed.next(min, late, done, posts, ownMessage = false)
        // Too soon, whatever has arrived.
        assertEquals(Next.WAIT, next(min = false, late = false, done = true, posts = 50))
        assertEquals(Next.WAIT, StartupFeed.next(false, false, initDone = true, posts = 0, ownMessage = true))
        // A few posts have to wait until loading is done. Five don't.
        assertEquals(Next.WAIT, next(min = true, late = false, done = false, posts = 4))
        assertEquals(Next.OPEN_AFTER_A_MOMENT, next(min = true, late = false, done = true, posts = 1))
        assertEquals(Next.OPEN, next(min = true, late = false, done = false, posts = 5))
        // After the longest wait, anything will do.
        assertEquals(Next.OPEN, next(min = true, late = true, done = true, posts = 0))
        assertEquals(Next.OPEN, next(min = true, late = true, done = false, posts = 1))
        assertEquals(Next.WAIT, next(min = true, late = true, done = false, posts = 0))
    }
}
