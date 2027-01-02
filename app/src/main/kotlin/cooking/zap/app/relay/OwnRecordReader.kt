package cooking.zap.app.relay

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip09
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/** What the relays said about one signed-in cook's records. */
data class OwnRecords(
    /** The newest version of each record found, even when the read isn't complete. */
    val events: List<NostrEvent>,
    /** Whether that is all of them. See [OwnRecordReader.isComplete]. */
    val complete: Boolean,
    /** The cook's own relays that were connected but never finished answering. */
    val silent: List<String> = emptyList(),
    /** Date (seconds) of the cook's newest deletion of each record asked about, by d-tag. */
    val deletedAt: Map<String, Long> = emptyMap(),
    /** How each of the cook's own relays answered. */
    val reads: List<OwnRecordReader.RelayRead> = emptyList(),
    /** What each relay had, own or not. Only after [OwnRecordReader.readBeforeWrite]. */
    val copies: Map<String, Copy> = emptyMap(),
    /** Open connections of the relays that lost none while they were asked. */
    val connections: Set<Any> = emptySet(),
) {
    /**
     * None of the cook's own relays is still missing, so none can hold something newer. A relay
     * that never takes these records can't either, whatever it answers.
     */
    val allAnswered get() = reads.all { it.done || OwnRecordReader.refuses(it.url) }

    /** One relay's newest version of a record, and the date of its newest deletion there. */
    data class Copy(val event: NostrEvent? = null, val deletedAt: Long = 0)
}

/**
 * Reads records the signed-in cook saved, and says whether the answer can be trusted to
 * be all of them. Port of web's `ownRecords.ts`: a relay that times out, refuses or can't
 * be reached has not said "there is nothing".
 *
 * [read] asks for one page, which a few known records always fit in. [readAll] is for when
 * the records aren't known beforehand: relays cap how much they send at once, so it reads
 * each one page by page, all the way back. [readBeforeWrite] is for checking a record just
 * before it's replaced or deleted.
 *
 * Every event is checked: its kind, author and signature. When only bad copies came, there
 * may be a genuine one, so that is never "there is nothing".
 */
