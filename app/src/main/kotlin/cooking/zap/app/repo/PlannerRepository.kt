package cooking.zap.app.repo

import cooking.zap.app.mealplan.MealPlanEvents
import cooking.zap.app.mealplan.MealPlanFetchResult
import cooking.zap.app.mealplan.PlannerLogic
import cooking.zap.app.mealplan.PlannerMutations
import cooking.zap.app.mealplan.Schema
import cooking.zap.app.mealplan.Week
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip65
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerDecryptGate
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecords
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/**
 * Encrypted meal plans (kind 30078) — fetch/decrypt/publish/delete, mirroring
 * web `plannerService.ts` on top of [Week]/[Schema]/[MealPlanEvents] (#173).
 *
 * **Pantry exclusion (adopted from #174 grocery):** publishes via
 * [RelayPool.sendToWriteRelaysExcluding] with [WRITE_EXCLUDE]; fetches leave it
 * out too (pantry refuses these kinds, which says nothing about whether a plan
 * exists). URL compares use [RelayConfig.normalizeForCompare].
 *
 * **A week is one saved record, so a save replaces all of it.** A week is empty
 * only when enough relays confirm it ([OwnRecordReader], same rule as web).
 *
 * Reads use exact multi-value `#d` ([Filter.dTags]) for a batch of week ids
 * (current + neighbors in one REQ). Decrypt failures surface as
 * [MealPlanFetchResult.DecryptFailed], never as "no plan". Newest-per-week
 * via [PlannerLogic.supersedes] (NIP-01). ObjectBox cache via [EventRepository].
 */
