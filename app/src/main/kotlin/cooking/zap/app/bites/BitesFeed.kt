package cooking.zap.app.bites

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.PostReader
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/** One clip in the feed. [relays] are the ones it was seen on, for links. */
data class Bite(val key: String, val event: NostrEvent, val relays: List<String>)

data class BitesState(
    val bites: List<Bite> = emptyList(),
    val loading: Boolean = true,
    /** Every relay has been read to the end, or given up on. */
    val done: Boolean = false,
    /** At least one relay has answered. */
    val answered: Boolean = false,
)

/**
 * The Bites feed: reads every relay on its own, page by page, and keeps the newest version of
 * each qualifying clip. Follows the website's `src/lib/bites/feed.ts`.
 *
 * - A slow or dead relay never holds back the others: a page waits at most [graceMs] once one
 *   relay has answered, and late answers are added after.
 * - Before a clip is shown, the same relays are asked for a newer version (it may have lost
 *   its cooking tag) and for the creator's deletion.
 * - A kind 22 clip goes when its creator's 34236 copy of the same video was deleted, hidden
 *   or got a content warning, so those copies are looked for too.
 */
class BitesFeed(
    parent: CoroutineScope,
    private val ask: BiteRelays,
    private val hidden: StateFlow<HiddenBites>,
    sources: List<Source> = SOURCES,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val graceMs: Long = 1_500,
    /** Deletions sent from this phone. A relay can go on serving the clip. */
    private val deleted: StateFlow<List<NostrEvent>> = MutableStateFlow(emptyList()),
) {
    data class Source(val url: String, val tags: List<String>)

    private class Relay(val url: String, val tags: List<String>, var until: Long) {
        var oldest = Long.MAX_VALUE
        var failures = 0
        var answered = false
        var finished = false
        var reading: Job? = null
    }

    // One coroutine at a time, so nothing below needs a lock.
    private val scope = CoroutineScope(
        parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + Dispatchers.Default.limitedParallelism(1)
    )
    private val relays = sources.map { Relay(it.url, it.tags, now() + BiteRules.MAX_FUTURE_SECONDS) }
    /** By clip, then by id. Signatures are checked before anything gets here. */
    private val versions = HashMap<String, HashMap<String, NostrEvent>>()
    /** By who asked, then by id. */
    private val deletions = HashMap<String, HashMap<String, NostrEvent>>()
    private val seenOn = HashMap<String, LinkedHashSet<String>>()
    /** Clip to the version already checked for deletions and newer copies. */
    private val checked = HashMap<String, String>()
    /** Once shown, a clip stays, however late a slow relay joins in. */
    private val shown = HashSet<String>()
    private val checking = Mutex()
    private var working: Job? = null

    private val _state = MutableStateFlow(BitesState())
    val state: StateFlow<BitesState> = _state

    init {
        // The list can arrive after the clips, or change while they're showing.
        scope.launch { hidden.collect { refresh() } }
        scope.launch {
            deleted.collect { requests ->
                for (request in requests) deletions.getOrPut(request.pubkey) { HashMap() }[request.id] = request
                refresh()
            }
        }
    }

    private suspend fun refresh() {
        if (relays.none { it.answered }) return
        // What was taken away goes at once; what it uncovers is checked first.
        emit()
        check()
        emit()
    }

    fun stop() = scope.cancel()

    /** Read on until [count] more clips are showing or there are no more. */
    fun more(count: Int): Job = scope.launch {
        working?.let { return@launch it.join() }
        working = coroutineContext.job
        try {
            val target = visible().size + count
            emit()
            while (!done() && visible().size < target) readPage()
        } finally {
            working = null
            emit()
        }
    }

    private fun done() = relays.all { it.finished && it.reading == null }

    private fun emit() {
        _state.value = BitesState(visible(), loading = working != null, done = done(), answered = relays.any { it.answered })
    }

    private suspend fun readPage() {
        var late = false
        val answer = CompletableDeferred<Unit>()
        val reads = relays.filter { !it.finished || it.reading != null }.map { relay ->
            val read = relay.reading ?: scope.launch {
                try {
                    read(relay)
                } finally {
                    relay.reading = null
                }
            }.also { relay.reading = it }
            scope.launch {
                read.join()
                if (relay.answered) answer.complete(Unit)
                if (late) {
                    check()
                    emit()
                }
            }
            read
        }
        firstThenGrace(reads, answer)
        late = true
        check()
        emit()
    }

    /** Until all are in, or one has answered and the rest had a moment. */
    private suspend fun firstThenGrace(all: List<Job>, answer: CompletableDeferred<Unit>) = coroutineScope {
        val everyone = launch { all.joinAll() }
        val early = select {
            everyone.onJoin { false }
            answer.onAwait { true }
        }
        if (early) withTimeoutOrNull(graceMs) { everyone.join() }
        everyone.cancel()
    }

    private suspend fun read(relay: Relay) {
        val filter = Filter(kinds = CLIP_KINDS, tTags = relay.tags, until = relay.until, limit = PAGE_SIZE)
        val page = ask.askSafely(relay.url, listOf(filter), PAGE_TIMEOUT_MS)
        add(relay.url, page.events)
        if (!page.finished) {
            if (++relay.failures >= MAX_FAILURES) relay.finished = true
            return
        }
        relay.failures = 0
        relay.answered = true
        val oldest = page.oldest
        // `until` includes its own second, so the last page repeats that second.
        if (oldest == null || (oldest >= relay.until && page.count < PAGE_SIZE)) {
            relay.finished = true
            return
        }
        relay.oldest = minOf(relay.oldest, oldest)
        relay.until = if (oldest < relay.until) oldest else relay.until - 1
    }

    private fun add(url: String, events: List<NostrEvent>) {
        for (event in events) {
            seenOn.getOrPut(event.id) { LinkedHashSet() } += url
            if (event.kind == 5) deletions.getOrPut(event.pubkey) { HashMap() }[event.id] = event
            else versions.getOrPut(BiteRules.clipKey(event)) { HashMap() }[event.id] = event
        }
    }

    /** The newest version of each clip, where that version qualifies. */
    private fun candidates(): List<NostrEvent> {
        val now = now()
        val hidden = hidden.value
        val found = versions.values.mapNotNull { held ->
            newest(held).takeIf { event ->
                BiteRules.whyNot(event, now, hidden) == null && !isDeleted(event) &&
                    copiesOf(event).none { BiteRules.hasWarning(it) || hidden.has(it) || isDeleted(it) }
            }
        }
        return BiteRules.withoutRepeats(found)
    }

    private fun newest(held: Map<String, NostrEvent>): NostrEvent = held.values.minWith(BiteRules.newestFirst)

    private fun isDeleted(event: NostrEvent): Boolean =
        deletions[event.pubkey]?.values.orEmpty().any { BiteRules.isDeletedBy(it, event) }

    /** For a kind 22 clip: the newest version of its creator's 34236 copies. */
    private fun copiesOf(event: NostrEvent): List<NostrEvent> {
        if (event.kind != Nip71.KIND_VIDEO_VERTICAL) return emptyList()
        return versions.values.filter { held ->
            val any = held.values.first()
            any.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO && any.pubkey == event.pubkey &&
                // Any version: the newest may have a new upload of the same clip.
                held.values.any { BiteRules.isSameVideo(it, event) }
        }.map(::newest)
    }

    private fun visible(): List<Bite> {
        // Relays go back at different speeds. Nothing older than the slowest working one has
        // reached is shown yet, or it would arrive out of order.
        val reached = relays.filter { it.answered && !it.finished && it.failures == 0 }.maxOfOrNull { it.oldest } ?: Long.MIN_VALUE
        return candidates().mapNotNull { event ->
            val key = BiteRules.clipKey(event)
            if (key !in checked) return@mapNotNull null
            if (key !in shown) {
                if (event.created_at < reached) return@mapNotNull null
                if (copiesOf(event).any { BiteRules.clipKey(it) !in checked }) return@mapNotNull null
            }
            shown += key
            Bite(key, event, seenOn[event.id].orEmpty().toList())
        }
    }

    private suspend fun check() = checking.withLock {
        while (true) {
            val clips = candidates()
            val batch = (clips + clips.flatMap(::copiesOf)).distinctBy { it.id }
                .filter { checked[BiteRules.clipKey(it)] != it.id }
                .take(CHECK_BATCH)
            if (batch.isEmpty()) return@withLock
            checkBatch(batch)
            for (event in batch) checked[BiteRules.clipKey(event)] = event.id
        }
    }

    private suspend fun checkBatch(batch: List<NostrEvent>) {
        val authors = batch.map { it.pubkey }.distinct()
        val addressable = batch.filter { it.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO }
        val others = batch.filter { it.kind == Nip71.KIND_VIDEO_VERTICAL }.map { it.pubkey }.distinct()
        val filters = buildList {
            add(Filter(kinds = listOf(5), authors = authors, eTags = batch.map { it.id }))
            if (addressable.isNotEmpty()) {
                add(Filter(kinds = listOf(5), authors = authors, aTags = addressable.map(BiteRules::clipKey)))
                add(Filter(kinds = ADDRESSABLE, authors = authors, dTags = addressable.map(Nip71::dTagOf)))
            }
            // Relays can't be asked for a video URL, only for what its creator posted.
            if (others.isNotEmpty()) add(Filter(kinds = ADDRESSABLE, authors = others, limit = MAX_COPIES))
        }
        var late = false
        val answer = CompletableDeferred<Unit>()
        val asks = relays.map { relay ->
            scope.launch {
                val answered = ask.askSafely(relay.url, filters, CHECK_TIMEOUT_MS)
                add(relay.url, answered.events)
                if (answered.finished) answer.complete(Unit)
                if (late) {
                    check()
                    emit()
                }
            }
        }
        firstThenGrace(asks, answer)
        late = true
    }

    companion object {
        val SOURCES: List<Source> = listOf(
            "wss://nos.lol", "wss://relay.nostr.net", "wss://relay.primal.net", "wss://nostr.wine",
        ).map { Source(it, BiteRules.COOKING_TAGS) } +
            // Answers for this tag alone; asked for several at once it returns nothing.
            Source("wss://relay.divine.video", listOf("foodstr"))

        const val PAGE_SIZE = 100
        private const val PAGE_TIMEOUT_MS = 8_000L
        private const val CHECK_TIMEOUT_MS = 4_000L
        private const val CHECK_BATCH = 20
        private const val MAX_COPIES = 200
        private const val MAX_FAILURES = 2
        private val ADDRESSABLE = listOf(Nip71.KIND_ADDRESSABLE_SHORT_VIDEO)
        private val CLIP_KINDS = listOf(Nip71.KIND_VIDEO_VERTICAL) + ADDRESSABLE
    }
}