class OwnRecordReader(
    private val relayPool: RelayPool,
    private val timeouts: Timeouts = Timeouts(),
) {
    data class Timeouts(
        val connectMs: Long = 4_000,
        /** A connected relay that sends nothing for this long has failed. */
        val silentMs: Long = 10_000,
        /** Once enough relays have answered, how long the rest get: connected, or not. */
        val slowGraceMs: Long = 3_000,
        val downGraceMs: Long = 1_000,
    )

    /** How far one of the cook's write relays has been read. */
    data class RelayRead(
        val url: String,
        /** It said it had sent everything. */
        val done: Boolean = false,
        /** It sent at least one of the cook's records. */
        val found: Boolean = false,
    )

    /** How far back one relay has been read. Same steps as web's `readAll`. */
    private class Pages {
        private val seen = HashSet<String>()
        private var largest = 0
        private var size = 0
        private var oldest = Long.MAX_VALUE
        private var foundNew = false
        private var count = 0

        fun take(event: NostrEvent) {
            size++
            oldest = minOf(oldest, event.created_at)
            if (seen.add(event.id)) foundNew = true
        }

        /** The page has ended. Returns where the next one starts, or null when that was the last. */
        fun next(): Long? {
            // A smaller page than the relay is able to send is its last.
            if (size == 0 || size < largest) return null
            largest = size
            // Ask for the oldest second again, since a page can end partway through it.
            // When that brings nothing new, move past it.
            val until = if (foundNew) oldest else oldest - 1
            size = 0
            oldest = Long.MAX_VALUE
            foundNew = false
            count++
            return until
        }

        val tooMany get() = count >= MAX_PAGES
    }

    companion object {
        /** Asked for per page. Relays may send fewer. */
        private const val PAGE_SIZE = 500
        /** Far more than anyone should have: stops a relay that ignores `until`. */
        private const val MAX_PAGES = 100

        private const val DELETION = 5

        private val subCounter = AtomicInteger(0)

        /** Refuse these records, so having none proves nothing. nostr.wine takes them from paying members. */
        private val REFUSE = setOf("wss://purplepag.es", "wss://nostr.wine")

        /** The app's default relays that do store them. */
        private val STORE = RelayConfig.DEFAULTS.map { RelayConfig.normalizeForCompare(it.url) }.toSet() - REFUSE

        /** The relay never takes these records. */
        fun refuses(url: String): Boolean = RelayConfig.normalizeForCompare(url) in REFUSE

        /**
         * Can these reads be trusted to have found every record? Same rule as web:
         *
         * - Records were found: a relay that has none evidently doesn't store them, so it
         *   doesn't count. Half of the rest must have finished.
         * - Nothing was found: more than half must say so, or exactly half when one of them
         *   is a default relay known to store these records.
         */
        fun isComplete(reads: Collection<RelayRead>): Boolean {
            fun key(read: RelayRead) = RelayConfig.normalizeForCompare(read.url)
            val mayStore = reads.filter { it.found || key(it) !in REFUSE }
            if (mayStore.any { it.found }) {
                val counted = mayStore.filter { it.found || !it.done }
                val done = counted.count { it.done }
                return done > 0 && done * 2 >= counted.size
            }
            val counted = mayStore.ifEmpty { reads.toList() }
            val done = counted.filter { it.done }
            if (done.size * 2 > counted.size) return true
            return done.isNotEmpty() && done.size * 2 == counted.size && done.any { key(it) in STORE }
        }

        private fun dTag(event: NostrEvent) =
            event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1).orEmpty()

        /** NIP-01: with equal dates, the lowest id wins. */
        internal fun isNewer(a: NostrEvent, b: NostrEvent?) =
            b == null || a.created_at > b.created_at || (a.created_at == b.created_at && a.id < b.id)
    }

    /**
     * @param counted the relays the cook saves to. Only these decide [OwnRecords.complete].
     * @param also other relays that may hold a newer copy.
     */
    suspend fun read(
        subIdPrefix: String,
        author: String,
        filter: Filter,
        counted: List<String>,
        also: List<String> = emptyList(),
    ): OwnRecords = read(subIdPrefix, author, filter, counted, also, paged = false)

    /** Every record matching [filter], however many pages each relay sends them in. */
    suspend fun readAll(
        subIdPrefix: String,
        author: String,
        filter: Filter,
        counted: List<String>,
        also: List<String> = emptyList(),
    ): OwnRecords = read(subIdPrefix, author, filter.copy(limit = PAGE_SIZE), counted, also, paged = true)

    /**
     * One record, and the cook's deletions of it. Waits for every connected relay in
     * [counted], except those in [skip]: one of them may hold something the others don't.
     * Those that stay quiet are in [OwnRecords.silent].
     */
    suspend fun readBeforeWrite(
        subIdPrefix: String,
        author: String,
        kind: Int,
        dTag: String,
        counted: List<String>,
        also: List<String> = emptyList(),
        skip: Set<String> = emptySet(),
    ): OwnRecords = read(
        subIdPrefix, author, Filter(kinds = listOf(kind), authors = listOf(author), dTags = listOf(dTag)),
        counted, also, paged = false, deletionsOf = addresses(kind, author, listOf(dTag)), waitForAllBut = skip,
    )

    /** The cook's deletions of these records, in [OwnRecords.deletedAt]. */
    suspend fun readDeletions(
        subIdPrefix: String,
        author: String,
        kind: Int,
        dTags: Collection<String>,
        counted: List<String>,
        also: List<String> = emptyList(),
    ): OwnRecords {
        val addresses = addresses(kind, author, dTags)
        return read(subIdPrefix, author, filter = null, counted, also, paged = false, deletionsOf = addresses)
    }

    private fun addresses(kind: Int, author: String, dTags: Collection<String>) =
        dTags.associateBy { Nip09.addressCoord(kind, author, it) }

    /** @param deletionsOf addresses to look for the cook's deletions of, with each one's d-tag. */
    private suspend fun read(
        subIdPrefix: String,
        author: String,
        filter: Filter?,
        counted: List<String>,
        also: List<String>,
        paged: Boolean,
        deletionsOf: Map<String, String> = emptyMap(),
        waitForAllBut: Set<String>? = null,
    ): OwnRecords {
        val reads = LinkedHashMap<String, RelayRead>()
        val names = HashSet<String>()
        for (url in counted) if (names.add(RelayConfig.normalizeForCompare(url))) reads[url] = RelayRead(url)
        val others = also.filter { names.add(RelayConfig.normalizeForCompare(it)) }

        val newest = LinkedHashMap<String, NostrEvent>()
        val deletedAt = HashMap<String, Long>()
        val silent = ArrayList<String>()
        var bad = false
        val copies = HashMap<String, OwnRecords.Copy>()
        val subId = "$subIdPrefix${subCounter.getAndIncrement()}"
        val losses = relayPool.lossesSoFar
        val connections: Set<Any>
        val answers = relayPool.watchSubscription(subId)
        try {
            val started = now()
            val pending = HashSet<String>()
            /** When each relay last sent something, or connected. */
            val heard = HashMap<String, Long>()
            val pages = HashMap<String, Pages>()

            /** Asks for the relay's next page. False when it has none, or can't be asked. */
            fun askForMore(url: String): Boolean {
                val page = pages.getOrPut(url) { Pages() }
                val until = page.next()
                if (until == null) {
                    reads[url]?.let { reads[url] = it.copy(done = true) }
                    return false
                }
                return !page.tooMany &&
                    relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(subId, filter!!.copy(until = until)), skipBadCheck = true)
            }

            fun take(answer: RelayPool.RelayAnswer) {
                heard[answer.relayUrl] = now()
                val read = reads[answer.relayUrl]
                val event = answer.event
                if (event == null) {
                    if (paged && !answer.refused && askForMore(answer.relayUrl)) return
                    pending.remove(answer.relayUrl)
                    if (!paged && read != null && !answer.refused) reads[answer.relayUrl] = read.copy(done = true)
                    return
                }
                if (paged) pages.getOrPut(answer.relayUrl) { Pages() }.take(event)
                if (event.pubkey != author) return
                if (event.kind == DELETION) {
                    val dTags = Nip09.getDeletedAddresses(event).mapNotNull(deletionsOf::get)
                    if (dTags.isEmpty() || !event.verifySignature()) return
                    if (read != null) reads[answer.relayUrl] = read.copy(found = true)
                    for (d in dTags) deletedAt[d] = maxOf(event.created_at, deletedAt[d] ?: 0L)
                    if (waitForAllBut != null) {
                        val copy = copies[answer.relayUrl] ?: OwnRecords.Copy()
                        copies[answer.relayUrl] = copy.copy(deletedAt = maxOf(copy.deletedAt, event.created_at))
                    }
                    return
                }
                if (filter == null || event.kind !in filter.kinds.orEmpty()) return
                if (filter.dTags != null && dTag(event) !in filter.dTags) return
                if (!event.verifySignature()) {
                    bad = true
                } else {
                    if (read != null) reads[answer.relayUrl] = read.copy(found = true)
                    if (isNewer(event, newest[dTag(event)])) newest[dTag(event)] = event
                    if (waitForAllBut != null) {
                        val copy = copies[answer.relayUrl] ?: OwnRecords.Copy()
                        if (isNewer(event, copy.event)) copies[answer.relayUrl] = copy.copy(event = event)
                    }
                }
            }

            val deletions = Filter(kinds = listOf(DELETION), authors = listOf(author), aTags = deletionsOf.keys.toList())
            val filters = listOfNotNull(filter, deletions.takeIf { deletionsOf.isNotEmpty() })
            // Their own relays are asked even after a bad spell: skipping one would count as no answer.
            for (url in reads.keys) if (relayPool.askRelay(url, subId, filters, skipBadCheck = true)) pending.add(url)
            for (url in others) if (relayPool.askRelay(url, subId, filters)) pending.add(url)

            var enoughSince: Long? = null
            while (pending.isNotEmpty()) {
                val time = now()
                pending.removeAll { url ->
                    if (relayPool.isRelayConnected(url)) {
                        (time - heard.getOrPut(url) { time } >= timeouts.silentMs).also { if (it && url in reads) silent += url }
                    } else {
                        time - started >= timeouts.connectMs
                    }
                }
                val waiting = waitForAllBut != null &&
                    pending.any { it in reads && it !in waitForAllBut && relayPool.isRelayConnected(it) }
                if (isComplete(reads.values) && !waiting) {
                    // Enough is known. Give the rest a moment: one may hold something newer.
                    val since = enoughSince ?: time.also { enoughSince = it }
                    val slow = waitForAllBut == null && pending.any(relayPool::isRelayConnected)
                    val grace = if (slow) timeouts.slowGraceMs else timeouts.downGraceMs
                    if (time - since >= grace) break
                } else {
                    enoughSince = null
                }
                if (pending.isNotEmpty()) withTimeoutOrNull(50) { answers.receive() }?.let(::take)
            }
            while (true) take(answers.tryReceive().getOrNull() ?: break)
            // While it's still asked: a relay that connects after this wasn't.
            connections = relayPool.connectionsSince(losses)
        } finally {
            relayPool.unwatchSubscription(subId)
            relayPool.closeOnAllRelays(subId)
        }
        val complete = isComplete(reads.values) && !(bad && newest.isEmpty())
        return OwnRecords(newest.values.toList(), complete, silent, deletedAt, reads.values.toList(), copies, connections)
    }

    private fun now() = System.nanoTime() / 1_000_000
}
