package cooking.zap.app.bites

import android.util.Log
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.RelayHints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** What a clip's own page shows. */
enum class BitePage { CHECKING, SHOWN, DELETED }

/**
 * Deleting a Bite, and finding out whether a creator deleted one. The rules are "Deleting" in
 * the website's `docs/bites-contract.md`; this follows its `src/lib/bites/remove.ts`.
 *
 * Nothing goes through a queue: a request waiting to be sent hasn't deleted anything.
 */
class BiteDeletion(
    private val relays: BiteRelays,
    private val sender: BiteSender,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val graceMs: Long = 1_500,
    private val lookMs: Long = 4_000,
    private val signMs: Long = 60_000,
) {
    /**
     * @param events every version of the clip and of its creator's other posts of the same video.
     * @param others how many other posts that is.
     */
    data class Doomed(val events: List<NostrEvent>, val others: Int)

    sealed interface Result {
        /** [everywhere]: all of [CONFIRM] have the request. */
        data class Deleted(val request: NostrEvent, val everywhere: Boolean) : Result

        /** Try again with [request], so it's the same event. */
        data class Unconfirmed(val request: NostrEvent) : Result
        data object NotSigned : Result

        /** Someone else is signed in by now. */
        data object Stopped : Result
    }

    /**
     * The creator's other posts of this video, which would otherwise take its place. Looks for
     * 4 seconds at most, and leaves out whatever wasn't found by then.
     */
    suspend fun findCopies(clip: NostrEvent, seenOn: List<String>): Doomed = withContext(Dispatchers.Default) {
        val filters = buildList {
            add(Filter(kinds = CLIP_KINDS, authors = listOf(clip.pubkey), limit = MAX_POSTS))
            if (clip.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO) {
                add(Filter(kinds = listOf(clip.kind), authors = listOf(clip.pubkey), dTags = listOf(Nip71.dTagOf(clip))))
            }
        }
        val found = ConcurrentHashMap(mapOf(clip.id to clip))
        coroutineScope {
            relaysFor(seenOn).map { url ->
                launch {
                    for (event in relays.askSafely(url, filters, lookMs).events) {
                        if (event.pubkey == clip.pubkey && event.kind in CLIP_KINDS) found.putIfAbsent(event.id, event)
                    }
                }
            }.joinAll()
        }
        val key = BiteRules.clipKey(clip)
        val versions = found.values.filter { BiteRules.clipKey(it) == key }
        val keys = found.values.filter { event -> versions.any { BiteRules.isSameVideo(it, event) } }
            .mapTo(hashSetOf(key), BiteRules::clipKey)
        Doomed(found.values.filter { BiteRules.clipKey(it) in keys }.sortedWith(BiteRules.newestFirst), keys.size - 1)
    }

    /**
     * Sign one request naming all of [doomed] and send it. It counts once a relay we publish to
     * has it.
     *
     * @param account who asked. Nobody else signs it, and nothing is sent once they've left.
     * @param signed the request from an earlier try.
     */
    suspend fun delete(
        doomed: Doomed,
        account: String,
        signer: NostrSigner?,
        currentAccount: () -> String?,
        seenOn: List<String>,
        signed: NostrEvent? = null,
    ): Result = withContext(Dispatchers.Default) {
        if (currentAccount() != account) return@withContext Result.Stopped
        val request = signed ?: sign(doomed.events, account, signer)
        if (currentAccount() != account) return@withContext Result.Stopped
        if (request == null) return@withContext Result.NotSigned
        // One may have taken it without our hearing back.
        val took = sender.send(request, CONFIRM, relaysFor(seenOn) - CONFIRM.toSet()).ifEmpty { find(request.id) }
        if (took.isEmpty()) Result.Unconfirmed(request) else Result.Deleted(request, took.size == CONFIRM.size)
    }

    private suspend fun sign(events: List<NostrEvent>, account: String, signer: NostrSigner?): NostrEvent? {
        if (signer == null || events.isEmpty() || events.any { it.pubkey != account }) return null
        val tags = deletionTags(events)
        val at = dateFor(events, now())
        val signed = try {
            withTimeoutOrNull(signMs) { signer.signEvent(kind = 5, content = "", tags = tags, createdAt = at) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("BiteDeletion", "not signed: ${e.message}")
            null
        }
        // A signer app can answer as another account, or with something else than it was asked.
        return signed?.takeIf {
            it.pubkey == account && it.kind == 5 && it.tags == tags && it.created_at == at && it.verifySignature()
        }
    }

    private suspend fun find(id: String): List<String> = coroutineScope {
        CONFIRM.map { url ->
            async { url.takeIf { relays.askSafely(url, listOf(Filter(ids = listOf(id))), FIND_MS).events.any { it.id == id } } }
        }.awaitAll().filterNotNull()
    }

    /** A clip and the relay that had it. */
    data class Found(val clip: NostrEvent, val url: String)

    /**
     * The clip with this id, from the first relay that has it. Bites keeps its clips out of the
     * app's other feeds, so a link to one usually starts with nothing.
     */
    suspend fun findClip(id: String, linkRelays: List<String>): Found? = channelFlow {
        val filters = listOf(Filter(ids = listOf(id), kinds = CLIP_KINDS))
        for (url in relaysFor(linkRelays)) launch {
            relays.askSafely(url, filters, ANSWER_MS).events
                .firstOrNull { it.id == id && it.kind in CLIP_KINDS }
                ?.let { send(Found(it, url)) }
        }
    }.flowOn(Dispatchers.Default).firstOrNull()

    /**
     * Whether the creator deleted this clip, since a relay can keep serving it. Checking until
     * the relays have had a moment, then shown. An answer that comes later still takes it down.
     */
    fun watch(clip: NostrEvent, seenOn: List<String>): Flow<BitePage> = channelFlow {
        send(BitePage.CHECKING)
        val filters = buildList {
            add(Filter(kinds = listOf(5), authors = listOf(clip.pubkey), eTags = listOf(clip.id)))
            if (clip.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO) {
                add(Filter(kinds = listOf(5), authors = listOf(clip.pubkey), aTags = listOf(BiteRules.clipKey(clip))))
            }
        }
        val timers = CopyOnWriteArrayList(listOf(launch { showAfter(lookMs) }))
        relaysFor(seenOn).map { url ->
            launch {
                val answer = relays.askSafely(url, filters, ANSWER_MS)
                if (answer.events.any { BiteRules.isDeletedBy(it, clip) }) send(BitePage.DELETED)
                else if (answer.finished) timers += this@channelFlow.launch { showAfter(graceMs) }
            }
        }.joinAll()
        timers.forEach { it.cancel() }
        send(BitePage.SHOWN)
    }.transformWhile {
        emit(it)
        it != BitePage.DELETED
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    private suspend fun ProducerScope<BitePage>.showAfter(ms: Long) {
        delay(ms)
        send(BitePage.SHOWN)
    }

    companion object {
        /** The relays Bites are published to. One of these has to confirm. */
        val CONFIRM = listOf("wss://nos.lol", "wss://relay.nostr.net", "wss://relay.primal.net")
        private val CLIP_KINDS = listOf(Nip71.KIND_VIDEO_VERTICAL, Nip71.KIND_ADDRESSABLE_SHORT_VIDEO)

        private const val ANSWER_MS = 8_000L
        private const val FIND_MS = 5_000L
        private const val MAX_POSTS = 200

        /** Anyone can put relays in a link, so only this many are used. */
        private const val MAX_OTHER_RELAYS = 3

        /** Relays refuse events dated much further ahead than this. */
        private const val MAX_AHEAD_SECONDS = 5 * 60

        /** Every relay Bites reads, and up to three others the clip was seen on or its link names. */
        fun relaysFor(seenOn: List<String>): List<String> {
            val ours = BitesFeed.SOURCES.map { it.url }
            return ours + seenOn.mapNotNull(RelayHints::sanitizeOrNull).distinct().filter { it !in ours }.take(MAX_OTHER_RELAYS)
        }

        fun deletionTags(events: List<NostrEvent>): List<List<String>> =
            events.filter { it.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO }.map { listOf("a", BiteRules.clipKey(it)) }.distinct() +
                events.map { listOf("e", it.id) } +
                events.map { it.kind }.distinct().map { listOf("k", it.toString()) }

        /**
         * An `a` only covers versions up to the request's own date. One dated too far ahead for
         * that is covered by its `e`.
         */
        fun dateFor(events: List<NostrEvent>, now: Long): Long =
            maxOf(now, events.map { it.created_at }.filter { it <= now + MAX_AHEAD_SECONDS }.maxOrNull() ?: now)
    }
}
