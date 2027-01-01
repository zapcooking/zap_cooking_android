package cooking.zap.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.api.ScheduleFailure
import cooking.zap.app.api.ScheduledItem
import cooking.zap.app.api.ZapCookingApi
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip09
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.LastDraftCache
import cooking.zap.app.repo.WaitingDrafts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class DraftsViewModel(app: Application) : AndroidViewModel(app) {

    // Shared with ComposeViewModel's "continue where you left off" fast path: deleting a draft
    // here must also drop the local cache, or the composer silently restores the deleted text.
    private val lastDraftCache = LastDraftCache(app)
    private val keyRepo = KeyRepository(app)
    private val waitingDrafts = WaitingDrafts(app, keyRepo)

    private val _drafts = MutableStateFlow<List<Nip37.Draft>>(emptyList())
    val drafts: StateFlow<List<Nip37.Draft>> = _drafts

    /** Pending soonest first, then failed; see [orderScheduled]. */
    private val _scheduledPosts = MutableStateFlow<List<ScheduledItem>>(emptyList())
    val scheduledPosts: StateFlow<List<ScheduledItem>> = _scheduledPosts

    /** First load with nothing to show yet (full-screen spinner). */
    private val _scheduledLoading = MutableStateFlow(false)
    val scheduledLoading: StateFlow<Boolean> = _scheduledLoading

    /** A pull-to-refresh is in flight (the pull indicator). */
    private val _scheduledRefreshing = MutableStateFlow(false)
    val scheduledRefreshing: StateFlow<Boolean> = _scheduledRefreshing

    /** Why the last load failed (a string resource), or null. Rows from an earlier load stay visible. */
    private val _scheduledError = MutableStateFlow<Int?>(null)
    val scheduledError: StateFlow<Int?> = _scheduledError

    /** Rows whose cancel request has not answered yet. */
    private val _cancellingIds = MutableStateFlow<Set<String>>(emptySet())
    val cancellingIds: StateFlow<Set<String>> = _cancellingIds

    /** One-shot messages about a cancel (string resources), for a snackbar. */
    private val _scheduledMessages = MutableSharedFlow<Int>(extraBufferCapacity = 4)
    val scheduledMessages: SharedFlow<Int> = _scheduledMessages

    private var scheduledLists = ScheduledLists()
    private var scheduledLoadGeneration = 0

    /** The account in [drafts], or null before the first load. */
    @Volatile private var loadedFor: String? = null
    private var draftsJob: Job? = null
    private val showing = Mutex()
    /** Newest version seen of each draft, so an older copy from a slow relay can't bring back one
     *  that was replaced or deleted. Use with [showing] held. */
    private val latestCreatedAt = HashMap<String, Long>()
    private val draftsSubId = "drafts_${System.currentTimeMillis()}"
    private var scheduledJob: Job? = null

    fun loadDrafts(relayPool: RelayPool, signer: NostrSigner?, deletedEventsRepo: DeletedEventsRepository? = null) {
        val author = signer?.pubkeyHex
        val loaded = author != null && author == loadedFor
        if (!loaded) {
            // The list belongs to one account.
            draftsJob?.cancel()
            loadedFor = author
            _drafts.value = emptyList()
        }
        if (signer == null) return

        val filter = Filter(
            kinds = listOf(Nip37.KIND_DRAFT),
            authors = listOf(signer.pubkeyHex),
            limit = Nip37.DRAFTS_LIMIT
        )
        val job = viewModelScope.launch(Dispatchers.Default) {
            if (!loaded) showing.withLock { latestCreatedAt.clear() }
            // Every time the screen opens: without a connection, the relays can't add these.
            for (event in waitingDrafts.of(signer.pubkeyHex)) show(event, signer)
            if (loaded) return@launch

            // Write relays may be idle right after launch.
            relayPool.ensureWriteRelaysConnected(2_000)
            // Asked only once this is listening, or a quick relay's answer is missed.
            relayPool.events.onSubscription {
                val req = ClientMessage.req(draftsSubId, filter)
                // Mirror saveDraft's fallback: a draft may have been persisted via sendToAllRelays when
                // the user had no reachable write relays, so query every connected relay when write
                // relays yield none.
                if (relayPool.sendToWriteRelays(req) == 0) relayPool.sendToAllRelays(req)
            }.collect { event ->
                if (event.kind != Nip37.KIND_DRAFT) return@collect
                if (event.pubkey != signer.pubkeyHex) return@collect
                if (show(event, signer)) waitingDrafts.relayHas(event)
            }
        }
        if (!loaded) draftsJob = job
    }

    /** Puts [event] in the list, or takes its draft out if it's a delete. False if it isn't genuine or can't be read. */
    private suspend fun show(event: NostrEvent, signer: NostrSigner): Boolean = showing.withLock {
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: return false
        if (loadedFor != signer.pubkeyHex) return false
        // A bad copy must not count as the newest version, take a draft out, or throw out what waits
        // on the phone.
        if (!event.verifySignature()) return false

        val prev = latestCreatedAt[dTag]
        if (prev != null && event.created_at < prev) return true

        // NIP-37 deletes a draft by publishing a replacement with empty content. Our
        // iPhone app sends an encrypted note with no text or tags instead. Match iOS
        // Wisp: show every non-empty draft and do not cross-reference the kind-5
        // deletion registry, which hid drafts iOS still shows.
        val decrypted = try {
            if (event.content.isBlank()) "" else signer.nip44Decrypt(event.content, signer.pubkeyHex)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Skipped without advancing latestCreatedAt, so a valid older copy from another
            // relay can still win.
            return false
        }
        val draft = if (decrypted.isBlank()) null else Nip37.parseDraft(event, decrypted) ?: return false
        // Another account may have been opened while the signer was asked.
        if (loadedFor != signer.pubkeyHex) return false
        latestCreatedAt[dTag] = event.created_at
        if (draft == null || (draft.content.isBlank() && draft.tags.isEmpty())) {
            removeDraftLocally(dTag)
        } else {
            addDraftLocally(draft)
        }
        true
    }

    private fun publishScheduled(lists: ScheduledLists) {
        scheduledLists = lists
        _scheduledPosts.value = lists.rows
        _scheduledError.value = lists.failure?.let(::scheduleListFailureMessageRes)
    }

    /**
     * Load the scheduled list from the Zap Cooking scheduler API: `?status=pending`, then
     * `?status=failed` ([loadScheduledLists]). Called on every screen entry and on pull to
     * refresh ([userInitiated]), so a post scheduled a moment ago in the composer — or on
     * the web — is there the next time the screen opens. Rows already shown stay visible
     * while it runs.
     */
    fun loadScheduledPosts(api: ZapCookingApi, signer: NostrSigner?, userInitiated: Boolean = false) {
        scheduledJob?.cancel()
        val generation = ++scheduledLoadGeneration
        if (signer == null) {
            publishScheduled(ScheduledLists(failure = ScheduleFailure.SignedOut))
            _scheduledLoading.value = false
            _scheduledRefreshing.value = false
            return
        }
        _scheduledLoading.value = _scheduledPosts.value.isEmpty() && !userInitiated
        _scheduledRefreshing.value = userInitiated

        scheduledJob = viewModelScope.launch {
            try {
                val loaded = loadScheduledLists(
                    previous = scheduledLists,
                    list = { status -> api.listScheduled(signer, status) },
                    emit = { lists ->
                        // Pending is on screen as soon as it returns; the spinner does not
                        // wait for the failed call.
                        if (generation == scheduledLoadGeneration) {
                            publishScheduled(lists)
                            _scheduledLoading.value = false
                        }
                    },
                )
                if (generation == scheduledLoadGeneration) publishScheduled(loaded)
            } finally {
                // A newer load owns the flags once it has started.
                if (generation == scheduledLoadGeneration) {
                    _scheduledLoading.value = false
                    _scheduledRefreshing.value = false
                }
            }
        }
    }

    /**
     * Cancel a pending scheduled post. The row stays until the server answers
     * ([cancelOutcome]): it is removed only when the post really is cancelled or no longer
     * pending, and kept — with the reason — when the cancel did not happen. The list is
     * refreshed afterwards either way.
     */
    fun cancelScheduledPost(id: String, api: ZapCookingApi, signer: NostrSigner?) {
        if (id in _cancellingIds.value) return
        _cancellingIds.value = _cancellingIds.value + id
        viewModelScope.launch {
            try {
                val outcome = cancelOutcome(api.cancelScheduled(signer, id))
                if (outcome.removeRow) publishScheduled(scheduledLists.without(id))
                outcome.messageRes?.let { _scheduledMessages.tryEmit(it) }
            } finally {
                _cancellingIds.value = _cancellingIds.value - id
            }
            loadScheduledPosts(api, signer)
        }
    }

    fun deleteDraft(
        dTag: String,
        relayPool: RelayPool,
        signer: NostrSigner?,
        deletedEventsRepo: DeletedEventsRepository? = null
    ) {
        if (signer == null) return
        removeDraftLocally(dTag)
        waitingDrafts.remove(signer.pubkeyHex, dTag)
        // Drop the local compose fast-path cache when it points at this draft — otherwise the
        // composer resurrects the deleted text on next open regardless of relay propagation.
        lastDraftCache.clearIfId(signer.pubkeyHex, dTag)
        // Persist locally first so any future relay response for this coord is silently dropped,
        // even before the kind 5 deletion propagates.
        deletedEventsRepo?.markDeletedAddress(Nip37.KIND_DRAFT, signer.pubkeyHex, dTag)

        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.Default) {
            // NIP-09: publish an addressable-delete (kind 5 with "a" tag) so relays drop the draft.
            val deletionTags = Nip09.buildAddressableDeletionTags(Nip37.KIND_DRAFT, signer.pubkeyHex, dTag)
            val deleteEvent = DraftDeleteSigning.signOrNull(
                label = "draft delete (kind 5)",
                normal = { signer.signEvent(kind = 5, content = "", tags = deletionTags) },
                silent = { signer.signEventSilently(kind = 5, content = "", tags = deletionTags) }
            )
            if (deleteEvent != null) sendWithFallback(relayPool, signer.pubkeyHex, ClientMessage.event(deleteEvent))

            // Also publish an empty-content replacement so clients that don't honor NIP-09 (or that
            // use the replace-by-address semantics of NIP-37) still observe deletion. Skip it when
            // the kind-5 sign already failed terminally, so we don't re-launch the signer UI a
            // second time for the same user action.
            val replacement = if (deleteEvent == null) null else DraftDeleteSigning.blankOrNull(signer, dTag)
            if (replacement != null) {
                val kept = waitingDrafts.keep(replacement)
                waitingDrafts.send(relayPool, replacement, kept == WaitingDrafts.Kept.YES)
            }

            // One toast per delete action if either deletion event ultimately failed to sign.
            if (deleteEvent == null || replacement == null) DraftDeleteSigning.toastFailed(app)
        }
    }

    /**
     * Mirror ComposeViewModel.saveDraft's relay fallback: a draft may have been persisted via
     * sendToAllRelays (no reachable write relays), so its deletion must be able to reach those
     * same relays or the "deleted" draft reappears. Write relays → reconnect+retry → all relays.
     * Only while [author]'s account is open. The empty copy waits for it on the phone.
     */
    private suspend fun sendWithFallback(relayPool: RelayPool, author: String, message: String) {
        fun isOpen() = keyRepo.getPubkeyHex() == author
        if (!isOpen()) return
        var sent = relayPool.sendToWriteRelays(message)
        if (sent == 0 && relayPool.ensureWriteRelaysConnected(2_000) > 0) {
            if (!isOpen()) return
            sent = relayPool.sendToWriteRelays(message)
        }
        if (sent == 0 && isOpen()) relayPool.sendToAllRelays(message)
    }

    fun addDraftLocally(draft: Nip37.Draft) {
        val current = _drafts.value.toMutableList()
        val idx = current.indexOfFirst { it.dTag == draft.dTag }
        if (idx >= 0) {
            current[idx] = draft
        } else {
            current.add(draft)
        }
        _drafts.value = current.sortedByDescending { it.createdAt }
    }

    fun removeDraftLocally(dTag: String) {
        _drafts.value = _drafts.value.filter { it.dTag != dTag }
    }

    fun resetLoadState() {
        draftsJob?.cancel()
        loadedFor = null
        scheduledJob?.cancel()
        scheduledJob = null
        scheduledLoadGeneration++
        scheduledLists = ScheduledLists()
        _scheduledPosts.value = emptyList()
        _scheduledLoading.value = false
        _scheduledRefreshing.value = false
        _scheduledError.value = null
        _cancellingIds.value = emptySet()
    }
}
