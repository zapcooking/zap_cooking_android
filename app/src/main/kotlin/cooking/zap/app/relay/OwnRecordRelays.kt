package cooking.zap.app.relay

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip65
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds the relays that hold the signed-in cook's own records, for [OwnRecordReader]:
 * [own] are the ones they save to, and [others] may hold a newer copy.
 *
 * @param exclude relays these records never go to, such as pantry (#174).
 */
class OwnRecordRelays(
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    readTimeouts: OwnRecordReader.Timeouts,
    exclude: Set<String>,
    private val userReadRelaysProvider: () -> List<String>,
) {
    private val excluded = exclude.mapTo(HashSet()) { RelayConfig.normalizeForCompare(it) }

    /** Asked for before the records, so it waits less. */
    private val relayListReader =
        OwnRecordReader(relayPool, readTimeouts.copy(silentMs = minOf(readTimeouts.silentMs, 4_000)))

    /** Write relays found by [own]. Empty when the cook has no relay list. */
    private val found = ConcurrentHashMap<String, List<String>>()

    /**
     * Every relay this cook's records are saved to: their relay list, where other apps and
     * web publish, plus this app's write relays.
     *
     * On a new phone the relay list may not have arrived yet, and the default relays alone
     * would wrongly confirm there's nothing. So it's asked for first, once. The second value
     * is false when that went unanswered.
     */
    suspend fun own(subIdPrefix: String, author: String): Pair<List<String>, Boolean> {
        val pool = relayPool.getWriteRelayUrls()
        var listed = outboxRouter.knownWriteRelays(author) ?: found[author]
        if (listed == null) {
            val read = relayListReader.read(
                subIdPrefix = "${subIdPrefix}relays-",
                author = author,
                filter = Filter(kinds = listOf(10002), authors = listOf(author), limit = 1),
                counted = allowed(pool),
                also = RelayConfig.DEFAULT_INDEXER_RELAYS,
            )
            listed = read.events.firstOrNull()
                ?.let { Nip65.parseRelayList(it) }
                ?.filter { it.write }?.map { it.url }
                .orEmpty()
            if (listed.isEmpty() && !read.complete) return allowed(pool) to false
            found[author] = listed
        }
        return allowed(listed + pool) to true
    }

    /** The default and the cook's read relays, leaving out ones that keep failing. */
    fun others(): List<String> {
        val bad = relayPool.healthTracker?.getBadRelays().orEmpty()
        val urls = RelayConfig.DEFAULTS.filter { it.read }.map { it.url } + userReadRelaysProvider()
        return allowed(urls.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() && it !in bad }).distinct()
    }

    private fun allowed(urls: List<String>) =
        urls.filterNot { RelayConfig.normalizeForCompare(it) in excluded }
}
