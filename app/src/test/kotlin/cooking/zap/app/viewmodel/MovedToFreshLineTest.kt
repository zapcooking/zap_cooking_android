package cooking.zap.app.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When the line for someone whose feed left the app shows, and when it goes. */
class MovedToFreshLineTest {
    private val a = "aa".repeat(32)
    private val b = "bb".repeat(32)
    private val store = FeedChoiceStore(FakeSharedPreferences()).apply { migrate(emptyList(), null) }

    /** The app starts, with [pubkey] signed in. */
    private fun start(pubkey: String) = MovedToFreshLine(store).also {
        store.landing(pubkey, freshEnabled = true, onlyFoodEnabled = false, trendingEnabled = false, forYouEnabled = false)
        it.landed(pubkey)
    }

    private fun had(pubkey: String, type: FeedType) = store.save(pubkey, FeedChoiceStore.Choice(type))

    @Test
    fun `it stays while the app is open, and is gone the next time`() {
        had(a, FeedType.ONLY_FOOD)
        val line = start(a)
        line.onScreen()
        assertEquals(FeedType.ONLY_FOOD, line.from.value)
        assertNull("a restart", start(a).from.value)
        line.reopened(MovedToFreshLine.AWAY_MS)
        assertNull("back after a while", line.from.value)
    }

    @Test
    fun `a photo picker, a permission question or a signer app doesn't take it away`() {
        had(a, FeedType.ONLY_FOOD)
        val line = start(a)
        line.onScreen()
        for (away in listOf(0L, 3_000L, MovedToFreshLine.AWAY_MS - 1)) {
            line.reopened(away)
            assertEquals("$away ms", FeedType.ONLY_FOOD, line.from.value)
        }
    }

    @Test
    fun `it waits for Fresh to load, however often the app is opened`() {
        had(a, FeedType.TRENDING)
        val line = start(a)
        line.reopened(MovedToFreshLine.AWAY_MS)
        assertEquals(FeedType.TRENDING, line.from.value)
        assertEquals(FeedType.TRENDING, start(a).from.value)
    }

    @Test
    fun `closed, it doesn't come back`() {
        had(a, FeedType.ONLY_FOOD)
        val line = start(a)
        line.close()
        assertNull(line.from.value)
        assertNull(start(a).from.value)
    }

    @Test
    fun `each account gets its own, and only for the feed it had`() {
        had(a, FeedType.ONLY_FOOD)
        val line = start(a)
        line.onScreen()
        line.landed(null)
        assertNull(line.from.value)
        had(b, FeedType.TRENDING)
        assertEquals(FeedType.TRENDING, start(b).from.value)
        assertNull("a new account", start("cc".repeat(32)).from.value)
    }
}
