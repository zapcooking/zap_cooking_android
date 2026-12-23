package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where OnlyFood's first older page starts when no relay has answered yet, with only saved
 * posts on screen. After that [cooking.zap.app.relay.PostPages] keeps track per relay.
 */
class OnlyFoodPagingTest {

    @Test
    fun pageBounds_haveNoSinceFloor() {
        // The fix: no `since` window floor — `until` + limit walk backwards.
        assertNull(pageBoundsBehind(1_000).since)
    }

    @Test
    fun pageBounds_untilExcludesBoundarySecond() {
        // until = oldest - 1 strictly excludes the boundary second, so the next
        // page can't collide with the one that established `oldest`.
        assertEquals(999L, pageBoundsBehind(1_000).until)
    }

    // ---- cursor isolation: keyword-only firehose events must not move `oldest` ----

    /** [createdAt] with an optional food `#t` tag (tagged = hashtag-reachable). */
    private fun ev(createdAt: Long, foodTag: Boolean) = NostrEvent(
        id = "e$createdAt-$foodTag",
        pubkey = "pk",
        created_at = createdAt,
        kind = 1,
        tags = if (foodTag) listOf(listOf("t", "foodstr")) else emptyList(),
        content = "",
        sig = "",
    )

    @Test
    fun cursor_ignoresOlderKeywordOnlyFirehoseEvent_theDeepPagingHole() {
        // Hashtag notes bottom out at t=1000. A keyword-only firehose note (no `#t`)
        // sits OLDER at t=500. The old `min(seen)` cursor would jump `until` to 499,
        // skipping every hashtag note in (500, 1000] on the next PAGE — the hole.
        // The fix pins the cursor to the oldest hashtag-reachable note (1000).
        val seen = listOf(
            ev(3_000, foodTag = true),
            ev(1_000, foodTag = true),
            ev(500, foodTag = false), // keyword-only firehose candidate, older
        )
        assertEquals(1_000L, oldestPageableCreatedAt(seen))
    }

    @Test
    fun cursor_countsFirehoseGrabbedTaggedEvent() {
        // A firehose note that ALSO carries a food tag IS hashtag-reachable, so it must
        // stay counted (min over ALL tagged events): the page then asks strictly below it.
        val seen = listOf(
            ev(3_000, foodTag = true),
            ev(800, foodTag = true), // "grabbed by firehose" but tagged → still the floor
        )
        assertEquals(800L, oldestPageableCreatedAt(seen))
    }

    @Test
    fun cursor_isNullWhenNoHashtagReachableEvent() {
        // All keyword-only (no `#t`): the hashtag PAGE has nothing to page → no-op.
        assertNull(oldestPageableCreatedAt(listOf(ev(900, foodTag = false), ev(400, foodTag = false))))
        assertNull(oldestPageableCreatedAt(emptyList()))
    }

    @Test
    fun pageUntil_isMonotonicallyDecreasing_acrossSuccessivePages() {
        // Throttle-safety: feed each page's landed-oldest back in; `until` must
        // strictly decrease every time so no two page queries are identical.
        val oldests = listOf(5_000L, 4_900L, 4_899L, 1L)
        val untils = oldests.map { pageBoundsBehind(it).until }
        assertEquals(listOf(4_999L, 4_899L, 4_898L, 0L), untils)
        for (i in 1 until untils.size) {
            assertTrue("page $i until must decrease", untils[i] < untils[i - 1])
        }
    }
}
