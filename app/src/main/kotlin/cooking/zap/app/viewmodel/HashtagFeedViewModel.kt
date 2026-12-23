package cooking.zap.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.PostReader
import cooking.zap.app.relay.PostRelays
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.RelayScoreBoard
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MuteRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class HashtagFeedViewModel(app: Application) : AndroidViewModel(app) {
    private val _notes = MutableStateFlow<List<NostrEvent>>(emptyList())
    val notes: StateFlow<List<NostrEvent>> = _notes

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    /** No relay could be reached, so an empty page doesn't mean there are no posts. */
    private val _loadFailed = MutableStateFlow(false)
    val loadFailed: StateFlow<Boolean> = _loadFailed

    private val _hashtag = MutableStateFlow("")
    val hashtag: StateFlow<String> = _hashtag

    private val _setName = MutableStateFlow<String?>(null)
    val setName: StateFlow<String?> = _setName

    private var relayPoolRef: RelayPool? = null
    private var eventRepoRef: EventRepository? = null
    private var outboxRouterRef: OutboxRouter? = null
    private var relayScoreBoardRef: RelayScoreBoard? = null
    private var loadJob: Job? = null
    private var muteObserverJob: Job? = null
    private val activeSubIds = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var reload: (() -> Unit)? = null
    @Volatile private var noteSub = ""

    fun loadHashtag(
        tag: String,
        relayPool: RelayPool,
        eventRepo: EventRepository,
        muteRepo: MuteRepository? = null,
        outboxRouter: OutboxRouter? = null,
        relayScoreBoard: RelayScoreBoard? = null
    ) {
        _setName.value = null
        val load = { retry: Boolean ->
            loadTags(listOf(tag), tag, relayPool, eventRepo, muteRepo, outboxRouter, relayScoreBoard, retry)
        }
        reload = { load(true) }
        load(false)
    }

    fun loadHashtags(
        tags: List<String>,
        name: String,
        relayPool: RelayPool,
        eventRepo: EventRepository,
        muteRepo: MuteRepository? = null,
        outboxRouter: OutboxRouter? = null,
        relayScoreBoard: RelayScoreBoard? = null
    ) {
        _setName.value = name
        val load = { retry: Boolean ->
            loadTags(tags, tags.firstOrNull() ?: "", relayPool, eventRepo, muteRepo, outboxRouter, relayScoreBoard, retry)
        }
        reload = { load(true) }
        load(false)
    }

    /** Try again now, also relays that failed a moment ago. */
    fun retry() { reload?.invoke() }

    private fun loadTags(
        tags: List<String>,
        displayTag: String,
        relayPool: RelayPool,
        eventRepo: EventRepository,
        muteRepo: MuteRepository?,
        outboxRouter: OutboxRouter?,
        relayScoreBoard: RelayScoreBoard?,
        retry: Boolean
    ) {
        if (tags.isEmpty()) return

        loadJob?.cancel()
        relayPoolRef?.let { closeAllSubs(it) }

        // Before the list is emptied: a post still on its way for the last page then finds
        // it isn't wanted.
        val loadCounter = loads.incrementAndGet()
        noteSub = "hashtag-notes-$loadCounter"
        val currentNoteSub = noteSub
        val currentEngagePrefix = "hashtag-engage-$loadCounter"

        _hashtag.value = displayTag
        _notes.value = emptyList()
        _isLoading.value = true
        _loadFailed.value = false
        relayPoolRef = relayPool
        eventRepoRef = eventRepo
        outboxRouterRef = outboxRouter
        relayScoreBoardRef = relayScoreBoard

        muteObserverJob?.cancel()
        if (muteRepo != null) {
            muteObserverJob = muteRepo.blockedPubkeys
                .onEach { blocked ->
                    _notes.update { notes -> notes.filter { it.pubkey !in blocked } }
                }
                .launchIn(viewModelScope)
        }

        // Not on the main thread: each post's signature is checked.
        loadJob = viewModelScope.launch(Dispatchers.Default) {
            val eventJob = launch {
                relayPool.relayEvents.collect { relayEvent ->
                    if (relayEvent.subscriptionId.startsWith(currentEngagePrefix)) {
                        val e = relayEvent.event
                        when (e.kind) {
                            6, 7, 1018, 9735 -> eventRepo.addEvent(e)
                            1, Nip22.KIND_COMMENT -> {
                                val parentId = Nip10.getReplyTarget(e)
                                if (parentId != null) eventRepo.addReplyCount(parentId, e.id)
                            }
                            5 -> eventRepo.addEvent(e)
                        }
                    }
                }
            }

            // Use the #t filter, not a search query
            val noteFilter = Filter(kinds = listOf(1), tTags = tags, limit = 100)
            activeSubIds.add(currentNoteSub)

            val firstAnswer = CompletableDeferred<Unit>()
            val reading = async {
                PostReader(relayPool).read(
                    currentNoteSub, PostRelays.HASHTAGS, listOf(noteFilter), retry,
                    onRelay = { _, read ->
                        // Don't make the page wait for the slower relay.
                        if (read.finished && _notes.value.isNotEmpty()) {
                            _isLoading.value = false
                            firstAnswer.complete(Unit)
                        }
                    },
                ) { event ->
                    if (!isShown(event, muteRepo)) return@read
                    eventRepo.cacheEvent(event)
                    eventRepo.requestProfileIfMissing(event.pubkey)
                    _notes.update { notes ->
                        if (noteSub != currentNoteSub) notes else (notes + event).sortedByDescending { it.created_at }
                    }
                }.also { firstAnswer.complete(Unit) }
            }

            // Likes, replies and zaps: for both relays' posts together if the second is quick
            firstAnswer.await()
            withTimeoutOrNull(2_000) { reading.join() }
            val early = _notes.value
            subscribeEngagement(relayPool, currentEngagePrefix, early)

            val reads = reading.await()
            relayPool.closeOnAllRelays(currentNoteSub)
            _loadFailed.value = reads.values.none { it.finished }
            _isLoading.value = false
            val earlyIds = early.map { it.id }.toSet()
            subscribeEngagement(relayPool, "$currentEngagePrefix-late", _notes.value.filter { it.id !in earlyIds })

            // Keep collecting for another 10s then clean up
            delay(10_000)
            closeAllSubs(relayPool)
            eventJob.cancel()
        }
    }

    private fun subscribeEngagement(relayPool: RelayPool, engagePrefix: String, notes: List<NostrEvent>) {
        if (notes.isEmpty()) return

        val router = outboxRouterRef
        if (router != null) {
            val eventsByAuthor = mutableMapOf<String, MutableList<String>>()
            for (note in notes) {
                eventsByAuthor.getOrPut(note.pubkey) { mutableListOf() }.add(note.id)
            }
            val safetyNet = relayScoreBoardRef?.getScoredRelays()?.take(5)?.map { it.url } ?: emptyList()
            router.subscribeEngagementByAuthors(engagePrefix, eventsByAuthor, activeSubIds, safetyNet)
        } else {
            // Fallback: ask the relays the notes came from
            val eventIds = notes.map { it.id }.distinct()
            eventIds.chunked(50).forEachIndexed { index, batch ->
                val subId = if (index == 0) engagePrefix else "$engagePrefix-$index"
                activeSubIds.add(subId)
                val filter = Filter(kinds = listOf(1, Nip22.KIND_COMMENT, 5, 6, 7, 1018, 9735), eTags = batch, limit = 500)
                for (url in PostRelays.HASHTAGS) relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(subId, filter))
            }
        }
    }

    private fun isShown(event: NostrEvent, muteRepo: MuteRepository?): Boolean {
        if (event.kind != 1) return false
        if (muteRepo == null) return true
        val threadRoot = Nip10.getRootId(event) ?: Nip10.getReplyTarget(event) ?: event.id
        return !muteRepo.isBlocked(event.pubkey) && !muteRepo.containsMutedWord(event.content) && !muteRepo.isThreadMuted(threadRoot)
    }

    private fun closeAllSubs(relayPool: RelayPool) {
        for (subId in activeSubIds) {
            relayPool.closeOnAllRelays(subId)
        }
        activeSubIds.clear()
    }

    private companion object {
        /** Shared by all hashtag pages: one opened from another must not end the first one's request. */
        val loads = java.util.concurrent.atomic.AtomicLong()
    }

    override fun onCleared() {
        super.onCleared()
        loadJob?.cancel()
        muteObserverJob?.cancel()
        relayPoolRef?.let { closeAllSubs(it) }
    }
}
