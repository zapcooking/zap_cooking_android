package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip09
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.PostReader
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.CommentBlockList
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.viewmodel.thread.RecipeComments
import cooking.zap.app.viewmodel.thread.ThreadItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * The comments under one recipe (#291): kind 1111 events that name the recipe's address,
 * so they stay when the recipe is edited. Reading only; it needs no account.
 */
class RecipeCommentsViewModel : ViewModel() {
    enum class Status {
        LOADING,
        /** At least one relay answered, so finding nothing means there is nothing. */
        LOADED,
        /** No relay answered. */
        FAILED,
    }

    data class State(val status: Status = Status.LOADING, val comments: List<ThreadItem.Post> = emptyList())

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val status = MutableStateFlow(Status.LOADING)

    private val held = MutableStateFlow<Map<String, NostrEvent>>(emptyMap())

    /** Delete requests, as (who asked, which comment). Only the comment's own author counts. */
    private val deletions = MutableStateFlow<Set<Pair<String, String>>>(emptySet())

    private lateinit var coordinate: String
    private lateinit var pool: RelayPool
    private lateinit var eventRepo: EventRepository
    private lateinit var blockList: CommentBlockList
    private lateinit var relays: () -> List<String>
    private lateinit var reader: PostReader

    private var loadJob: Job? = null
    private val openSubs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Does nothing when already open: each recipe screen has its own instance. */
    fun open(
        author: String,
        dTag: String,
        pool: RelayPool,
        eventRepo: EventRepository,
        mutes: MuteRepository,
        blockList: CommentBlockList,
        relays: () -> List<String>,
        deletedByMe: (String) -> Boolean = { false },
        reader: PostReader = PostReader(pool),
    ) {
        if (::coordinate.isInitialized) return
        coordinate = "30023:$author:$dTag"
        this.pool = pool
        this.eventRepo = eventRepo
        this.blockList = blockList
        this.relays = relays
        this.reader = reader

        val reported = eventRepo.deletedEventsRepo?.reported
        val mutesChanged = combine(
            mutes.blockedPubkeys, mutes.mutedWords, reported?.hidden ?: MutableStateFlow(emptySet()),
        ) { _, _, _ -> }
        viewModelScope.launch(Dispatchers.Default) {
            combine(held, deletions, blockList.blocked, mutesChanged, status) { _, deleted, blocked, _, status ->
                // Read now, not taken from the flow: [status] is set after the comments it
                // is about, so "loaded" can never be shown without them.
                val events = held.value
                val comments = RecipeComments.arrange(
                    events.values,
                    blocked,
                    deleted = deleted.mapNotNullTo(HashSet()) { (by, id) -> id.takeIf { events[id]?.pubkey == by } },
                    hidden = {
                        deletedByMe(it.id) || mutes.isBlocked(it.pubkey) || mutes.containsMutedWord(it.content) ||
                            eventRepo.isWotFiltered(it.pubkey, it.kind) || reported?.isHidden(it) == true
                    },
                )
                State(status, comments)
            }.collect { _state.value = it }
        }

        // One this cook deletes here goes at once, before any relay has the request.
        viewModelScope.launch {
            eventRepo.removedEvents.collect { id ->
                val event = held.value[id] ?: return@collect
                if (event.pubkey == eventRepo.currentUserPubkey) deletions.update { it + (event.pubkey to id) }
            }
        }
        // One written here shows as soon as a relay has it.
        viewModelScope.launch { eventRepo.publishedEvents.collect(::take) }
        viewModelScope.launch(Dispatchers.Default) { askAboutNewComments() }
        load(retry = false)
    }

    /** The cook tapped "Try again". Comments already showing stay. */
    fun retry() = load(retry = true)

    private fun load(retry: Boolean) {
        if (loadJob?.isActive == true) return
        status.value = Status.LOADING
        viewModelScope.launch { blockList.refresh() }
        loadJob = viewModelScope.launch(Dispatchers.Default) {
            val sub = "$SUB_PREFIX${nextSub.getAndIncrement()}"
            openSubs += sub
            val filter = Filter(kinds = listOf(Nip22.KIND_COMMENT), capitalATags = listOf(coordinate), limit = 500)

            // New comments keep coming on the same request after the first answer.
            val live = viewModelScope.launch(Dispatchers.Default) {
                pool.relayEvents.collect {
                    if (it.subscriptionId == sub && it.event.id !in held.value && it.event.verifySignature()) take(it.event)
                }
            }
            var settling: Job? = null
            val reads = reader.read(
                sub, relays(), listOf(filter), retry = retry,
                onRelay = { _, read ->
                    // One relay's answer is enough. The others get a moment, not the full wait.
                    if (read.finished && settling == null) {
                        settling = viewModelScope.launch {
                            delay(OTHERS_MS)
                            status.value = Status.LOADED
                        }
                    }
                },
                onPost = ::take,
            )
            if (reads.values.any { it.finished }) {
                settling?.cancel()
                status.value = Status.LOADED
            } else {
                live.cancel()
                close(sub)
                status.value = Status.FAILED
            }
        }
    }

    private fun take(event: NostrEvent) {
        if (!RecipeComments.belongsTo(event, coordinate)) return
        eventRepo.cacheEvent(event)
        eventRepo.requestProfileIfMissing(event.pubkey)
        held.update { it + (event.id to event) }
    }

    /** For comments as they arrive: whether their author deleted them, and their likes, zaps and reposts. */
    private suspend fun askAboutNewComments() {
        val asked = HashSet<String>()
        while (true) {
            held.first { it.keys.any { id -> id !in asked } }
            delay(BATCH_MS)
            val fresh = held.value.values.filter { it.id !in asked }
            asked += fresh.map { it.id }
            for (batch in fresh.chunked(100)) {
                val ids = batch.map { it.id }
                val sub = "${SUB_PREFIX}about-${nextSub.getAndIncrement()}"
                val filters = listOf(
                    Filter(kinds = listOf(5), authors = batch.map { it.pubkey }.distinct(), eTags = ids),
                    Filter(kinds = listOf(6, 7, 9735), eTags = ids),
                )
                val subs = PostReader.subIds(sub, filters)
                openSubs += subs
                reader.read(sub, relays(), filters) { event ->
                    if (event.kind == 5) {
                        val gone = Nip09.getDeletedEventIds(event).map { event.pubkey to it }
                        deletions.update { it + gone }
                    } else {
                        eventRepo.addEvent(event)
                    }
                }
                subs.forEach(::close)
            }
        }
    }

    private fun close(sub: String) {
        openSubs -= sub
        pool.closeOnAllRelays(sub)
    }

    override fun onCleared() {
        super.onCleared()
        openSubs.toList().forEach(::close)
    }

    companion object {
        /** Every request made here starts with this. */
        internal const val SUB_PREFIX = "recipe-comments-"
        private val nextSub = AtomicInteger(0)
        private const val OTHERS_MS = 1_500L
        private const val BATCH_MS = 300L
    }
}
