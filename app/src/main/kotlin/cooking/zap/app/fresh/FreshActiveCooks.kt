package cooking.zap.app.fresh

import cooking.zap.app.FeatureFlags
import cooking.zap.app.nostr.RecipeDiscoveryHoldOut
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Who has posted in Fresh lately: the "Active in the kitchen" suggestions at sign-up. */
object FreshActiveCooks {
    /** Posts asked for. A handful of cooks write most of them. */
    private const val POSTS = 200
    private const val TIMEOUT_MS = 8_000L

    /**
     * Up to [limit] authors of Fresh's newest posts, newest first. Only posts the
     * Fresh feed itself would show count, and nobody [isHeldOut]. Empty when Fresh is off (nothing is
     * asked then) or doesn't answer. Closes [client].
     */
    suspend fun authors(
        limit: Int,
        enabled: Boolean = FeatureFlags.FRESH_FEED_ENABLED,
        now: () -> Long = { System.currentTimeMillis() / 1000 },
        isHeldOut: (String) -> Boolean = RecipeDiscoveryHoldOut::contains,
        client: () -> FreshRelayClient = { FreshRelayClient() },
    ): List<String> {
        if (!enabled) return emptyList()
        val fresh = client()
        val answer = try {
            withTimeoutOrNull(TIMEOUT_MS) { fresh.feedPage(limit = POSTS) }
        } finally {
            withContext(NonCancellable) { fresh.close() }
        } ?: return emptyList()
        val latest = now() + FreshRelayClient.FUTURE_SKEW_SECONDS
        return answer.events
            .filter { it.created_at <= latest && FreshPosts.passesFreshFilters(it, rules = null, now = now()) }
            .map { it.pubkey }
            .distinct()
            .filterNot(isHeldOut)
            .take(limit)
    }
}
