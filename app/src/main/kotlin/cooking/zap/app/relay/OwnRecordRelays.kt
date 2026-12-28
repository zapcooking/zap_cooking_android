package cooking.zap.app.relay

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip65
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds the relays that hold the signed-in cook's own records, for [OwnRecordReader]:
 * [own] are the ones they save to, which count, and [others] may hold a newer copy.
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

    /** Cooks who surely have no relay list. */
    private val withoutList = ConcurrentHashMap.newKeySet<String>()

    /**
     * Every relay this cook's records are saved to: the write relays on their relay list,
     * where other apps and web publish, or the default relays when they have no list.
     *
     * These decide whether "there is nothing" can be believed, so the list must come from a
     * checked event: a false one could name a single relay that says so. When this phone has
     * no checked list, it's asked for first. The second value is false when that stayed unclear.
     *
     * The pool's own write relays may come from an unchecked list, so they are asked, with
     * [others], but don't count.
     */
    suspend fun own(subIdPrefix: String, author: String): Pair<List<String>, Boolean> {
        val defaults = allowed(RelayConfig.DEFAULTS.filter { it.write }.map { it.url })
        val listed = outboxRouter.knownWriteRelays(author)
        if (listed != null) return allowed(listed).ifEmpty { defaults } to true
        if (author in withoutList) return defaults to true
        val read = readRelayList(subIdPrefix, author)
        if (!read.complete) return defaults to false
        val event = read.events.firstOrNull()
        if (event == null) withoutList += author else outboxRouter.useRelayList(event)
        val urls = event?.let { Nip65.parseRelayList(it) }.orEmpty().filter { it.write }.map { it.url }
        return allowed(urls).ifEmpty { defaults } to true
    }

    /** The cook's relay list (kind 10002), asked where apps look for one. */
    suspend fun readRelayList(subIdPrefix: String, author: String): OwnRecords = relayListReader.read(
        subIdPrefix = "${subIdPrefix}relays-",
        author = author,
        // A few, so a bad copy doesn't take the place of the genuine one.
        filter = Filter(kinds = listOf(10002), authors = listOf(author), limit = 5),
        counted = BUILT_IN,
        also = allowed(relayPool.getWriteRelayUrls()),
    )

    /** The default relays, the app's write relays and the cook's read relays, leaving out ones that keep failing. */
    fun others(): List<String> {
        val bad = relayPool.healthTracker?.getBadRelays().orEmpty()
        val urls = RelayConfig.DEFAULTS.filter { it.read }.map { it.url } + relayPool.getWriteRelayUrls() + userReadRelaysProvider()
        return allowed(urls.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() && it !in bad }).distinct()
    }

    private fun allowed(urls: List<String>) =
        urls.filterNot { RelayConfig.normalizeForCompare(it) in excluded }

    companion object {
        /** The relays this app knows by itself. No list a relay sends can change them. */
        val BUILT_IN: List<String> =
            (RelayConfig.DEFAULTS.map { it.url } + RelayConfig.DEFAULT_INDEXER_RELAYS).distinctBy(RelayConfig::normalizeForCompare)
    }
}
