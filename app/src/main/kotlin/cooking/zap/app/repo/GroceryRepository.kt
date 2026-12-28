package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.GroceryEvents
import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import cooking.zap.app.nostr.LocalSigner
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
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Encrypted grocery lists (kind 30078) — read/decrypt/write, mirroring web's
 * `groceryStore.ts` behavior on top of the [GroceryEvents] contract layer (#172).
 *
 * **Pantry-excluded write set (approved stop-gate decision):** grocery events
 * publish to the user's write relays + default pool via
 * [RelayPool.sendToWriteRelaysExcluding], EXCLUDING [RelayConfig.MEMBERS_RELAY].
 * The pantry gates 30078 behind NIP-42 membership ("restricted: membership
 * required") and personal encrypted data doesn't belong on the shared recipe
 * relay. The planner port (PR 7) reuses the same exclusion.
 *
 * **A list is one saved record, so a save replaces all of it.** So every save and delete
 * first asks the relays for a newer version, and a save asks again once it's signed. The
 * cook's changes go on top of a newer one ([GroceryCombine]). When that can't be done they
 * stay unsaved, and [GroceryStatus.notices] says why. Same rules as web's `groceryStore.ts`.
 *
 * Lists are complete only when enough relays confirm it ([OwnRecordReader]). A list that
 * can't be unlocked is in [GroceryStatus.locked], and one that's only missing stays: only the
 * cook's own deletion of it means it was deleted.
 *
 * Changes wait on the phone until a relay has them ([UnsentGroceryStore]), and are tried
 * again when the app opens or relays connect.
 *
 * Bulk decrypts route through a session [SignerDecryptGate] so repeated Amber
 * denials trip the breaker instead of storming the user.
 *
 * Cache-first paint (ObjectBox persists self-authored 30078 like any own event), then the
 * relays. Debounced saves (2 s per list) via [DebouncedSaver]; new lists and deletes
 * publish immediately.
 */
class GroceryRepository(
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    private val eventRepo: EventRepository,
    private val scope: CoroutineScope,
    private val processingContext: CoroutineContext = Dispatchers.Default,
    private val userReadRelaysProvider: () -> List<String> = { emptyList() },
    private val userPubkeyProvider: () -> String? = { null },
    private val signerProvider: () -> NostrSigner? = { null },
    /** This account's grocery lists saved on the phone. */
    private val savedOnPhone: (author: String) -> List<NostrEvent> = { author ->
        eventRepo.eventPersistence?.getEventsByAuthorAndKind(author, KIND, limit = CACHE_LIMIT).orEmpty()
    },
    private val unsentStore: UnsentGroceryStore,
    /** Where [LaterGroceryChanges] are kept. */
    private val laterStore: UnsentGroceryStore,
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
) {
    companion object {
        const val KIND = GroceryEvents.KIND
        private const val SAVE_DEBOUNCE_MS = 2_000L
        private const val CACHE_LIMIT = 500
        private const val SLOW_LOAD_MS = 20_000L
        private const val CONFIRM_MS = 10_000L
        private const val RECONNECTED_MS = 1_500L
        /** Enough to know one when it comes back. Each is kept on the phone while there are unsent changes. */
        private const val SENT_KEPT = 10
        /** After this, a tap on Try again signs the list again: a relay may not want one that old. */
        private const val SIGNED_KEPT_SECONDS = 600

        /** Relays a grocery event must never reach — see the class doc. */
        val WRITE_EXCLUDE = setOf(RelayConfig.MEMBERS_RELAY)

        /**
         * Pure write-target computation (tested): the pool's write relays minus
         * [exclude], compared via [RelayConfig.normalizeForCompare] so casing /
         * trailing-slash variants can't dodge the filter. Returned for
         * visibility/tests; the actual send filters the live pool the same way
         * inside [RelayPool.sendToWriteRelaysExcluding].
         */
        fun writeTargets(poolWriteUrls: List<String>, exclude: Set<String>): List<String> {
            val excludeNormalized = exclude.mapTo(HashSet()) { RelayConfig.normalizeForCompare(it) }
            return poolWriteUrls.filterNot { RelayConfig.normalizeForCompare(it) in excludeNormalized }
        }
    }

    /** Why the cook's changes to a list stay here, unsaved. */
    enum class NotSaved {
        /** A newer version couldn't be unlocked. */
        LOCKED,
        /** Too few relays answered, or none took the save. */
        UNCONFIRMED,
        /** The signer refused, or couldn't be reached. */
        REFUSED,
        /** It changed somewhere else twice while this was saving. */
        CHANGED,
        /** It was deleted somewhere else, so the cook has to choose: [keepDeleted] or [removeDeleted]. */
        DELETED,
    }

    /** Why nothing was deleted, or may not have been. */
    enum class NotDeleted {
        /** It was changed somewhere else since the version the cook confirmed deleting. */
        CHANGED,
        /** A newer version couldn't be unlocked. */
        LOCKED,
        /** Too few relays answered. */
        UNCHECKED,
        /** The signer refused, or couldn't be reached. */
        REFUSED,
        /** It was sent, but no relay said it took it. */
        UNCONFIRMED,
    }

    /** Outcome of a publish attempt, surfaced for the UI (investigation gap 4). */
    sealed interface WriteResult {
        val listId: String
        /** A relay has it. */
        data class Ok(override val listId: String) : WriteResult
        /** No signer (READ_ONLY / signed-out) — nothing was signed. */
        data class SignerMissing(override val listId: String) : WriteResult
        /** The list belongs to an account that's no longer signed in, so nothing was published. */
        data class AccountChanged(override val listId: String) : WriteResult
        /** Changes to the list called [title] aren't saved. Not repeated for the same [why] until the cook tries again. */
        data class SaveStopped(override val listId: String, val title: String, val why: NotSaved) : WriteResult
        /** The list called [title] is still there. */
        data class DeleteStopped(override val listId: String, val title: String, val why: NotDeleted) : WriteResult
        /** Ingredients from a recipe couldn't be added, because the list isn't here any more. */
        data class NotAdded(override val listId: String) : WriteResult
    }

    /** What to say about a list's last save. */
    data class Notice(
        val why: NotSaved? = null,
        /** It changed during the save, so the signer is asking about it again. */
        val signingAgain: Boolean = false,
        /** Names of items removed here that the last save kept: they were changed somewhere else. */
        val kept: List<String> = emptyList(),
    )

    /** How the last load went, and what isn't saved. */
    data class GroceryStatus(
        /** A load has finished since signing in. */
        val initialized: Boolean = false,
        /** Too few relays answered, so lists may be missing or out of date. */
        val loadFailed: Boolean = false,
        /** Lists whose newest version couldn't be unlocked. They aren't shown. */
        val locked: Set<String> = emptySet(),
        /** By list id. */
        val notices: Map<String, Notice> = emptyMap(),
        /** Lists with changes that are being saved, or are about to be. */
        val saving: Set<String> = emptySet(),
        /** Lists being deleted. */
        val deleting: Set<String> = emptySet(),
    ) {
        /** A save of this list has failed, and its changes are only here. */
        fun isUnsaved(listId: String): Boolean = notices[listId]?.why != null
    }

    private val _lists = MutableStateFlow<List<GroceryList>>(emptyList())
    /** All of the user's grocery lists, newest-updated first (web ordering). */
    val lists: StateFlow<List<GroceryList>> = _lists.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _status = MutableStateFlow(GroceryStatus())
    val status: StateFlow<GroceryStatus> = _status.asStateFlow()

    private val _writeResults = MutableSharedFlow<WriteResult>(extraBufferCapacity = 16)
    /** Emitted after every publish attempt so the UI can show a failure. */
    val writeResults: SharedFlow<WriteResult> = _writeResults

    private val reader = OwnRecordReader(relayPool, readTimeouts)
    private val relays =
        OwnRecordRelays(relayPool, outboxRouter, readTimeouts, WRITE_EXCLUDE, userReadRelaysProvider)
    private val silentRelays = SilentRelays()

    /** A signer may never answer, so a load says it failed after this long. It goes on meanwhile. */
    internal var slowLoadMs = SLOW_LOAD_MS
    /** How long a relay gets to say it took a save. */
    internal var confirmMs = CONFIRM_MS

    /**
     * Waits before sending again when no relay answered or took a save. Relays can be connected
     * and still too slow, and then no reconnect sets off the next try. Same as the planner's.
     */
    internal var resendMs = listOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L)

    /** A save that's signed, made of the list as it was after [edit]. */
    private class Signed(val event: NostrEvent, val list: GroceryList, val edit: Int)

    /** What's known about one list. Guarded by [stateLock]. */
    private class ListState {
        /** Edits made here, and how many of them relays have. */
        var edits = 0
        var savedEdits = 0
        /** The version the list on screen is built on, and what it held. The cook's changes are the difference. */
        var shown = ListVersion.NONE
        var base: GroceryList? = null
        /** The newest version received or published, even if it's locked. */
        var newest: NostrEvent? = null
        /** Saves sent. One can reach a relay even when it looked like it failed. */
        var sent = emptyList<SentList>()
        /** The last save signed. Sent again as it is while the list stays the same, so the signer isn't asked again. */
        var signed: Signed? = null
        /** The next of [resendMs]. */
        var resend: Job? = null
        /** Date of the deletion found, and of the one the cook kept the list after. */
        var deletedAt = 0L
        var keptAfter = 0L
        /** Removed here but kept, until the save that says so is done. */
        val keptItems = LinkedHashSet<String>()
        /** Goes up when a version from somewhere else is taken in. */
        var merges = 0
        /** The cook tapped Try again: passed to the next save. */
        var tapped = false
        /** The signer said no, so it isn't asked again until the cook does something. */
        var refused = false
        var saving = false
        var deleting = false
        /** Why the last delete was stopped. */
        var notDeleted: NotDeleted? = null
        /** One save or delete at a time. */
        val writing = Mutex()

        /** An edit that no finished save included. */
        val dirty get() = edits > savedEdits
        val newestVersion get() = newest?.version() ?: ListVersion.NONE
        /** A newer version than the one on screen has been received. */
        val isBehind get() = newestVersion.isNewerThan(shown)
    }

    /** Guards the lists and status together with everything below. Never held while suspended. */
    private val stateLock = Any()
    /** Whose lists these are. */
    private var owner: String? = null
    /** Goes up in [reset], so work for the last account is dropped. */
    private var generation = 0
    /** Goes up with each load, so a replaced one can't finish on the new one's behalf. */
    private var currentLoad = 0
    private var loadJob: Job? = null
    private val states = HashMap<String, ListState>()
    /** What each version said, by event id, so a signer is asked about it once. */
    private val unlocked = HashMap<String, GroceryList>()
    /** The owner's unsent changes have been read from the phone. */
    private var restored = false
    /** By account, what hasn't been written to the phone yet. */
    private val unsentToWrite = HashMap<String, List<UnsentList>>()
    /** By list, what was saved since signing in while [restored] was false. */
    private val later = HashMap<String, LaterGroceryChanges>()
    /** One write at a time. Taken before [stateLock], never while holding it. */
    private val storeLock = Any()

    // Recreated on reset(), so a denial streak, or a signer that never answered, never crosses accounts.
    @Volatile private var decryptGate = SignerDecryptGate()
    @Volatile private var unlocking = Mutex()

    private val saver = DebouncedSaver(scope, SAVE_DEBOUNCE_MS) { listId -> save(listId) }

    // ---- state helpers (call with [stateLock] held) --------------------------

    private fun currentById(id: String): GroceryList? = _lists.value.firstOrNull { it.id == id }

    private fun put(list: GroceryList) {
        _lists.value = (_lists.value.filterNot { it.id == list.id } + list).sortedByDescending { it.updatedAt }
    }

    private fun stateOf(id: String) = states.getOrPut(id) { ListState() }

    /** Changes the status, and works out which lists are being saved or deleted. */
    private fun show(change: GroceryStatus.() -> GroceryStatus = { this }) {
        val next = _status.value.change()
        _status.value = next.copy(
            saving = states.filter { (id, s) -> s.dirty && (s.saving || !next.isUnsaved(id)) }.keys,
            deleting = states.filterValues { it.deleting }.keys,
        )
    }

    private fun setNotice(id: String, notice: Notice?) = show {
        copy(notices = if (notice == null) notices - id else notices + (id to notice))
    }

    /** Returns whether that's news to the cook. */
    private fun notSaved(id: String, state: ListState, why: NotSaved): Boolean {
        val old = _status.value.notices[id]?.why
        state.refused = why == NotSaved.REFUSED
        setNotice(id, Notice(why))
        return old != why
    }

    /** Forget everything about a list that's no longer here. */
    private fun forget(id: String) {
        saver.cancel(id)
        states.remove(id)?.resend?.cancel()
        _lists.value = _lists.value.filterNot { it.id == id }
        setNotice(id, null)
        remember()
    }

    private fun sawVersion(id: String, event: NostrEvent) {
        val state = stateOf(id)
        if (event.version().isNewerThan(state.newestVersion)) state.newest = event
    }

    /**
     * Take in what relays have now. False when the cook's changes can't go on top of it, and
     * so can't be saved: [notSaved] has said why.
     */
    private fun takeNewest(id: String, state: ListState, found: Found, stopped: (news: Boolean, why: NotSaved) -> Unit = { _, _ -> }): Boolean {
        fun stop(why: NotSaved): Boolean {
            stopped(notSaved(id, state, why), why)
            return false
        }
        when (found) {
            Found.Unavailable -> return stop(NotSaved.UNCONFIRMED)
            Found.Locked -> return stop(NotSaved.LOCKED)
            is Found.Deleted -> {
                state.deletedAt = found.at
                return stop(NotSaved.DELETED)
            }
            Found.Same -> Unit
            is Found.Newer -> if (found.version.isNewerThan(state.shown)) {
                val mine = currentById(id) ?: return false
                val base = GroceryCombine.baseFor(found.version.id, found.list, state.base, state.sent)
                val combined = GroceryCombine.combine(base, mine, found.list)
                state.keptItems += combined.kept
                // It holds a save made here.
                if (base !== state.base) savedUnread(id, state.base, base)
                state.shown = found.version
                state.base = found.list
                state.signed = null
                if (state.sent.none { it.version == found.version }) state.merges++
                if (!combined.changed) state.savedEdits = state.edits
                put(combined.list)
                remember()
            }
        }
        // It has been unlocked, or has turned up again.
        val why = _status.value.notices[id]?.why
        if (why == NotSaved.LOCKED || why == NotSaved.DELETED) setNotice(id, null)
        return true
    }

    /** Everything here is saved. Say which removed items are back. */
    private fun finished(id: String, state: ListState) {
        val names = currentById(id)?.items.orEmpty().filter { it.id in state.keptItems }.map { it.name }
        state.keptItems.clear()
        state.signed = null
        state.resend?.cancel()
        state.refused = false
        state.tapped = false
        setNotice(id, if (names.isEmpty()) null else Notice(kept = names))
        remember()
    }

    /** The cook's deletion of a list, from here or from relays. 0 when there's none. */
    private fun deletionOf(author: String, id: String): Long =
        eventRepo.deletedEventsRepo?.deletionTimeForAddress(KIND, author, GroceryEvents.dTagFor(id))
            // Not one from before these had dates.
            ?.takeIf { it < Long.MAX_VALUE } ?: 0L

    /** Deleted, and not changed or kept since. */
    private fun ListState.isDeletedAt(at: Long) = at > keptAfter && at > 0 && at >= maxOf(shown.at, newestVersion.at)

    private fun markDeleted(author: String, id: String, at: Long) {
        eventRepo.deletedEventsRepo?.markDeletedAddress(KIND, author, GroceryEvents.dTagFor(id), at)
    }

    private fun isList(event: NostrEvent): Boolean = GroceryEvents.listIdFrom(event) != null

    private fun isWanted(event: NostrEvent): Boolean =
        isList(event) && eventRepo.deletedEventsRepo?.isDeletedByAddress(event) != true

    // ---- changes waiting on the phone ----------------------------------------

    /** Keep what's unsent on the phone, as it is now. Call with [stateLock] held, after every change to it. */
    private fun remember() {
        val author = owner ?: return
        // Or it would replace what hasn't been read yet.
        if (!restored) return
        unsentToWrite[author] = states.filterValues { it.dirty }.mapNotNull { (id, s) ->
            currentById(id)?.let { UnsentList(it, s.base, s.shown, s.sent, s.keptAfter, s.keptItems.toList()) }
        }
        scope.launch(processingContext) { writeUnsent(author) }
    }

    private fun writeUnsent(author: String): Unit = synchronized(storeLock) {
        val lists = synchronized(stateLock) { unsentToWrite[author] } ?: return
        try {
            unsentStore.write(author, UnsentList.encode(lists))
        } catch (e: Exception) {
            // They're still here until the app closes.
            Log.w("Grocery", "Couldn't keep unsent changes", e)
            return
        }
        synchronized(stateLock) { if (unsentToWrite[author] === lists) unsentToWrite.remove(author) }
        // What was just written has taken these into account.
        try {
            if (laterStore.read(author) != null) laterStore.write(author, null)
        } catch (e: Exception) {
            Log.w("Grocery", "Couldn't clear later changes", e)
        }
    }

    /**
     * Relays have what the cook changed from [was] to [saved]. If older changes on the phone
     * haven't been read yet, note it, so they don't undo it: now, or after a restart. Call with
     * [stateLock] held.
     */
    private fun savedUnread(id: String, was: GroceryList?, saved: GroceryList) {
        if (restored || was == null) return
        val author = owner ?: return
        val changes = LaterGroceryChanges.between(was, saved)
        if (changes == LaterGroceryChanges.NONE) return
        later[id] = (later[id] ?: LaterGroceryChanges.NONE) + changes
        scope.launch(processingContext) {
            synchronized(storeLock) {
                // Those have been read since, with this taken into account.
                if (synchronized(stateLock) { restored && owner == author }) return@launch
                try {
                    val kept = readLater(author)
                    laterStore.write(author, LaterGroceryChanges.encode(kept + (id to (kept[id] ?: LaterGroceryChanges.NONE) + changes)))
                } catch (e: Exception) {
                    // Known until the app closes.
                    Log.w("Grocery", "Couldn't keep later changes", e)
                }
            }
        }
    }

    /** Call with [storeLock] held. */
    private fun readLater(author: String): Map<String, LaterGroceryChanges> = try {
        laterStore.read(author)?.let(LaterGroceryChanges::decode).orEmpty()
    } catch (e: Exception) {
        Log.w("Grocery", "Couldn't read later changes", e)
        emptyMap()
    }

    /** Puts back the changes that were unsent when the app closed, or when [author] signed out. */
    private fun restore(author: String) {
        synchronized(stateLock) { if (restored || owner != author) return }
        val keptLater: Map<String, LaterGroceryChanges>
        val unsent = synchronized(storeLock) {
            val unwritten = synchronized(stateLock) { unsentToWrite[author] }
            // What wasn't written yet was read before, with these taken into account.
            keptLater = if (unwritten == null) readLater(author) else emptyMap()
            unwritten ?: readUnsent(author)
        } ?: return // Tried again at the next load, edit or reconnect. Until then nothing replaces it.
        synchronized(stateLock) {
            if (restored || owner != author) return
            restored = true
            for (stored in unsent) {
                val id = stored.mine.id
                val state = stateOf(id)
                val current = currentById(id)
                // Changed again since, saved or not: those stay.
                val u = listOfNotNull(
                    keptLater[id],
                    later[id],
                    current?.let { LaterGroceryChanges.between(state.base ?: it, it) },
                ).fold(LaterGroceryChanges.NONE, LaterGroceryChanges::plus).appliedTo(stored)
                if (current != null) {
                    // It loaded, and may have been changed, while the phone couldn't be read.
                    addStored(state, current, u)
                    continue
                }
                state.apply {
                    edits++
                    shown = u.version
                    base = u.base
                    sent = u.sent
                    keptAfter = u.keptAfter
                    keptItems += u.keptItems
                }
                put(u.mine)
            }
            later.clear()
            remember()
            show()
        }
    }

    /** Null when it can't be read right now. That doesn't mean nothing is unsent. Call with [storeLock] held. */
    private fun readUnsent(author: String): List<UnsentList>? {
        val text = try {
            unsentStore.read(author) ?: return emptyList()
        } catch (e: Exception) {
            Log.w("Grocery", "Couldn't read unsent changes", e)
            return null
        }
        return try {
            UnsentList.decode(text)
        } catch (e: Exception) {
            Log.w("Grocery", "Unsent changes are damaged", e)
            // Out of the way of new ones, but still on the phone.
            try {
                unsentStore.write("$author.damaged-${System.currentTimeMillis()}", text)
                emptyList()
            } catch (e: Exception) {
                null
            }
        }
    }

    /**
     * Puts the changes in [stored] together with [current], the list on screen: first onto the
     * version relays have, then the changes made here since on top, so those win. What neither
     * changed, like fields this app doesn't know, stays as the relays have it. Call with
     * [stateLock] held. [stored] is without what was changed again since.
     */
    private fun addStored(state: ListState, current: GroceryList, stored: UnsentList) {
        val loaded = state.base ?: current
        // The last version that both were changed from.
        val base = GroceryCombine.baseFor(state.shown.id, loaded, stored.base, stored.sent)
        val before = GroceryCombine.combine(base, mine = stored.mine, newer = loaded)
        val combined = GroceryCombine.combine(loaded, mine = current, newer = before.list)
        state.keptAfter = maxOf(state.keptAfter, stored.keptAfter)
        state.sent = (stored.sent.filter { it.version.isNewerThan(state.shown) } + state.sent).takeLast(SENT_KEPT)
        if (combined.list.copy(updatedAt = current.updatedAt) == current) return
        state.keptItems += stored.keptItems + before.kept + combined.kept
        state.edits++
        state.merges++
        put(combined.list)
    }

    /** Tries unsent changes again whenever one of the cook's relays connects. Call once. */
    fun start() {
        scope.launch(processingContext) {
            var connected = 0
            var waiting: Job? = null
            relayPool.connectedCount.collect {
                val now = relayPool.getWriteRelayUrls().count(relayPool::isRelayConnected)
                if (now > connected) {
                    // They tend to connect together, and one save covers them all.
                    waiting?.cancel()
                    waiting = launch {
                        delay(RECONNECTED_MS)
                        resume()
                    }
                }
                connected = now
            }
        }
    }

    /** Tries again to save what's unsent, including from before the app was last closed. */
    fun resume() {
        scope.launch(processingContext) {
            val author = userPubkeyProvider()?.trim().orEmpty()
            if (author.isBlank() || signerProvider()?.pubkeyHex != author) return@launch
            synchronized(stateLock) {
                if (owner != null && owner != author) return@launch
                owner = author
            }
            restore(author)
            val unsent = synchronized(stateLock) { states.values.any { it.dirty } }
            when {
                !unsent || _isLoading.value -> Unit
                _status.value.initialized -> saveUnsaved()
                else -> load(author)
            }
        }
    }

    // ---- load ---------------------------------------------------------------

    /**
     * Cache-first paint, then the relays. Replaces any load under way. Unsaved edits are
     * saved afterwards.
     */
    fun load(pubkey: String? = userPubkeyProvider()) = load(pubkey, retry = false, listId = null)

    /**
     * The cook tapped Try again: load, and ask their signer again, once, for [listId], or for
     * every locked list, even if they declined before. Another decline ends it.
     */
    fun retry(listId: String? = null) {
        relayPool.connectNow()
        load(userPubkeyProvider(), retry = true, listId = listId)
    }

    private fun load(pubkey: String?, retry: Boolean, listId: String?) {
        val author = pubkey?.trim().orEmpty()
        if (author.isBlank()) {
            reset()
            return
        }
        synchronized(stateLock) {
            if (owner != null && owner != author) reset()
            owner = author
            loadJob?.cancel()
            val load = ++currentLoad
            val again = when {
                !retry -> emptySet()
                listId != null -> setOf(listId)
                else -> _status.value.locked
            }
            _isLoading.value = true
            val started = scope.launch(processingContext) {
                val slow = launch {
                    delay(slowLoadMs)
                    ifCurrent(load) {
                        // First what it says, so nobody sees it finished with the old answer.
                        show { copy(initialized = true, loadFailed = true) }
                        _isLoading.value = false
                    }
                }
                val complete = try {
                    loadLists(author, load, retry, again)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Grocery", "Couldn't load grocery lists", e)
                    false
                }
                slow.cancel()
                ifCurrent(load) {
                    show { copy(initialized = true, loadFailed = !complete) }
                    _isLoading.value = false
                }
            }
            loadJob = started
            // On its own, so that another load can't cancel a save halfway.
            scope.launch(processingContext) {
                started.join()
                saveUnsaved()
            }
        }
    }

    private inline fun ifCurrent(load: Int, block: () -> Unit) = synchronized(stateLock) {
        if (load == currentLoad) block()
    }

    /** Returns whether every list was found. */
    private suspend fun loadLists(author: String, load: Int, retry: Boolean, again: Set<String>): Boolean = coroutineScope {
        restore(author)
        val signer = signerProvider()
        if (signer == null || signer.pubkeyHex != author) return@coroutineScope false
        val reading = async { fetchFromRelays(author) }
        if (!_status.value.initialized) paintFromPhone(author, load, signer)
        val read = reading.await()

        val newest = synchronized(stateLock) {
            if (load != currentLoad) return@coroutineScope false
            for ((id, at) in read.deletedAt) markDeleted(author, id, at)
            val fromRelays = read.events.filter(::isList)
            fromRelays.forEach { sawVersion(GroceryEvents.listIdFrom(it)!!, it) }
            for ((id, state) in states.toList()) {
                val at = deletionOf(author, id)
                if (!state.isDeletedAt(at)) continue
                // With unsaved changes, what happens next is the cook's choice. A save under way asks them itself.
                if (!state.dirty) forget(id)
                else if (!state.saving && !state.deleting) takeNewest(id, state, Found.Deleted(at))
            }
            // A save made while the relays were answering is in the states.
            newestPerList((fromRelays + states.values.mapNotNull { it.newest }).filter(::isWanted))
        }
        newest.values.forEach { eventRepo.cacheEvent(it) } // persist for cold start
        val all = newestPerList(newest.values + onThisPhone(author))
        // One deleted since isn't locked.
        ifCurrent(load) { show { copy(locked = locked.intersect(all.keys)) } }
        val gate = decryptGate
        val denialsBefore = gate.denials
        // The list the cook is waiting for goes first.
        for ((id, event) in all.entries.sortedByDescending { it.key in again }) {
            val declined = retry && gate.denials != denialsBefore
            val list = if (declined) known(event) else unlock(id, event, signer, askAgain = id in again)
            ifCurrent(load) { applyLoaded(id, event, list) }
        }
        read.complete
    }

    private suspend fun paintFromPhone(author: String, load: Int, signer: NostrSigner) {
        for ((id, event) in newestPerList(onThisPhone(author))) {
            val list = unlock(id, event, signer, askAgain = false) ?: continue
            ifCurrent(load) { applyLoaded(id, event, list) }
        }
    }

    private fun onThisPhone(author: String): List<NostrEvent> = savedOnPhone(author).filter(::isWanted)

    /** With the date of the cook's deletion, by list id, of any list found there or already here. */
    private suspend fun fetchFromRelays(author: String): OwnRecords {
        val (own, allKnown) = relays.own("grocery-", author)
        val others = relays.others()
        // Relays can't look for "any grocery list", so this reads everything of this kind.
        val read = reader.readAll(
            subIdPrefix = "grocery-",
            author = author,
            filter = Filter(kinds = listOf(KIND), authors = listOf(author)),
            counted = own,
            also = others,
        )
        val ids = synchronized(stateLock) { states.keys.toSet() } +
            (read.events + onThisPhone(author)).mapNotNull(GroceryEvents::listIdFrom)
        // One relay can have missed a deletion that another has. Those that didn't answer just now won't either.
        val answering = own.filter { it !in read.silent && relayPool.isRelayConnected(it) }
        val deletedAt = if (ids.isEmpty() || answering.isEmpty()) emptyMap() else reader.readDeletions(
            subIdPrefix = "grocery-del-",
            author = author,
            kind = KIND,
            dTags = ids.map(GroceryEvents::dTagFor),
            counted = answering,
            also = others,
        ).deletedAt.mapKeys { GroceryEvents.listIdFromDTag(it.key)!! }
        // Lists may be on relays nobody was told to ask.
        return read.copy(complete = read.complete && allKnown, deletedAt = deletedAt)
    }

    /** Same-`created_at` ties break to the LOWEST event id, so the version kept is the one relays keep. */
    private fun newestPerList(events: Collection<NostrEvent>): Map<String, NostrEvent> {
        val newest = LinkedHashMap<String, NostrEvent>()
        for (event in events) {
            val id = GroceryEvents.listIdFrom(event) ?: continue
            val old = newest[id]
            if (old == null || event.version().isNewerThan(old.version())) newest[id] = event
        }
        return newest
    }

    /** What [event] says, if that's known without asking the signer. */
    private fun known(event: NostrEvent): GroceryList? = synchronized(stateLock) {
        unlocked[event.id]
            ?: states[GroceryEvents.listIdFrom(event)]?.sent?.firstOrNull { it.version.id == event.id }?.list
    }

    private suspend fun unlock(id: String, event: NostrEvent, signer: NostrSigner, askAgain: Boolean): GroceryList? {
        known(event)?.let { return it }
        val gate = decryptGate
        // One at a time, so a load and a save don't both ask about the same one.
        return unlocking.withLock {
            known(event)
                // Saved under the id it was found by, whatever its contents say.
                ?: GroceryEvents.decryptListEvent(event, signer, gate, askAgain)?.copy(id = id)?.also {
                    synchronized(stateLock) { if (owner == signer.pubkeyHex) unlocked[event.id] = it }
                }
        }
    }

    /** Put one loaded list on screen, unless what's there is newer. Call with [stateLock] held. */
    private fun applyLoaded(id: String, event: NostrEvent, list: GroceryList?) {
        // The cook may have deleted it after it was read, while the load waited for their signer.
        if (!isWanted(event)) return
        sawVersion(id, event)
        val state = stateOf(id)
        val version = event.version()
        val isNewer = version.isNewerThan(state.shown)
        if (state.dirty) {
            // The cook's changes go on top of a newer one. A save under way does that itself.
            if (!isNewer || state.saving) return
            takeNewest(id, state, if (list == null) Found.Locked else Found.Newer(list, version))
            // It already had every change made here, so no save will follow.
            if (!state.dirty) finished(id, state)
            return
        }
        // The same version, unlocked earlier, or an older one after a save made here.
        if (!isNewer && (currentById(id) != null || version != state.shown)) return
        if (list == null) {
            _lists.value = _lists.value.filterNot { it.id == id }
            show { copy(locked = locked + id) }
            return
        }
        if (isNewer && state.base != null && state.sent.none { it.version == version }) state.merges++
        state.shown = version
        state.base = list
        put(list)
        show { copy(locked = locked - id) }
    }

    // ---- mutations (optimistic + debounced publish) -------------------------

    /** Create a new list, and publish it right away (web addList). Returns the id, or null when signed-out. */
    suspend fun createList(title: String): String? {
        val signer = signerProvider() ?: return null
        synchronized(stateLock) {
            if (owner != null && owner != signer.pubkeyHex) reset()
            owner = signer.pubkeyHex
        }
        restore(signer.pubkeyHex)
        val id = GroceryEvents.generateListId()
        synchronized(stateLock) {
            if (owner != signer.pubkeyHex) return null
            stateOf(id).edits = 1
            put(GroceryMutations.createEmptyList(id, title, nowSeconds()))
            show()
            remember()
        }
        // It's on this phone already, so the cook doesn't have to wait for the relays.
        scope.launch(processingContext) { save(id) }
        return id
    }

    // These return false for a list that isn't here.

    fun renameList(id: String, title: String) = mutate(id) { GroceryMutations.rename(it, title) }
    fun setNotes(id: String, notes: String) = mutate(id) { GroceryMutations.setNotes(it, notes) }
    fun addItem(id: String, item: GroceryItem) = mutate(id) { GroceryMutations.addItem(it, item) }
    fun editItem(id: String, item: GroceryItem) = mutate(id) { GroceryMutations.editItem(it, item) }
    fun setChecked(id: String, itemId: String, checked: Boolean) =
        mutate(id) { GroceryMutations.setChecked(it, itemId, checked) }
    fun removeItem(id: String, itemId: String) = mutate(id) { GroceryMutations.removeItem(it, itemId) }

    /**
     * Adds [items], and links the recipes they're from, in one save. If the list isn't here,
     * nothing is added and [writeResults] says so.
     */
    fun addFromRecipes(id: String, recipeATags: List<String>, items: List<GroceryItem>) {
        val added = mutate(id) { list ->
            items.fold(recipeATags.fold(list, GroceryMutations::addRecipeLink), GroceryMutations::addItem)
        }
        if (!added) _writeResults.tryEmit(WriteResult.NotAdded(id))
    }

    /** True while [id] has an edit that isn't saved yet. */
    fun isDirty(id: String): Boolean = synchronized(stateLock) { states[id]?.dirty == true }

    /** Apply a pure transform optimistically, then schedule a debounced save. */
    private inline fun mutate(id: String, transform: (GroceryList) -> GroceryList): Boolean = synchronized(stateLock) {
        val current = currentById(id) ?: return false
        val changed = transform(current)
        if (changed == current) return true
        val state = stateOf(id)
        put(changed)
        state.edits++
        state.refused = false
        if (_status.value.notices[id]?.kept.orEmpty().isNotEmpty()) setNotice(id, null) else show()
        remember()
        saver.schedule(id)
        // The phone couldn't be read before, so this edit isn't kept there until it can.
        if (!restored) resume()
        true
    }

    /** Save a list's changes now (e.g. leaving the screen). Not if the signer already said no to them. */
    suspend fun saveNow(id: String) {
        if (synchronized(stateLock) { states[id]?.let { !it.dirty || it.refused || it.deleting } != false }) return
        saver.cancel(id)
        save(id)
    }

    /** Also tries again for edits whose last save failed, each on its own: one signer prompt can't hold up the rest. */
    private fun saveUnsaved() {
        val ids = synchronized(stateLock) { states.filterValues { it.dirty }.keys.toList() }
        for (id in ids) scope.launch(processingContext) { saveNow(id) }
    }

    // ---- when a save has stopped ---------------------------------------------

    /** The cook tapped Try again on a list whose changes weren't saved. */
    fun retrySave(id: String) {
        synchronized(stateLock) {
            val state = states[id] ?: return
            state.tapped = true
            state.refused = false
        }
        relayPool.connectNow()
        saver.cancel(id)
        scope.launch(processingContext) { save(id) }
    }

    /** Save a list that was deleted somewhere else, as it is here. */
    fun keepDeleted(id: String) {
        synchronized(stateLock) {
            val state = states[id] ?: return
            state.keptAfter = maxOf(state.keptAfter, state.deletedAt)
            remember()
        }
        retrySave(id)
    }

    /** Take a list that was deleted somewhere else off this phone, with its unsaved changes. Publishes nothing. */
    fun removeDeleted(id: String) {
        val state = synchronized(stateLock) { states[id] } ?: return
        scope.launch(processingContext) {
            // A check may be under way, and find it isn't deleted after all.
            state.writing.withLock {
                synchronized(stateLock) {
                    if (states[id] === state && _status.value.notices[id]?.why == NotSaved.DELETED) forget(id)
                }
            }
        }
    }

    /** The cook has read which items were kept. */
    fun dismissKept(id: String) = synchronized(stateLock) {
        if (_status.value.notices[id]?.kept.orEmpty().isNotEmpty()) setNotice(id, null)
    }

    // ---- check, publish, delete ----------------------------------------------

    /** What relays have for one list, compared with the version on screen. */
    private sealed interface Found {
        data object Same : Found
        data class Newer(val list: GroceryList, val version: ListVersion) : Found
        data object Locked : Found
        /** By the cook, and not changed since. */
        data class Deleted(val at: Long) : Found
        /** Too few relays answered. */
        data object Unavailable : Found
    }

    /** Asks the cook's relays for the newest version of a list. [again]: they tapped Try again. */
    private suspend fun check(id: String, state: ListState, signer: NostrSigner, again: Boolean): Found = try {
        checkRelays(id, state, signer, again)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("Grocery", "Couldn't check for a newer list", e)
        Found.Unavailable
    }

    private suspend fun checkRelays(id: String, state: ListState, signer: NostrSigner, again: Boolean): Found {
        val author = signer.pubkeyHex
        // Made here, and never sent: no relay can have it.
        synchronized(stateLock) {
            if (state.newest == null && state.shown == ListVersion.NONE && state.sent.isEmpty()) return Found.Same
        }
        val (own, allKnown) = relays.own("grocery-", author)
        val read = reader.readBeforeWrite(
            "grocery-check-", author, KIND, GroceryEvents.dTagFor(id), own, relays.others(), silentRelays.skipped(),
        )
        if (!silentRelays.goOn(read.complete && allKnown, read.silent, again)) return Found.Unavailable
        val event = read.events.firstOrNull { GroceryEvents.listIdFrom(it) == id && isList(it) }
        val newest = synchronized(stateLock) {
            if (states[id] !== state) return Found.Unavailable
            event?.let { sawVersion(id, it) }
            read.deletedAt[GroceryEvents.dTagFor(id)]?.let { markDeleted(author, id, it) }
            val deletedAt = deletionOf(author, id)
            if (state.isDeletedAt(deletedAt)) return Found.Deleted(deletedAt)
            if (!state.isBehind) return Found.Same
            state.newest!!
        }
        eventRepo.cacheEvent(newest)
        val list = unlock(id, newest, signer, again) ?: return Found.Locked
        return Found.Newer(list, newest.version())
    }

    /** Save what's been edited. Edits made meanwhile are saved too. [resend] is how many of [resendMs] have passed. */
    private suspend fun save(id: String, resend: Int = 0) {
        val job = currentCoroutineContext()[Job]
        val state = synchronized(stateLock) { states[id] } ?: return
        val result = state.writing.withLock {
            val startedIn: Int
            val author: String
            val again: Boolean
            synchronized(stateLock) {
                if (states[id] !== state || !state.dirty || state.deleting) return
                startedIn = generation
                author = owner ?: return
                if (state.resend !== job) state.resend?.cancel()
                state.resend = null
                again = state.tapped
                state.tapped = false
                state.saving = true
                show()
            }
            try {
                publishEdits(id, state, startedIn, author, again)
            } finally {
                synchronized(stateLock) {
                    state.saving = false
                    if (startedIn == generation) {
                        show()
                        // Never after the signer said no, and not while the cook has to choose.
                        val unconfirmed = _status.value.notices[id]?.why == NotSaved.UNCONFIRMED
                        if (states[id] === state && state.dirty && !state.deleting && unconfirmed && resend < resendMs.size) {
                            state.resend = scope.launch(processingContext) {
                                delay(resendMs[resend])
                                save(id, resend + 1)
                            }
                        }
                    }
                }
            }
        }
        if (result != null) _writeResults.tryEmit(result)
    }

    /** Null when there's nothing to tell the cook. */
    private suspend fun publishEdits(id: String, state: ListState, startedIn: Int, author: String, again: Boolean): WriteResult? {
        /** Call with [stateLock] held. */
        fun gone() = startedIn != generation || states[id] !== state || state.deleting
        fun stopped(news: Boolean, why: NotSaved): WriteResult? =
            if (news || again) WriteResult.SaveStopped(id, currentById(id)?.title.orEmpty(), why) else null
        fun stop(why: NotSaved): WriteResult? = synchronized(stateLock) {
            if (gone()) null else stopped(notSaved(id, state, why), why)
        }

        var found: Found? = null
        var changedMeanwhile = 0
        while (true) {
            val signer = signerProvider() ?: return WriteResult.SignerMissing(id)
            if (signer.pubkeyHex != author) return WriteResult.AccountChanged(id)
            val newest = found ?: check(id, state, signer, again)
            found = null
            val edit: Int
            val list: GroceryList
            val signed: Signed?
            synchronized(stateLock) {
                if (gone()) return null
                var result: WriteResult? = null
                if (!takeNewest(id, state, newest) { news, why -> result = stopped(news, why) }) return result
                // Everything changed here was already there.
                if (!state.dirty) {
                    finished(id, state)
                    return WriteResult.Ok(id)
                }
                edit = state.edits
                signed = state.signed?.takeIf {
                    it.edit == edit && it.event.version().isNewerThan(state.shown) && it.event.created_at > state.keptAfter &&
                        !(again && it.event.created_at < nowSeconds() - SIGNED_KEPT_SECONDS)
                }
                list = signed?.list ?: stamped(state, currentById(id) ?: return null)
            }
            val event = signed?.event ?: try {
                GroceryEvents.createListEvent(signer, list)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Grocery", "Couldn't sign a grocery list", e)
                return stop(NotSaved.REFUSED)
            }
            // A signer can take minutes, and one may have been saved somewhere else since.
            val second = if (signed != null) Found.Same else check(id, state, signer, again)
            val publish = synchronized(stateLock) {
                if (gone()) return null
                if (_status.value.notices[id]?.signingAgain == true) setNotice(id, null)
                (second == Found.Same && !state.isBehind).also {
                    if (it) {
                        if (signed == null) {
                            val save = GroceryCombine.sentList(event.version(), list, state.base, state.sent)
                            state.sent = (state.sent + save).takeLast(SENT_KEPT)
                            state.signed = Signed(event, list, edit)
                            remember()
                        }
                    }
                }
            }
            if (!publish) {
                // Drop what was signed and start from the newer one, but only once.
                if (second is Found.Newer || second == Found.Same) {
                    if (++changedMeanwhile == 2) return stop(NotSaved.CHANGED)
                    if (second is Found.Newer && signer !is LocalSigner) {
                        synchronized(stateLock) { if (!gone()) setNotice(id, Notice(signingAgain = true)) }
                    }
                }
                found = second.takeIf { it != Found.Same }
                continue
            }
            // The first try left it with the relays that aren't connected. Doing that again would hurry them each time.
            val accepted = publishAndConfirm(event, connectedOnly = signed != null)
            synchronized(stateLock) {
                // Sent for an account that has signed out since: the phone still holds it as unsent, and will find it.
                if (startedIn != generation || states[id] !== state) return null
                if (accepted) {
                    unlocked[event.id] = list
                    sawVersion(id, event)
                    state.savedEdits = edit
                    savedUnread(id, state.base, list)
                    state.shown = event.version()
                    state.base = list
                    // Show the saved date, but never over an edit made while this was saving.
                    if (!state.dirty) put(list)
                    remember()
                }
            }
            if (!accepted) return stop(NotSaved.UNCONFIRMED)
            eventRepo.cacheEvent(event) // persist for cold start
            changedMeanwhile = 0
            // Asking the relays again now could fail, and say a saved list isn't saved.
            synchronized(stateLock) {
                if (gone()) return null
                if (!state.dirty) {
                    finished(id, state)
                    return WriteResult.Ok(id)
                }
            }
        }
    }

    /** Sends [event] to the cook's relays, except pantry. True once one of them says it took it. */
    private suspend fun publishAndConfirm(event: NostrEvent, connectedOnly: Boolean = false): Boolean = coroutineScope {
        var waitingFor = Int.MAX_VALUE
        var refusals = 0
        // Listening before it's sent, or a quick answer is missed.
        val taken = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(confirmMs) {
                relayPool.publishResults.first { it.eventId == event.id && (it.accepted || !it.sentAgain && ++refusals >= waitingFor) }.accepted
            } ?: false
        }
        waitingFor = relayPool.sendToWriteRelaysExcluding(ClientMessage.event(event), WRITE_EXCLUDE, connectedOnly)
        if (waitingFor == 0) {
            taken.cancel()
            false
        } else {
            taken.await()
        }
    }

    /** Dated later than any version of it, so relays keep this one. Call with [stateLock] held. */
    private fun stamped(state: ListState, list: GroceryList): GroceryList {
        val newest = maxOf(list.updatedAt, state.shown.at, state.newestVersion.at, state.keptAfter)
        val after = maxOf(newest, state.sent.maxOfOrNull { it.version.at } ?: 0L)
        return GroceryMutations.stampForPublish(list.copy(updatedAt = after), nowSeconds())
    }

    /**
     * The cook confirmed deleting a list: the version that's on screen right now. Checks the
     * relays for a newer one first, and deletes nothing when there is one, or when that
     * can't be known. Otherwise publishes a NIP-09 kind-5 (excluding pantry), and takes the
     * list off the screen once a relay has it.
     */
    fun deleteList(id: String): Job? {
        val state: ListState
        val title: String
        val author: String
        val merges: Int
        val startedIn: Int
        synchronized(stateLock) {
            title = currentById(id)?.title ?: return null
            author = owner ?: return null
            state = stateOf(id)
            if (state.deleting) return null
            // An edit waiting to be saved would bring it back.
            saver.cancel(id)
            state.resend?.cancel()
            state.deleting = true
            merges = state.merges
            startedIn = generation
            show()
        }
        return scope.launch(processingContext) {
            val why = try {
                state.writing.withLock { deleteNow(id, state, startedIn, author, merges) }
            } finally {
                synchronized(stateLock) {
                    state.deleting = false
                    if (startedIn == generation) {
                        show()
                        // Still here, so its changes still need saving.
                        if (states[id] === state && state.dirty && !state.refused) saver.schedule(id)
                    }
                }
            }
            val result = synchronized(stateLock) {
                if (startedIn != generation) return@launch
                state.notDeleted = why
                // The name to look for now.
                if (why == null) WriteResult.Ok(id) else WriteResult.DeleteStopped(id, currentById(id)?.title ?: title, why)
            }
            _writeResults.tryEmit(result)
        }
    }

    /** Null when it's deleted. [merges]: how many versions from elsewhere had been taken in when the cook confirmed. */
    private suspend fun deleteNow(id: String, state: ListState, startedIn: Int, author: String, merges: Int): NotDeleted? {
        val signer = signerProvider() ?: return NotDeleted.REFUSED
        if (signer.pubkeyHex != author) return NotDeleted.REFUSED
        val again = state.notDeleted == NotDeleted.UNCHECKED || state.notDeleted == NotDeleted.LOCKED
        val found = check(id, state, signer, again)
        val stamp: Long
        val eventId: String?
        synchronized(stateLock) {
            if (startedIn != generation || states[id] !== state) return null
            when (found) {
                Found.Unavailable -> return NotDeleted.UNCHECKED
                Found.Locked -> return NotDeleted.LOCKED
                is Found.Newer -> if (state.sent.none { it.version == found.version }) {
                    // Show the cook what they'd be deleting.
                    applyLoaded(id, state.newest!!, found.list)
                    return NotDeleted.CHANGED
                }
                is Found.Deleted, Found.Same -> Unit
            }
            if (state.merges != merges) return NotDeleted.CHANGED
            // At the version the cook confirmed, not now: relays delete every version up to this date. A save of
            // our own can have reached one even if it looked like it failed.
            stamp = maxOf(state.shown.at, state.sent.maxOfOrNull { it.version.at } ?: 0L)
            if (stamp == 0L) {
                // Never saved, so there's nothing to delete anywhere else.
                forget(id)
                return null
            }
            eventId = state.shown.id.ifEmpty { null }
        }
        val deletion = try {
            GroceryEvents.createDeletionEvent(signer, id, eventId, createdAt = stamp)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Grocery", "Couldn't sign a grocery list's deletion", e)
            return NotDeleted.REFUSED
        }
        synchronized(stateLock) {
            if (startedIn != generation || states[id] !== state) return null
            // One may have arrived while the signer was waiting for the cook.
            if (state.merges != merges || state.newestVersion.at > stamp) return NotDeleted.CHANGED
        }
        if (!publishAndConfirm(deletion)) return NotDeleted.UNCONFIRMED
        synchronized(stateLock) {
            // Or the copy on the phone, or on a relay that missed this, would bring it back.
            markDeleted(author, id, stamp)
            if (startedIn == generation && states[id] === state) forget(id)
        }
        return null
    }

    // ---- lifecycle ----------------------------------------------------------

    /**
     * Logout / account switch: cancel timers, and forget everything about the last account.
     * Its unsent changes stay on the phone, for when it signs in again.
     */
    fun reset() = synchronized(stateLock) {
        generation++
        currentLoad++
        loadJob?.cancel()
        loadJob = null
        saver.cancelAll()
        states.values.forEach { it.resend?.cancel() }
        owner = null
        restored = false
        states.clear()
        unlocked.clear()
        later.clear()
        silentRelays.clear()
        unlocking = Mutex()
        decryptGate = SignerDecryptGate()
        _lists.value = emptyList()
        _status.value = GroceryStatus()
        _isLoading.value = false
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000
}
