package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.mealplan.MealPlanEvents
import cooking.zap.app.mealplan.MealPlanFetchResult
import cooking.zap.app.mealplan.PlannerLogic
import cooking.zap.app.mealplan.PlannerMutations
import cooking.zap.app.mealplan.Schema
import cooking.zap.app.mealplan.Week
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerDecryptGate
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.OwnRecords
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SilentRelays
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
 * **A week is one saved record, so a save replaces all of it.** So every save first asks
 * the relays for a newer version ([check]), and counts only once one of them says it took
 * it ([publish]). A week is empty only when enough relays confirm it ([OwnRecordReader],
 * same rule as web). Changes wait on the phone until a relay has them ([keepUnsent]).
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
    /** For this repository only: what's unsent is encrypted, and kept apart for each account. */
    private val unsentStore: UnsentGroceryStore,
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
) {
    companion object {
        const val KIND = MealPlanEvents.KIND
        private const val CACHE_LIMIT = 200
        private const val CONFIRM_MS = 10_000L
        private const val RECONNECTED_MS = 1_500L

        /** Relays a meal-plan event must never reach — same exclusion as grocery (#174). */
        val WRITE_EXCLUDE = setOf(RelayConfig.MEMBERS_RELAY)
    }

    /** Why the cook's changes to a week stay here, unsaved. */
    enum class NotSaved {
        /** Too few relays answered, or none took the save. */
        UNCONFIRMED,
        /** The signer refused, or couldn't be reached. */
        REFUSED,
        /** It changed somewhere else twice while this was saving. */
        CHANGED,
    }

    /** Outcome of a save or delete, for the UI. */
    sealed interface WriteResult {
        val weekId: String
        /** A relay has it. */
        data class Ok(override val weekId: String) : WriteResult
        data class SignerMissing(override val weekId: String) : WriteResult
        /** The plan belongs to an account that's no longer signed in, so nothing was saved. */
        data class AccountChanged(override val weekId: String) : WriteResult
        /**
         * Changes to the week aren't saved. [why] is null when a newer version needs the cook.
         * Not repeated for the same reason until the cook tries again.
         */
        data class SaveStopped(override val weekId: String, val why: NotSaved?) : WriteResult
    }

    /** What relays have for one week, compared with the version on screen. */
    sealed interface Found {
        data object Same : Found
        /** Newer, or deleted by the cook: then it's an empty week, and [deleted]. */
        data class Newer(
            val plan: Schema.MealPlan,
            val readOnly: Boolean,
            val version: ListVersion,
            val deleted: Boolean = false,
        ) : Found
        /** It couldn't be unlocked. */
        data class Locked(val version: ListVersion) : Found
        /** Too few relays answered. */
        data object Unavailable : Found
    }

    private val _writeResults = MutableSharedFlow<WriteResult>(extraBufferCapacity = 16)
    val writeResults: SharedFlow<WriteResult> = _writeResults

    fun report(result: WriteResult) {
        _writeResults.tryEmit(result)
    }

    private val reader = OwnRecordReader(relayPool, readTimeouts)

    private val relays =
        OwnRecordRelays(relayPool, outboxRouter, readTimeouts, WRITE_EXCLUDE, userReadRelaysProvider)

    private val silentRelays = SilentRelays()

    /** How long a relay gets to say it took a save. */
    internal var confirmMs = CONFIRM_MS

    /** Asks about one save at a time. Replaced by [reset], so one the last account's signer never answered can't block the next. */
    @Volatile private var signing = Mutex()
    /** The same for unlocking. */
    @Volatile private var unlocking = Mutex()

    /** What each version said, by event id, so a signer is asked about it once. */
    private val unlocked = ConcurrentHashMap<String, Schema.MealPlanPayloadResult.Ok>()

    /** The newest version of each week received, or saved, this session, even if it's locked. */
    private val newestSeen = ConcurrentHashMap<String, NostrEvent>()

    @Volatile private var decryptGate = SignerDecryptGate()

    // ---- fetch --------------------------------------------------------------

    /**
     * Exact multi-#d fetch for [weekIds], from relays and the phone together. The newest
     * version wins wherever it came from, even when it can't be unlocked.
     *
     * Returns a map keyed by weekId. An absent key means relays confirmed there's no plan
     * for that week; a week they didn't answer about is [MealPlanFetchResult.Unavailable].
     *
     * [retriedWeek]: the cook tapped Retry on this week, so their signer may be asked for it
     * again, once, even if they declined before. Another decline ends it.
     */
    suspend fun fetchMealPlans(
        weekIds: List<String>,
        retriedWeek: String? = null,
    ): Map<String, MealPlanFetchResult> =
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
            if (userPubkeyProvider() == author) PlannerLogic.newestPerWeek(fromRelays).forEach(::sawVersion)
            // Looked up after the relays answer, so a save made meanwhile is included.
            val candidates = fromRelays + onThisPhone(author)
            val newest = PlannerLogic.newestPerWeek(candidates)
            val relayIds = fromRelays.mapTo(HashSet()) { it.id }

            val out = LinkedHashMap<String, MealPlanFetchResult>()
            val gate = decryptGate
            val denialsBefore = gate.denials
            // The week the cook is waiting for goes first.
            for (weekId in weekIds.sortedByDescending { it == retriedWeek }) {
                val event = newest[weekId]
                if (event == null) {
                    if (!read.complete) out[weekId] = MealPlanFetchResult.Unavailable(weekId)
                    continue
                }
                if (retriedWeek != null && gate.denials != denialsBefore) {
                    out[weekId] = MealPlanFetchResult.DecryptFailed(weekId, event, "Declined since Retry")
                    continue
                }
                out[weekId] = when (val parsed = unlock(weekId, event, signer, askAgain = weekId == retriedWeek)) {
                    is Schema.MealPlanPayloadResult.Ok -> MealPlanFetchResult.Ok(
                        weekId, parsed.plan, parsed.readOnly, event,
                        mayBeOutOfDate = !read.complete && event.id !in relayIds,
                        onRelay = event.id in relayIds,
                    )
                    is Schema.MealPlanPayloadResult.DecryptFailed ->
                        MealPlanFetchResult.DecryptFailed(weekId, event, parsed.error)
                }
            }
            out
        }

    private suspend fun unlock(
        weekId: String,
        event: NostrEvent,
        signer: NostrSigner,
        askAgain: Boolean,
    ): Schema.MealPlanPayloadResult {
        unlocked[event.id]?.let { return it }
        val gate = decryptGate
        // One at a time, so a load and a save don't both ask about the same one.
        return unlocking.withLock {
            unlocked[event.id] ?: MealPlanEvents.decryptPlanEvent(event, weekId, signer, gate, askAgain).also {
                if (it is Schema.MealPlanPayloadResult.Ok && userPubkeyProvider() == signer.pubkeyHex) unlocked[event.id] = it
            }
        }
    }

    private fun isWanted(event: NostrEvent): Boolean =
        MealPlanEvents.weekIdFrom(event) != null && !isDeleted(event)

    fun isDeleted(event: NostrEvent): Boolean = eventRepo.deletedEventsRepo?.isDeletedByAddress(event) == true

    /** Whether the cook has deleted this week since [version] was saved. */
    fun isDeleted(author: String, weekId: String, version: ListVersion): Boolean =
        version.at > 0 && deletedAt(author, weekId) >= version.at

    /** Saved copies, and ones from this session that may not be stored yet. */
    private fun onThisPhone(author: String): List<NostrEvent> =
        (savedOnPhone(author) + newestSeen.values.filter { it.pubkey == author }).filter(::isWanted)

    private fun sawVersion(weekId: String, event: NostrEvent) {
        newestSeen.merge(weekId, event) { old, new ->
            if (PlannerLogic.supersedes(new.created_at, new.id, old.created_at, old.id)) new else old
        }
    }

    /** Date of the cook's deletion of this week, from here or from relays. 0 when there's none. */
    private fun deletedAt(author: String, weekId: String): Long =
        eventRepo.deletedEventsRepo?.deletionTimeForAddress(KIND, author, Week.dTagForWeek(weekId))
            // Not one from before these had dates.
            ?.takeIf { it < Long.MAX_VALUE } ?: 0L

    private suspend fun fetchFromRelays(author: String, dTags: List<String>): OwnRecords {
        val (own, allKnown) = relays.own("mealplan-", author)
        val read = reader.read(
            subIdPrefix = "mealplan-",
            author = author,
            filter = Filter(kinds = listOf(KIND), authors = listOf(author), dTags = dTags, limit = dTags.size * 3),
            counted = own,
            also = relays.others(),
        )
        // Plans may be on relays nobody was told to ask.
        return if (allKnown) read else read.copy(complete = false)
    }

    // ---- check / publish / delete --------------------------------------------

    /**
     * Asks the cook's relays, just before a save, for anything newer than [shown], the version
     * their changes were made on. [again]: they tapped Retry.
     */
    suspend fun check(weekId: String, author: String, shown: ListVersion, again: Boolean): Found =
        withContext(processingContext) {
            try {
                checkRelays(weekId, author, shown, again)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't check for a newer week", e)
                Found.Unavailable
            }
        }

    private suspend fun checkRelays(weekId: String, author: String, shown: ListVersion, again: Boolean): Found {
        val signer = signerProvider()?.takeIf { it.pubkeyHex == author } ?: return Found.Unavailable
        val dTag = Week.dTagForWeek(weekId)
        val (own, allKnown) = relays.own("mealplan-", author)
        val read = reader.readBeforeWrite(
            "mealplan-check-", author, KIND, dTag, own, relays.others(), silentRelays.skipped(),
        )
        if (userPubkeyProvider() != author) return Found.Unavailable
        // Even when that isn't all of them, what did arrive is known from here on.
        read.deletedAt[dTag]?.let { eventRepo.deletedEventsRepo?.markDeletedAddress(KIND, author, dTag, it) }
        read.events.filter { MealPlanEvents.weekIdFrom(it) == weekId && isWanted(it) }.forEach {
            sawVersion(weekId, it)
            eventRepo.cacheEvent(it)
        }
        if (!silentRelays.goOn(read.complete && allKnown, read.silent, again)) return Found.Unavailable

        val newest = newestSeen[weekId]?.takeIf { it.pubkey == author && isWanted(it) }
        val deleted = deletedAt(author, weekId)
        val coversShown = deleted > shown.at || (deleted == shown.at && shown.id.isNotEmpty())
        if (deleted > 0 && newest == null && coversShown) {
            return Found.Newer(Schema.createEmptyMealPlan(weekId), readOnly = false, ListVersion(deleted, ""), deleted = true)
        }
        if (newest == null || !newest.version().isNewerThan(shown)) return Found.Same
        return when (val parsed = unlock(weekId, newest, signer, again)) {
            is Schema.MealPlanPayloadResult.Ok -> Found.Newer(parsed.plan, parsed.readOnly, newest.version())
            is Schema.MealPlanPayloadResult.DecryptFailed -> Found.Locked(newest.version())
        }
    }

    /** Whether a version newer than [shown] has been received. */
    fun isBehind(weekId: String, shown: ListVersion): Boolean =
        newestSeen[weekId]?.takeIf(::isWanted)?.version()?.isNewerThan(shown) == true

    /**
     * [plan] dated later than anything known about its week, so relays keep this one. [after]:
     * dates of saves that may have reached a relay.
     */
    fun stamped(plan: Schema.MealPlan, after: Long): Schema.MealPlan =
        PlannerMutations.stampForPublish(
            plan,
            nowSeconds = nowSeconds(),
            floorSeconds = maxOf(after, newestSeen[plan.week]?.created_at ?: 0L),
        )

    /** Throws when the signer refuses, or can't be reached. */
    suspend fun sign(signer: NostrSigner, plan: Schema.MealPlan): NostrEvent =
        signing.withLock { MealPlanEvents.createPlanEvent(signer, plan) }

    /** The cook tapped Retry. */
    fun connectNow() = relayPool.connectNow()

    fun signerFor(author: String): NostrSigner? = signerProvider()?.takeIf { it.pubkeyHex == author }

    /** Sends a signed week to the cook's relays, except pantry. True once one of them says it took it. */
    suspend fun publish(event: NostrEvent, plan: Schema.MealPlan): Boolean {
        if (!sendAndConfirm(event)) return false
        eventRepo.cacheEvent(event) // persist for cold start
        if (userPubkeyProvider() == event.pubkey) {
            unlocked[event.id] = Schema.MealPlanPayloadResult.Ok(plan, readOnly = false)
            sawVersion(plan.week, event)
        }
        return true
    }

    private suspend fun sendAndConfirm(event: NostrEvent): Boolean = coroutineScope {
        var waitingFor = Int.MAX_VALUE
        var refusals = 0
        // Listening before it's sent, or a quick answer is missed.
        val taken = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(confirmMs) {
                relayPool.publishResults.first { it.eventId == event.id && (it.accepted || !it.sentAgain && ++refusals >= waitingFor) }.accepted
            } ?: false
        }
        // Never left waiting for a relay to connect: by then somebody may have saved a newer version there.
        waitingFor = relayPool.sendToWriteRelaysExcluding(ClientMessage.event(event), WRITE_EXCLUDE, connectedOnly = true)
        if (waitingFor == 0) {
            taken.cancel()
            false
        } else {
            taken.await()
        }
    }

    /**
     * NIP-09 delete for [weekId], dated just after [shown], the version the cook saw: relays
     * delete every version up to this date. Returns that date once a relay has it, or null.
     * Throws when the signer refuses, or can't be reached.
     */
    suspend fun deleteMealPlan(weekId: String, signer: NostrSigner, shown: ListVersion, after: Long): Long? {
        val stamp = maxOf(nowSeconds(), shown.at + 1, after + 1)
        val deletion = signing.withLock {
            MealPlanEvents.createDeletionEvent(signer, weekId, shown.id.ifEmpty { null }, createdAt = stamp)
        }
        if (isBehind(weekId, shown) || !sendAndConfirm(deletion)) return null
        // Or the copy on the phone, or on a relay that missed this, would bring it back.
        eventRepo.deletedEventsRepo?.markDeletedAddress(KIND, signer.pubkeyHex, Week.dTagForWeek(weekId), stamp)
        return stamp
    }

    // ---- changes waiting on the phone ----------------------------------------

    /** Not any screen's: a change has to reach the phone even when the screen is closing. */
    private val writer = CoroutineScope(SupervisorJob() + processingContext)
    /** By account, what hasn't been written to the phone yet. */
    private val unsentToWrite = ConcurrentHashMap<String, UnsentPlans>()
    /** One read or write at a time. */
    private val storeLock = Any()

    /** Keep what's unsent on the phone, as it is now, in place of what was there. */
    fun keepUnsent(author: String, unsent: UnsentPlans) {
        unsentToWrite[author] = unsent
        writer.launch {
            synchronized(storeLock) {
                val latest = unsentToWrite[author] ?: return@launch
                try {
                    unsentStore.write(author, latest.encode())
                    unsentToWrite.remove(author, latest)
                } catch (e: Exception) {
                    // They're still here until the app closes.
                    Log.w(TAG, "Couldn't keep unsent changes", e)
                }
            }
        }
    }

    /**
     * What was unsent when the app closed, or when [author] signed out. Null when it can't be
     * read right now, so it mustn't be replaced.
     */
    suspend fun readUnsent(author: String): UnsentPlans? = withContext(processingContext) {
        synchronized(storeLock) {
            unsentToWrite[author]?.let { return@withContext it }
            val text = try {
                unsentStore.read(author)
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't read unsent changes", e)
                return@withContext null
            }
            if (text == null) {
                // The first time this version runs.
                return@withContext try {
                    UnsentPlans(unchecked = savedOnPhone(author).filter(::isWanted).mapTo(HashSet()) { it.id })
                } catch (e: Exception) {
                    null
                }
            }
            try {
                UnsentPlans.decode(text)
            } catch (e: Exception) {
                Log.w(TAG, "Unsent changes are damaged", e)
                // Out of the way of new ones, but still on the phone.
                try {
                    unsentStore.write("$author.damaged-${System.currentTimeMillis()}", text)
                    UnsentPlans()
                } catch (e: Exception) {
                    null
                }
            }
        }
    }

    /** Emits a moment after any of the cook's write relays connects. They tend to connect together. */
    fun reconnected(): Flow<Unit> = channelFlow {
        var connected = 0
        var waiting: Job? = null
        relayPool.connectedCount.collect {
            val now = relayPool.getWriteRelayUrls().count(relayPool::isRelayConnected)
            if (now > connected) {
                waiting?.cancel()
                waiting = launch {
                    delay(RECONNECTED_MS)
                    send(Unit)
                }
            }
            connected = now
        }
    }

    /**
     * Logout / account switch: forget everything about the last account. Its unsent changes
     * stay on the phone, for when it signs in again.
     */
    fun reset() {
        decryptGate = SignerDecryptGate()
        newestSeen.clear()
        unlocked.clear()
        silentRelays.clear()
        signing = Mutex()
        unlocking = Mutex()
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000
}

private const val TAG = "Planner"

internal fun NostrEvent.version() = ListVersion(created_at, id)