/** Asks one relay for events. Every event in an answer has a checked signature. */
fun interface BiteRelays {
    suspend fun ask(url: String, filters: List<Filter>, timeoutMs: Long): Answer

    /**
     * @param finished the relay said it had sent everything.
     * @param count what it sent, including forged events, which are left out of [events].
     * @param oldest the date of the oldest of those.
     */
    data class Answer(
        val events: List<NostrEvent>,
        val finished: Boolean = true,
        val count: Int = events.size,
        val oldest: Long? = events.minOfOrNull { it.created_at },
    )
}

/** Like [BiteRelays.ask], but a failure is an unfinished answer. */
internal suspend fun BiteRelays.askSafely(url: String, filters: List<Filter>, timeoutMs: Long): BiteRelays.Answer = try {
    ask(url, filters, timeoutMs)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    BiteRelays.Answer(emptyList(), finished = false)
}

/**
 * [BiteRelays] on the app's connections. What it reads stays out of the app's other feeds:
 * `EventRouter` leaves these requests alone, and they don't mark an event as seen.
 *
 * @param retry the cook asked for this: try relays that failed a moment ago as well.
 */
class PoolBiteRelays(private val pool: RelayPool, private val retry: Boolean = false) : BiteRelays {
    init {
        pool.registerDedupBypass(SUB_PREFIX)
    }

    override suspend fun ask(url: String, filters: List<Filter>, timeoutMs: Long): BiteRelays.Answer {
        // A name of its own for every request: a late answer to one must not end the next.
        val sub = "$SUB_PREFIX${nextSub.getAndIncrement()}"
        val events = ArrayList<NostrEvent>()
        try {
            val read = PostReader(pool, timeoutMs = timeoutMs)
                .read(sub, listOf(url), filters, retry = retry) { events += it }.getValue(url)
            return BiteRelays.Answer(events, read.finished, read.count, read.oldest)
        } finally {
            PostReader.subIds(sub, filters).forEach(pool::closeOnAllRelays)
        }
    }

    companion object {
        const val SUB_PREFIX = "bites-"
        private val nextSub = AtomicInteger(0)
    }
}
