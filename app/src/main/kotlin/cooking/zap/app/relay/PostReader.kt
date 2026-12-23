package cooking.zap.app.relay

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.MuteRepository
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The relays posts are found on when the app isn't asking for particular authors. */
object PostRelays {
    const val PRIMAL = "wss://relay.primal.net"
    const val DITTO = "wss://relay.ditto.pub"

    /** Posts by hashtag. Run by different people, so one failing doesn't empty a page. */
    val HASHTAGS = listOf(PRIMAL, DITTO)

    /** Ranks posts itself: `sort:hot` and `sort:top` in a search. The only one we know that does. */
    const val TRENDING = DITTO

    private const val CLOSED_HOST = "nostrarchives.com"

    /** Ours until 1.9.1, then every address stopped answering. A cook's own lists can still name it. */
    fun isClosed(url: String): Boolean {
        val host = RelayConfig.normalizeForCompare(url).substringAfter("://").substringBefore('/').substringBefore(':')
        return host == CLOSED_HOST || host.endsWith(".$CLOSED_HOST")
    }
}

/** How one relay answered. */
data class PostRead(
    /** It said it had sent everything. False: it couldn't be reached, refused or went quiet. */
    val finished: Boolean,
    /** Posts it sent, also ones another relay had sent already. */
    val count: Int = 0,
    /** Date everything newer than was sent: the oldest post of the filter that got least far back. */
    val oldest: Long? = null,
)

/**
 * Asks several relays the same thing and says how each one answered, so a relay that is
 * down is never mistaken for one with no posts, and never holds up the others.
 */
class PostReader(
    private val pool: RelayPool,
    private val connectMs: Long = 6_000,
    private val timeoutMs: Long = 10_000,
    private val isGenuine: (NostrEvent) -> Boolean = NostrEvent::verifySignature,
) {
    private class Progress(private val filters: Int) {
        var waitingFor = filters
        @Volatile var failed = false
        var count = 0
        val oldest = arrayOfNulls<Long>(filters)
        var reported = false
        val ended get() = failed || waitingFor <= 0
        fun result() = PostRead(finished = !failed && waitingFor <= 0, count = count, oldest = oldest.filterNotNull().maxOrNull())
    }

    /**
     * Each filter gets its own subscription: [subId], or `subId-0`, `subId-1`... when there
     * is more than one. They stay open, and the caller closes them ([subIds]).
     *
     * [onPost] gets each post once. Accounts the app blocks for everyone and forged posts are
     * left out; the cook's own mutes are for the caller to apply. Null when the posts reach
     * the screen another way.
     *
     * @param retry the cook asked for this: try relays that failed a moment ago as well.
     * @param onRelay called as each relay ends, before the slower ones have.
     */
    suspend fun read(
        subId: String,
        relays: List<String>,
        filters: List<Filter>,
        retry: Boolean = false,
        onRelay: (String, PostRead) -> Unit = { _, _ -> },
        onPost: ((NostrEvent) -> Unit)? = null,
    ): Map<String, PostRead> {
        val subs = subIds(subId, filters)
        val progress = relays.associateWith { Progress(subs.size) }
        val answers = subs.map { pool.watchSubscription(it) }
        val seen = HashSet<String>()

        fun take(i: Int, answer: RelayPool.RelayAnswer) {
            val until = filters[i].until
            val relay = progress[answer.relayUrl] ?: return
            if (relay.ended) return
            val event = answer.event
            when {
                answer.refused -> relay.failed = true
                event == null -> relay.waitingFor--
                // A relay that ignores `until` would be paged through forever.
                until != null && event.created_at > until -> Unit
                else -> {
                    relay.count++
                    relay.oldest[i] = minOf(relay.oldest[i] ?: event.created_at, event.created_at)
                    if (onPost != null && event.id !in seen && !MuteRepository.isAppBlocked(event) && isGenuine(event)) {
                        seen.add(event.id)
                        onPost(event)
                    }
                }
            }
        }

        for (url in relays) {
            pool.pinEphemeral(url)
            // Otherwise a relay that failed a moment ago is left alone: every page opened
            // would wait for it.
            if (retry) pool.clearCooldown(url)
        }
        try {
            coroutineScope {
                for ((url, relay) in progress) launch { if (!ask(url, subs, filters)) relay.failed = true }
                withTimeoutOrNull(timeoutMs) {
                    while (true) {
                        answers.forEachIndexed { i, channel ->
                            while (true) take(i, channel.tryReceive().getOrNull() ?: break)
                        }
                        for ((url, relay) in progress) {
                            // Refused or dropped the connection, just now or a moment ago.
                            if (!relay.ended && pool.getRelayCooldownRemaining(url) > 0) relay.failed = true
                            if (relay.ended && !relay.reported) {
                                relay.reported = true
                                onRelay(url, relay.result())
                            }
                        }
                        if (progress.values.all { it.ended }) break
                        delay(POLL_MS)
                    }
                }
                coroutineContext.cancelChildren()
            }
        } finally {
            for (sub in subs) pool.unwatchSubscription(sub)
            for (url in relays) pool.unpinEphemeral(url)
        }
        return progress.mapValues { it.value.result() }
    }

    /** False when [url] can't be reached. */
    private suspend fun ask(url: String, subs: List<String>, filters: List<Filter>): Boolean =
        pool.getRelayCooldownRemaining(url) == 0 &&
            pool.awaitRelayConnected(url, connectMs) &&
            subs.indices.all { pool.askRelay(url, subs[it], listOf(filters[it]), skipBadCheck = true) }

    companion object {
        private const val POLL_MS = 50L

        fun subIds(subId: String, filters: List<Filter>): List<String> =
            if (filters.size == 1) listOf(subId) else filters.indices.map { "$subId-$it" }
    }
}

/**
 * Where the next older page starts when several relays are read together.
 *
 * Relays hold different amounts: the newest 100 food posts can cover 4 hours on one and 13
 * on another. Starting below the oldest post on screen would skip 9 hours of the first. So
 * the next page starts where the relay that got least far back stopped. The others send
 * some posts again, which are dropped by id.
 */
class PostPages {
    private val oldest = HashMap<String, Long>()
    private val ended = HashSet<String>()
    private val failed = HashSet<String>()

    /** Record what one relay sent, for the first page and every one after it. */
    @Synchronized
    fun record(url: String, read: PostRead) {
        if (!read.finished) {
            // Left out until it answers again: it must not hold the others back.
            failed.add(url)
            return
        }
        failed.remove(url)
        val sent = read.oldest
        if (sent == null) ended.add(url) else {
            ended.remove(url)
            oldest[url] = minOf(oldest[url] ?: sent, sent)
        }
    }

    /** Ask for posts up to and including this second. Null when no relay has more. */
    @Synchronized
    fun nextUntil(): Long? {
        val more = oldest.filterKeys { it !in ended }
        // With nobody answering, carry on from where they were.
        return more.filterKeys { it !in failed }.ifEmpty { more }.values.maxOrNull()?.minus(1)
    }

    /** The relays have sent all they have. */
    @Synchronized
    fun atEnd(): Boolean = ended.isNotEmpty() && nextUntil() == null

    @Synchronized
    fun clear() {
        oldest.clear()
        ended.clear()
        failed.clear()
    }
}