class PlannerRepository(
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    private val eventRepo: EventRepository,
    private val processingContext: CoroutineContext = Dispatchers.Default,
    private val userReadRelaysProvider: () -> List<String> = { emptyList() },
    private val userPubkeyProvider: () -> String? = { null },
    private val signerProvider: () -> NostrSigner? = { null },
    /** This account's meal plans saved on the phone. */
    private val savedOnPhone: (author: String) -> List<NostrEvent> = { author ->
        eventRepo.eventPersistence?.getEventsByAuthorAndKind(author, KIND, limit = CACHE_LIMIT).orEmpty()
    },
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
) {
    companion object {
        const val KIND = MealPlanEvents.KIND
        private const val CACHE_LIMIT = 200

        /** Relays a meal-plan event must never reach — same exclusion as grocery (#174). */
        val WRITE_EXCLUDE = setOf(RelayConfig.MEMBERS_RELAY)
    }

    /** Outcome of a publish attempt — sent-relay count surfaced for UI. */
    sealed interface WriteResult {
        val weekId: String
        data class Ok(
            override val weekId: String,
            val relayCount: Int,
            val plan: Schema.MealPlan,
        ) : WriteResult
        data class NoRelays(
            override val weekId: String,
            val plan: Schema.MealPlan,
        ) : WriteResult
        data class SignerMissing(override val weekId: String) : WriteResult
        data class SignerError(override val weekId: String, val message: String) : WriteResult
        /** The plan belongs to an account that's no longer signed in, so nothing was saved. */
        data class AccountChanged(override val weekId: String) : WriteResult
    }

    private val _writeResults = MutableSharedFlow<WriteResult>(extraBufferCapacity = 16)
    val writeResults: SharedFlow<WriteResult> = _writeResults

    private val reader = OwnRecordReader(relayPool, readTimeouts)

    /** Asked for before the plans, so it waits less. */
    private val relayListReader =
        OwnRecordReader(relayPool, readTimeouts.copy(silentMs = minOf(readTimeouts.silentMs, 4_000)))

    /** Replaced by [reset], so a save the last account's signer never answered can't block the next one. */
    @Volatile private var writeMutex = Mutex()

    /** The newest version of each week published this session. */
    private val published = ConcurrentHashMap<String, NostrEvent>()

    /** Write relays found by [ownWriteRelays]. Empty when the cook has no relay list. */
    private val foundWriteRelays = ConcurrentHashMap<String, List<String>>()

    /** Newest stamp seen or published per weekId — saves and deletions must exceed this. */
    private val lastPublishStamp = ConcurrentHashMap<String, Long>()

    @Volatile private var decryptGate = SignerDecryptGate()

    // ---- fetch --------------------------------------------------------------

    /**
     * Exact multi-#d fetch for [weekIds], from relays and the phone together. The newest
     * version wins wherever it came from, even when it can't be unlocked.
     *
     * Returns a map keyed by weekId. An absent key means relays confirmed there's no plan
     * for that week; a week they didn't answer about is [MealPlanFetchResult.Unavailable].
     */
    suspend fun fetchMealPlans(weekIds: List<String>): Map<String, MealPlanFetchResult> =
        withContext(processingContext) {
            val author = userPubkeyProvider()?.trim().orEmpty()
            val signer = signerProvider()
            if (author.isBlank() || signer == null || signer.pubkeyHex != author) {
                return@withContext weekIds.associateWith { MealPlanFetchResult.Unavailable(it) }
            }
            if (weekIds.isEmpty()) return@withContext emptyMap()

            val read = fetchFromRelays(author, weekIds.map { Week.dTagForWeek(it) })
            val fromRelays = read.events.filter(::isWanted)
            fromRelays.forEach { eventRepo.cacheEvent(it) }
            // Looked up after the relays answer, so a save made meanwhile is included.
            val candidates = fromRelays + onThisPhone(author)
            val newest = PlannerLogic.newestPerWeek(candidates)
            val relayIds = fromRelays.mapTo(HashSet()) { it.id }

            val out = LinkedHashMap<String, MealPlanFetchResult>()
            for (weekId in weekIds) {
                val event = newest[weekId]
                if (event == null) {
                    if (!read.complete) out[weekId] = MealPlanFetchResult.Unavailable(weekId)
                    continue
                }
                out[weekId] = when (val parsed = MealPlanEvents.decryptPlanEvent(event, weekId, signer, decryptGate)) {
                    is Schema.MealPlanPayloadResult.Ok -> {
                        // The next save must be dated after the version it replaces.
                        if (userPubkeyProvider() == author) lastPublishStamp.merge(weekId, event.created_at, ::maxOf)
                        MealPlanFetchResult.Ok(
                            weekId, parsed.plan, parsed.readOnly, event,
                            mayBeOutOfDate = !read.complete && event.id !in relayIds,
                        )
                    }
                    is Schema.MealPlanPayloadResult.DecryptFailed ->
                        MealPlanFetchResult.DecryptFailed(weekId, event, parsed.error)
                }
            }
            out
        }

    private fun isWanted(event: NostrEvent): Boolean =
        MealPlanEvents.weekIdFrom(event) != null && eventRepo.deletedEventsRepo?.isEventDeleted(event) != true

    /** Saved copies, and ones published this session that may not be stored yet. */
    private fun onThisPhone(author: String): List<NostrEvent> =
        (savedOnPhone(author) + published.values.filter { it.pubkey == author }).filter(::isWanted)

    private suspend fun fetchFromRelays(author: String, dTags: List<String>): OwnRecords {
        val (own, allKnown) = ownWriteRelays(author)
        val read = reader.read(
            subIdPrefix = "mealplan-",
            author = author,
            filter = Filter(kinds = listOf(KIND), authors = listOf(author), dTags = dTags, limit = dTags.size * 3),
            counted = own,
            also = readRelays(),
        )
        // Plans may be on relays nobody was told to ask.
        return if (allKnown) read else read.copy(complete = false)
    }

    /**
     * Every relay this cook's plans are saved to: their relay list, where other apps and
     * web publish, plus this app's write relays. Not pantry (#174), which never stores them.
     *
     * On a new phone the relay list may not have arrived yet, and the default relays alone
     * would wrongly confirm there's no plan. So it's asked for first, once. The second value
     * is false when that went unanswered.
     */
    private suspend fun ownWriteRelays(author: String): Pair<List<String>, Boolean> {
        val pool = relayPool.getWriteRelayUrls()
        var listed = outboxRouter.knownWriteRelays(author) ?: foundWriteRelays[author]
        if (listed == null) {
            val found = relayListReader.read(
                subIdPrefix = "mealplan-relays-",
                author = author,
                filter = Filter(kinds = listOf(10002), authors = listOf(author), limit = 1),
                counted = withoutPantry(pool),
                also = RelayConfig.DEFAULT_INDEXER_RELAYS,
            )
            listed = found.events.firstOrNull()
                ?.let { Nip65.parseRelayList(it) }
                ?.filter { it.write }?.map { it.url }
                .orEmpty()
            if (listed.isEmpty() && !found.complete) return withoutPantry(pool) to false
            foundWriteRelays[author] = listed
        }
        return withoutPantry(listed + pool) to true
    }

    private fun withoutPantry(urls: List<String>) = PlannerLogic.writeTargets(urls, WRITE_EXCLUDE)

    // ---- publish / delete ---------------------------------------------------

    /**
     * Sign + cache + publish [plan] (monotonic stamp), pantry-excluded. With [author],
     * refuses to save as any other account, before signing and again after.
     */
    suspend fun saveMealPlan(plan: Schema.MealPlan, author: String? = null): WriteResult {
        val signer = signerProvider() ?: return WriteResult.SignerMissing(plan.week)
        if (author != null && signer.pubkeyHex != author) return WriteResult.AccountChanged(plan.week)
        return writeMutex.withLock {
            val stamped = PlannerMutations.stampForPublish(
                plan,
                nowSeconds = nowSeconds(),
                floorSeconds = lastPublishStamp[plan.week] ?: 0L,
            )
            try {
                val event = MealPlanEvents.createPlanEvent(signer, stamped)
                if (author != null && userPubkeyProvider() != author) {
                    return@withLock WriteResult.AccountChanged(stamped.week)
                }
                eventRepo.cacheEvent(event)
                published[stamped.week] = event
                lastPublishStamp[stamped.week] = stamped.updatedAt
                val count = relayPool.sendToWriteRelaysExcluding(ClientMessage.event(event), WRITE_EXCLUDE)
                if (count > 0) WriteResult.Ok(stamped.week, count, stamped)
                else WriteResult.NoRelays(stamped.week, stamped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                WriteResult.SignerError(stamped.week, e.message ?: e.javaClass.simpleName)
            }
        }.also { _writeResults.tryEmit(it) }
    }

    /**
     * NIP-09 delete for [weekId]. Deletion `created_at` is stamped past the
     * last publish so NIP-09's up-to-created_at rule doesn't leave the newest
     * plan alive (grocery #174 precedent).
     */
    suspend fun deleteMealPlan(weekId: String, lastKnownUpdatedAt: Long = 0L, author: String? = null): WriteResult {
        val signer = signerProvider() ?: return WriteResult.SignerMissing(weekId)
        if (author != null && signer.pubkeyHex != author) return WriteResult.AccountChanged(weekId)
        val eventId = latestEventIdFor(signer.pubkeyHex, weekId)
        return writeMutex.withLock {
            val prior = maxOf(lastKnownUpdatedAt, lastPublishStamp[weekId] ?: 0L)
            val deleteStamp = maxOf(nowSeconds(), prior + 1)
            try {
                val deletion = MealPlanEvents.createDeletionEvent(
                    signer, weekId, eventId, createdAt = deleteStamp,
                )
                if (author != null && userPubkeyProvider() != author) {
                    return@withLock WriteResult.AccountChanged(weekId)
                }
                published.remove(weekId)
                eventRepo.deletedEventsRepo?.markDeletedAddress(
                    KIND,
                    signer.pubkeyHex,
                    Week.dTagForWeek(weekId),
                    deleteStamp,
                )
                lastPublishStamp[weekId] = deleteStamp
                val count = relayPool.sendToWriteRelaysExcluding(ClientMessage.event(deletion), WRITE_EXCLUDE)
                if (count > 0) WriteResult.Ok(weekId, count, Schema.createEmptyMealPlan(weekId))
                else WriteResult.NoRelays(weekId, Schema.createEmptyMealPlan(weekId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                WriteResult.SignerError(weekId, e.message ?: e.javaClass.simpleName)
            }
        }.also { _writeResults.tryEmit(it) }
    }

    private fun latestEventIdFor(author: String, weekId: String): String? =
        onThisPhone(author)
            .filter { MealPlanEvents.weekIdFrom(it) == weekId }
            .maxByOrNull { it.created_at }
            ?.id

    /** Logout / account switch: forget everything about the last account. */
    fun reset() {
        decryptGate = SignerDecryptGate()
        lastPublishStamp.clear()
        published.clear()
        writeMutex = Mutex()
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    private fun readRelays(): List<String> {
        val bad = relayPool.healthTracker?.getBadRelays().orEmpty()
        val excludeNormalized = WRITE_EXCLUDE.mapTo(HashSet()) { RelayConfig.normalizeForCompare(it) }
        val union = LinkedHashSet<String>()
        fun add(url: String) {
            val normalized = url.trim().trimEnd('/')
            if (normalized.isBlank() || normalized in bad) return
            if (RelayConfig.normalizeForCompare(normalized) in excludeNormalized) return
            union.add(normalized)
        }
        RelayConfig.DEFAULTS.filter { it.read }.forEach { add(it.url) }
        userReadRelaysProvider().forEach(::add)
        return union.toList()
    }
}
