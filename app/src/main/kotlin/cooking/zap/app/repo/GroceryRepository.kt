package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.GroceryEvents
import cooking.zap.app.nostr.GroceryEvents.GroceryItem
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerDecryptGate
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.OwnRecords
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
import kotlin.coroutines.CoroutineContext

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
 * **A list is one saved record, so a save replaces all of it.** So the lists are complete
 * only when enough relays confirm it ([OwnRecordReader], same rule as web), and a newer
 * version the cook hasn't seen is never replaced unless they choose to
 * ([GroceryStatus.newer]). A list that can't be unlocked is counted in
 * [GroceryStatus.locked], never treated as gone. Same rules as the planner's view model;
 * they live here because several screens share these lists.
 *
 * Bulk decrypts route through a session [SignerDecryptGate] so repeated Amber
 * denials trip the breaker instead of storming the user.
 *
 * Cache-first paint (ObjectBox persists self-authored 30078 like any own event), then the
 * relays. Until they've answered, the lists can be read but not changed. Debounced saves
 * (2 s per list) via [DebouncedSaver]; new lists and deletes publish immediately.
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
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
) {
    companion object {
        const val KIND = GroceryEvents.KIND
        private const val SAVE_DEBOUNCE_MS = 2_000L
        private const val CACHE_LIMIT = 500
        private const val REFRESH_HOLD_MS = 20_000L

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

        /**
         * NIP-01 replaceable supersession (tested): newer `created_at` wins;
         * same-`created_at` ties keep the LOWEST event id — matching what
         * relays retain, so local state can't diverge from relay state.
         */
        fun supersedes(candidateCreatedAt: Long, candidateId: String, incumbentCreatedAt: Long, incumbentId: String): Boolean =
            candidateCreatedAt > incumbentCreatedAt ||
                (candidateCreatedAt == incumbentCreatedAt && candidateId < incumbentId)
    }

    /** Outcome of a publish attempt, surfaced for the UI (investigation gap 4). */
    sealed interface WriteResult {
        val listId: String
        /** Published to [relayCount] relays (>0). */
        data class Ok(override val listId: String, val relayCount: Int) : WriteResult
        /** Signed but reached ZERO relays — a visible failure, not silence. */
        data class NoRelays(override val listId: String) : WriteResult
        /** No signer (READ_ONLY / signed-out) — nothing was signed. */
        data class SignerMissing(override val listId: String) : WriteResult
        /** Signer threw (e.g. Amber denial) — nothing was published. */
        data class SignerError(override val listId: String, val message: String) : WriteResult
        /** The list belongs to an account that's no longer signed in, so nothing was published. */
        data class AccountChanged(override val listId: String) : WriteResult
        /** A save was stopped, because this phone has received a newer version of the list called [title]. */
        data class NewerExists(override val listId: String, val title: String) : WriteResult
        /** The same for a delete: the list called [title] is still there. */
        data class DeleteStopped(override val listId: String, val title: String) : WriteResult
        /** Ingredients from a recipe couldn't be added, because the list can't be changed now. */
        data class NotAdded(override val listId: String) : WriteResult
    }

    /** A newer version exists than the one the cook changed, so their changes aren't saved. */
    data class NewerVersion(
        /** To show the cook what they'd be choosing. Null when it's locked or isn't [loaded]. */
        val list: GroceryList?,
        /** It couldn't be unlocked. */
        val locked: Boolean,
        /** Its date (seconds). */
        val version: Long,
    ) {
        /** False until it has been read, so there's nothing to choose between yet. */
        val loaded: Boolean get() = list != null || locked
    }

    /** How the last load went, and which lists can't be changed. */
    data class GroceryStatus(
        /** A load has finished since signing in. */
        val initialized: Boolean = false,
        /** Too few relays answered, so lists may be missing or out of date. */
        val loadFailed: Boolean = false,
        /** Lists whose newest version couldn't be unlocked. They aren't shown. */
        val locked: Set<String> = emptySet(),
        /** Lists being loaded again. They can't be changed until that finishes. */
        val refreshing: Set<String> = emptySet(),
        /** Lists that can't be saved or changed until the cook chooses: [keepMine] or [useNewer]. */
        val newer: Map<String, NewerVersion> = emptyMap(),
    ) {
        fun isHeld(listId: String): Boolean = listId in refreshing || listId in newer
    }

    private val _lists = MutableStateFlow<List<GroceryList>>(emptyList())
    /** All of the user's grocery lists, newest-updated first (web ordering). */
    val lists: StateFlow<List<GroceryList>> = _lists.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _status = MutableStateFlow(GroceryStatus())
    val status: StateFlow<GroceryStatus> = _status.asStateFlow()

    private val _writeResults = MutableSharedFlow<WriteResult>(extraBufferCapacity = 16)
    /** Emitted after every publish attempt so the UI can show sent-count / failure. */
    val writeResults: SharedFlow<WriteResult> = _writeResults

    private val reader = OwnRecordReader(relayPool, readTimeouts)
    private val relays =
        OwnRecordRelays(relayPool, outboxRouter, readTimeouts, WRITE_EXCLUDE, userReadRelaysProvider)

    /** A signer may never answer, so a refresh stops edits for this long at most. */
    internal var refreshHoldMs = REFRESH_HOLD_MS

    /** Guards the lists and status together with everything below. Never held while suspended. */
    private val stateLock = Any()
    /** Whose lists these are. */
    private var owner: String? = null
    /** Goes up in [reset], so work for the last account is dropped. */
    private var generation = 0
    /** Goes up with each load, so a replaced one can't finish on the new one's behalf. */
    private var currentLoad = 0
    private var loadJob: Job? = null
    /** Edits made to each list, and how many of them the last finished save included. */
    private val edits = HashMap<String, Int>()
    private val savedEdits = HashMap<String, Int>()
    /** Date (seconds) of the version of each list on screen. */
    private val versions = HashMap<String, Long>()
    /** The newest version of each list received or published this session, even if it's locked. */
    private val newestSeen = HashMap<String, NostrEvent>()
    /** What each version said, by event id, so a signer is asked about it once. */
    private val unlocked = HashMap<String, GroceryList>()

    /** One save or delete at a time. Replaced by [reset], so a signer that never answered the last account can't block the next. */
    @Volatile private var writeMutex = Mutex()

    // Recreated on reset() so a denial streak never crosses account boundaries.
    @Volatile private var decryptGate = SignerDecryptGate()

    private val saver = DebouncedSaver(scope, SAVE_DEBOUNCE_MS) { listId -> save(listId) }

    // ---- state helpers (call with [stateLock] held) --------------------------

    private fun currentById(id: String): GroceryList? = _lists.value.firstOrNull { it.id == id }

    private fun put(list: GroceryList) {
        _lists.value = (_lists.value.filterNot { it.id == list.id } + list).sortedByDescending { it.updatedAt }
    }

    private fun removeLocally(id: String) {
        _lists.value = _lists.value.filterNot { it.id == id }
    }

    /** An edit to [id] that no finished save included. */
    private fun hasUnsavedEdit(id: String): Boolean = (edits[id] ?: 0) > (savedEdits[id] ?: 0)

    private fun forgetNewer(id: String) {
        _status.value = _status.value.copy(newer = _status.value.newer - id)
    }

    private fun sawVersion(id: String, event: NostrEvent) {
        val old = newestSeen[id]
        if (old == null || supersedes(event.created_at, event.id, old.created_at, old.id)) newestSeen[id] = event
    }

    /** Whether a version newer than [basedOn] has arrived. A save made here moves [versions] too. */
    private fun newerExists(id: String, basedOn: Long): Boolean {
        val newest = newestSeen[id] ?: return false
        return newest.created_at > basedOn && isWanted(newest)
    }

    private fun isWanted(event: NostrEvent): Boolean =
        GroceryEvents.listIdFrom(event) != null && eventRepo.deletedEventsRepo?.isEventDeleted(event) != true

    // ---- load ---------------------------------------------------------------

    /**
     * Cache-first paint, then the relays. Replaces any load under way. Lists on screen stay
     * there but can't be changed meanwhile. Unsaved edits are saved afterwards, once it's
     * known whether there's a newer version.
     */
    fun load(pubkey: String? = userPubkeyProvider()) = load(pubkey, retry = false, listId = null)

    /**
     * The cook tapped Try again: load, and ask their signer again, once, for [listId], or for
     * every locked list, even if they declined before. Another decline ends it.
     */
    fun retry(listId: String? = null) = load(userPubkeyProvider(), retry = true, listId = listId)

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
                else -> _status.value.locked + _status.value.newer.filterValues { it.locked }.keys
            }
            _isLoading.value = true
            _status.value = _status.value.copy(refreshing = _lists.value.mapTo(HashSet()) { it.id })
            val started = scope.launch(processingContext) {
                val hold = launch {
                    delay(refreshHoldMs)
                    ifCurrent(load) {
                        _isLoading.value = false
                        _status.value = _status.value.copy(initialized = true, loadFailed = true, refreshing = emptySet())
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
                hold.cancel()
                ifCurrent(load) {
                    _isLoading.value = false
                    _status.value = _status.value.copy(initialized = true, loadFailed = !complete, refreshing = emptySet())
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
        val signer = signerProvider()
        if (signer == null || signer.pubkeyHex != author) return@coroutineScope false
        val reading = async { fetchFromRelays(author) }
        if (!_status.value.initialized) paintFromPhone(author, load, signer)
        val read = reading.await()

        val fromRelays = read.events.filter(::isWanted)
        fromRelays.forEach { eventRepo.cacheEvent(it) } // persist for cold start
        val saved = onThisPhone(author)
        val newest = synchronized(stateLock) {
            if (load != currentLoad) return@coroutineScope false
            fromRelays.forEach { sawVersion(GroceryEvents.listIdFrom(it)!!, it) }
            // A save made while the relays were answering is in newestSeen.
            newestPerList(fromRelays + saved + newestSeen.values.filter(::isWanted))
        }
        ifCurrent(load) {
            // One deleted since isn't locked.
            _status.value = _status.value.copy(locked = _status.value.locked.intersect(newest.keys))
        }
        val gate = decryptGate
        val denialsBefore = gate.denials
        // The list the cook is waiting for goes first.
        for ((id, event) in newest.entries.sortedByDescending { it.key in again }) {
            val declined = retry && gate.denials != denialsBefore
            val list = if (declined) known(event) else unlock(id, event, signer, gate, askAgain = id in again)
            ifCurrent(load) { applyLoaded(id, event, list) }
        }
        read.complete
    }

    private suspend fun paintFromPhone(author: String, load: Int, signer: NostrSigner) {
        val gate = decryptGate
        for ((id, event) in newestPerList(onThisPhone(author))) {
            val list = unlock(id, event, signer, gate, askAgain = false) ?: continue
            ifCurrent(load) {
                if (hasUnsavedEdit(id) || event.created_at <= (versions[id] ?: 0L)) return@ifCurrent
                versions[id] = event.created_at
                put(list)
                // Not after the hold has ended.
                if (_isLoading.value) _status.value = _status.value.copy(refreshing = _status.value.refreshing + id)
            }
        }
    }

    private fun onThisPhone(author: String): List<NostrEvent> = savedOnPhone(author).filter(::isWanted)

    private suspend fun fetchFromRelays(author: String): OwnRecords {
        val (own, allKnown) = relays.own("grocery-", author)
        // Relays can't look for "any grocery list", so this reads everything of this kind.
        val read = reader.readAll(
            subIdPrefix = "grocery-",
            author = author,
            filter = Filter(kinds = listOf(KIND), authors = listOf(author)),
            counted = own,
            also = relays.others(),
        )
        // Lists may be on relays nobody was told to ask.
        return if (allKnown) read else read.copy(complete = false)
    }

    /** Same-`created_at` ties break to the LOWEST event id, so the version kept is the one relays keep. */
    private fun newestPerList(events: Collection<NostrEvent>): Map<String, NostrEvent> {
        val newest = LinkedHashMap<String, NostrEvent>()
        for (event in events) {
            val id = GroceryEvents.listIdFrom(event) ?: continue
            val old = newest[id]
            if (old == null || supersedes(event.created_at, event.id, old.created_at, old.id)) newest[id] = event
        }
        return newest
    }

    private fun known(event: NostrEvent): GroceryList? = synchronized(stateLock) { unlocked[event.id] }

    private suspend fun unlock(
        id: String,
        event: NostrEvent,
        signer: NostrSigner,
        gate: SignerDecryptGate,
        askAgain: Boolean,
    ): GroceryList? = known(event)
        // Saved under the id it was found by, whatever its contents say.
        ?: GroceryEvents.decryptListEvent(event, signer, gate, askAgain)?.copy(id = id)?.also {
            synchronized(stateLock) { if (owner == signer.pubkeyHex) unlocked[event.id] = it }
        }

    /** Put one loaded list on screen, unless what's there is newer. Call with [stateLock] held. */
    private fun applyLoaded(id: String, event: NostrEvent, list: GroceryList?) {
        _status.value = _status.value.copy(refreshing = _status.value.refreshing - id)
        // The cook may have deleted it after it was read, while the load waited for their signer.
        if (!isWanted(event)) return
        val version = versions[id] ?: 0L
        val isNewer = event.created_at > version
        if (hasUnsavedEdit(id)) {
            // The cook's version stays. With a newer one, what happens next is their choice.
            if (isNewer) {
                val newer = NewerVersion(list, locked = list == null, version = event.created_at)
                _status.value = _status.value.copy(newer = _status.value.newer + (id to newer))
            } else {
                forgetNewer(id)
            }
            return
        }
        forgetNewer(id)
        // An older version, after a save made here.
        if (event.created_at < version) return
        if (list == null) {
            // The same version, unlocked earlier: keep it.
            if (!isNewer && currentById(id) != null) return
            removeLocally(id)
            _status.value = _status.value.copy(locked = _status.value.locked + id)
            return
        }
        versions[id] = event.created_at
        put(list)
        _status.value = _status.value.copy(locked = _status.value.locked - id)
    }

    // ---- a newer version than the one the cook changed ----------------------

    /** The cook chose to replace the newer version with theirs. */
    fun keepMine(id: String) {
        synchronized(stateLock) {
            val newer = _status.value.newer[id]
            // Never one they can't see.
            if (newer?.list == null) return
            versions[id] = newer.version
            forgetNewer(id)
        }
        scope.launch(processingContext) { save(id) }
    }

    /** The cook chose the newer version, so their unsaved changes are dropped. */
    fun useNewer(id: String) = synchronized(stateLock) {
        val newer = _status.value.newer[id] ?: return
        val list = newer.list ?: return
        saver.cancel(id)
        savedEdits[id] = edits[id] ?: 0
        versions[id] = newer.version
        forgetNewer(id)
        put(list)
    }

    // ---- mutations (optimistic + debounced publish) -------------------------

    /** Create a new list; publishes IMMEDIATELY (web addList). Returns the id, or null when signed-out. */
    suspend fun createList(title: String): String? {
        val signer = signerProvider() ?: return null
        val id = GroceryEvents.generateListId()
        synchronized(stateLock) {
            if (owner != null && owner != signer.pubkeyHex) reset()
            owner = signer.pubkeyHex
            put(GroceryMutations.createEmptyList(id, title, nowSeconds()))
            edits[id] = 1
        }
        save(id)
        return id
    }

    // These return false for a list that can't be changed now, which stays as it was.

    fun renameList(id: String, title: String) = mutate(id) { GroceryMutations.rename(it, title) }
    fun setNotes(id: String, notes: String) = mutate(id) { GroceryMutations.setNotes(it, notes) }
    fun addItem(id: String, item: GroceryItem) = mutate(id) { GroceryMutations.addItem(it, item) }
    fun editItem(id: String, item: GroceryItem) = mutate(id) { GroceryMutations.editItem(it, item) }
    fun setChecked(id: String, itemId: String, checked: Boolean) =
        mutate(id) { GroceryMutations.setChecked(it, itemId, checked) }
    fun removeItem(id: String, itemId: String) = mutate(id) { GroceryMutations.removeItem(it, itemId) }

    /**
     * Adds [items], and links the recipes they're from, in one save. Waits for a refresh to
     * finish. If the list can't be changed even then, nothing is added and [writeResults] says so.
     */
    fun addFromRecipes(id: String, recipeATags: List<String>, items: List<GroceryItem>) {
        scope.launch(processingContext) {
            _status.first { id !in it.refreshing }
            val added = mutate(id) { list ->
                items.fold(recipeATags.fold(list, GroceryMutations::addRecipeLink), GroceryMutations::addItem)
            }
            if (!added) _writeResults.tryEmit(WriteResult.NotAdded(id))
        }
    }

    /** True while [id] has an edit that isn't saved yet. */
    fun isDirty(id: String): Boolean = synchronized(stateLock) { hasUnsavedEdit(id) }

    /** Apply a pure transform optimistically, then schedule a debounced save. */
    private inline fun mutate(id: String, transform: (GroceryList) -> GroceryList): Boolean = synchronized(stateLock) {
        val current = currentById(id) ?: return false
        if (_status.value.isHeld(id)) return false
        val changed = transform(current)
        if (changed == current) return true
        put(changed)
        edits[id] = (edits[id] ?: 0) + 1
        saver.schedule(id)
        true
    }

    /** Save a list's changes now (e.g. leaving the screen). */
    suspend fun saveNow(id: String) {
        saver.cancel(id)
        save(id)
    }

    /** Also tries again for edits whose last save failed. */
    private suspend fun saveUnsaved() {
        val ids = synchronized(stateLock) { edits.keys.filter(::hasUnsavedEdit) }
        for (id in ids) saveNow(id)
    }

    // ---- publish / delete ---------------------------------------------------

    /**
     * Sign + cache + publish [id] as it is now, with a stamp later than any version of it. Refuses
     * to save it as another account, or over a newer version the cook hasn't seen. Both are
     * checked before signing and again after.
     */
    private suspend fun save(id: String) {
        val result = writeMutex.withLock {
            val startedIn: Int
            val edit: Int
            val basedOn: Long
            val list: GroceryList
            val author: String?
            synchronized(stateLock) {
                // A held list is saved, or not, once the refresh or the cook has decided.
                if (!hasUnsavedEdit(id) || _status.value.isHeld(id)) return
                startedIn = generation
                edit = edits[id] ?: 0
                basedOn = versions[id] ?: 0L
                author = owner
                list = currentById(id)?.let { stamped(it) } ?: return
            }
            val signer = signerProvider() ?: return@withLock WriteResult.SignerMissing(id)
            if (signer.pubkeyHex != author) return@withLock WriteResult.AccountChanged(id)
            if (synchronized(stateLock) { newerExists(id, basedOn) }) return@withLock refused(WriteResult.NewerExists(id, list.title), startedIn)
            val event = try {
                GroceryEvents.createListEvent(signer, list)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock WriteResult.SignerError(id, e.message ?: e.javaClass.simpleName)
            }
            val newerCame = synchronized(stateLock) {
                if (startedIn != generation) return@withLock WriteResult.AccountChanged(id)
                // One may have arrived while the signer was waiting for the cook.
                if (newerExists(id, basedOn)) return@synchronized true
                unlocked[event.id] = list
                sawVersion(id, event)
                savedEdits[id] = edit
                versions[id] = list.updatedAt
                forgetNewer(id)
                // Show the saved stamp, but never over an edit made while this was saving.
                if (!hasUnsavedEdit(id)) put(list)
                false
            }
            if (newerCame) return@withLock refused(WriteResult.NewerExists(id, list.title), startedIn)
            eventRepo.cacheEvent(event) // persist for cold start
            val count = relayPool.sendToWriteRelaysExcluding(ClientMessage.event(event), WRITE_EXCLUDE)
            if (count > 0) WriteResult.Ok(id, count) else WriteResult.NoRelays(id)
        }
        _writeResults.tryEmit(result)
    }

    /** Call with [stateLock] held. */
    private fun stamped(list: GroceryList): GroceryList {
        val newest = maxOf(list.updatedAt, versions[list.id] ?: 0L, newestSeen[list.id]?.created_at ?: 0L)
        return GroceryMutations.stampForPublish(list.copy(updatedAt = newest), nowSeconds())
    }

    /** A write was refused because a newer version has arrived. Loads it, to show it or to ask the cook. */
    private fun refused(result: WriteResult, startedIn: Int): WriteResult {
        val id = result.listId
        synchronized(stateLock) {
            if (startedIn != generation) return WriteResult.AccountChanged(id)
            if (hasUnsavedEdit(id) && id !in _status.value.newer) {
                val notLoaded = NewerVersion(list = null, locked = false, version = 0L)
                _status.value = _status.value.copy(newer = _status.value.newer + (id to notLoaded))
            }
            // A load under way will get to it.
            if (loadJob?.isActive != true) load(owner)
        }
        return result
    }

    /**
     * Delete a list: publish NIP-09 kind-5 immediately (excluding pantry), and take it off the
     * screen once that's signed. Refused while it can't be changed: nobody has seen what would
     * be deleted.
     */
    suspend fun deleteList(id: String) {
        val result = writeMutex.withLock {
            val startedIn: Int
            val basedOn: Long
            val stamp: Long
            val title: String
            val author: String
            val eventId: String?
            synchronized(stateLock) {
                val list = currentById(id) ?: return
                if (_status.value.isHeld(id)) return
                author = owner ?: return
                saver.cancel(id)
                startedIn = generation
                basedOn = versions[id] ?: 0L
                // Deletion must not be OLDER than the list's last (monotonic) stamp, or
                // NIP-09's up-to-created_at rule leaves the newest version alive.
                stamp = stamped(list).updatedAt
                title = list.title
                eventId = newestSeen[id]?.id
            }
            val signer = signerProvider() ?: return@withLock WriteResult.SignerMissing(id)
            if (signer.pubkeyHex != author) return@withLock WriteResult.AccountChanged(id)
            if (synchronized(stateLock) { newerExists(id, basedOn) }) return@withLock refused(WriteResult.DeleteStopped(id, title), startedIn)
            val known = eventId ?: newestPerList(onThisPhone(author))[id]?.id
            val deletion = try {
                GroceryEvents.createDeletionEvent(signer, id, known, createdAt = stamp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock WriteResult.SignerError(id, e.message ?: e.javaClass.simpleName)
            }
            val newerCame = synchronized(stateLock) {
                if (startedIn != generation) return@withLock WriteResult.AccountChanged(id)
                if (newerExists(id, basedOn)) return@synchronized true
                // Or the copy on the phone, or on a relay that missed this, would bring it back.
                eventRepo.deletedEventsRepo?.markDeletedAddress(KIND, author, GroceryEvents.dTagFor(id), stamp)
                newestSeen.remove(id)
                savedEdits[id] = edits[id] ?: 0
                forgetNewer(id)
                removeLocally(id)
                false
            }
            if (newerCame) return@withLock refused(WriteResult.DeleteStopped(id, title), startedIn)
            val count = relayPool.sendToWriteRelaysExcluding(ClientMessage.event(deletion), WRITE_EXCLUDE)
            if (count > 0) WriteResult.Ok(id, count) else WriteResult.NoRelays(id)
        }
        // Still here, so its changes still need saving.
        synchronized(stateLock) { if (hasUnsavedEdit(id)) saver.schedule(id) }
        _writeResults.tryEmit(result)
    }

    // ---- lifecycle ----------------------------------------------------------

    /** Logout / account switch: cancel timers, and forget everything about the last account. */
    fun reset() = synchronized(stateLock) {
        generation++
        currentLoad++
        loadJob?.cancel()
        loadJob = null
        saver.cancelAll()
        owner = null
        edits.clear()
        savedEdits.clear()
        versions.clear()
        newestSeen.clear()
        unlocked.clear()
        writeMutex = Mutex()
        decryptGate = SignerDecryptGate()
        _lists.value = emptyList()
        _status.value = GroceryStatus()
        _isLoading.value = false
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000
}
