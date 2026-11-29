package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.RelayHintStore
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.viewmodel.thread.ThreadFlattener
import cooking.zap.app.viewmodel.thread.ThreadItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Drives the video reader: loads the NIP-71 addressable video by its
 * coordinate via [EventRepository.requestAddressableEvent], extracts the
 * playback metadata via [Nip71], and maintains the threaded comment list —
 * the same `#a` / `#e` subscription set the article reader runs, scoped to
 * the video's own coordinate (replies and reactions on 3423x use the `a` tag
 * plus `e`, as for 30023).
 */
class VideoViewModel : ViewModel() {
    private val _video = MutableStateFlow<NostrEvent?>(null)
    val video: StateFlow<NostrEvent?> = _video

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _title = MutableStateFlow<String?>(null)
    val title: StateFlow<String?> = _title

    private val _hashtags = MutableStateFlow<List<String>>(emptyList())
    val hashtags: StateFlow<List<String>> = _hashtags

    private val _publishedAt = MutableStateFlow<Long?>(null)
    val publishedAt: StateFlow<Long?> = _publishedAt

    private val _metadata = MutableStateFlow<Nip71.VideoMetadata?>(null)
    val metadata: StateFlow<Nip71.VideoMetadata?> = _metadata

    // Comments
    private val _comments = MutableStateFlow<List<ThreadItem>>(emptyList())
    val comments: StateFlow<List<ThreadItem>> = _comments

    private val _isCommentsLoading = MutableStateFlow(false)
    val isCommentsLoading: StateFlow<Boolean> = _isCommentsLoading

    private val commentEvents = mutableMapOf<String, NostrEvent>()
    private var currentVideoEventId: String? = null
    private val expandedIds = mutableSetOf<String>()
    private var collectorJob: Job? = null
    private var engagementCollectorJob: Job? = null
    private var rebuildJob: Job? = null
    private var loadJob: Job? = null
    private var metadataBatchJob: Job? = null
    private var relayPoolRef: RelayPool? = null
    private var topRelayUrls: List<String> = emptyList()
    private var relayListRepoRef: RelayListRepository? = null
    private var relayHintStoreRef: RelayHintStore? = null
    private val activeSubIds = mutableListOf<String>()

    // Incremental metadata tracking
    private val metadataSubscribedIds = mutableSetOf<String>()
    private val pendingMetadataIds = mutableSetOf<String>()
    private var metadataBatchIndex = 0

    /**
     * Fetch-by-coordinate relay ladder (cross-client plan): the event cache,
     * then the embedded-hint + default-relay fan-out
     * ([EventRepository.requestAddressableEvent]), then — only for addressable
     * kinds — a broader retry that adds the author's outbox relays plus
     * `wss://relay.divine.video` (where diVine's addressable videos live).
     * Never damus, never nostr.band.
     */
    fun loadVideo(
        kind: Int,
        author: String,
        dTag: String,
        relayHints: List<String>,
        eventRepo: EventRepository,
        relayPool: RelayPool,
        subManager: SubscriptionManager,
        relayListRepo: RelayListRepository? = null,
        relayHintStore: RelayHintStore? = null
    ) {
        this.relayPoolRef = relayPool
        this.relayListRepoRef = relayListRepo
        this.relayHintStoreRef = relayHintStore

        viewModelScope.launch {
            val cached = eventRepo.findAddressableEvent(kind, author, dTag)
                ?: if (Nip71.isAddressableVideoKind(kind)) {
                    eventRepo.findAddressableEvent(kind = otherAddressableKind(kind), author = author, dTag = dTag)
                } else null
            if (cached != null) {
                parseAndEmit(cached)
                return@launch
            }

            eventRepo.requestAddressableEvent(kind, author, dTag, relayHints)

            // Poll for arrival with timeout
            var elapsed = 0L
            while (elapsed < 8000) {
                delay(200)
                elapsed += 200
                val event = findVideo(eventRepo, kind, author, dTag)
                if (event != null) {
                    parseAndEmit(event)
                    return@launch
                }
            }

            // Broader retry: the author's outbox relays plus diVine's relay for
            // addressable kinds only.
            retryBroader(kind, author, dTag, eventRepo, relayPool, subManager)
        }
    }

    private fun otherAddressableKind(kind: Int): Int =
        if (kind == Nip71.KIND_ADDRESSABLE_VIDEO) Nip71.KIND_ADDRESSABLE_SHORT_VIDEO
        else Nip71.KIND_ADDRESSABLE_VIDEO

    private fun findVideo(eventRepo: EventRepository, kind: Int, author: String, dTag: String): NostrEvent? {
        val exact = eventRepo.findAddressableEvent(kind, author, dTag)
        if (exact != null) return exact
        if (!Nip71.isAddressableVideoKind(kind)) return null
        return eventRepo.findAddressableEvent(otherAddressableKind(kind), author, dTag)
    }

    private suspend fun retryBroader(
        kind: Int,
        author: String,
        dTag: String,
        eventRepo: EventRepository,
        relayPool: RelayPool,
        subManager: SubscriptionManager
    ) {
        val addressable = Nip71.isAddressableVideoKind(kind)
        val subId = "video-retry-${System.nanoTime()}"
        activeSubIds.add(subId)
        val filter = Filter(
            kinds = if (addressable) {
                listOf(Nip71.KIND_ADDRESSABLE_VIDEO, Nip71.KIND_ADDRESSABLE_SHORT_VIDEO)
            } else {
                listOf(Nip71.KIND_VIDEO_HORIZONTAL, Nip71.KIND_VIDEO_VERTICAL)
            },
            authors = listOf(author),
            dTags = if (dTag.isEmpty()) null else listOf(dTag),
            limit = 1
        )
        val msg = ClientMessage.req(subId, filter)

        // Author's NIP-65 read relays, then the hint-store hints, capped so the
        // retry stays a fallback rather than a fan-out.
        val outbox = LinkedHashSet<String>()
        relayListRepoRef?.getReadRelays(author)?.let { outbox.addAll(it) }
        if (outbox.isEmpty()) {
            relayHintStoreRef?.getHints(author)?.let { outbox.addAll(it) }
        }
        val urls = LinkedHashSet<String>()
        outbox.take(6).forEach { urls.add(it) }
        // diVine's own relay holds its addressable videos; regular 21/22 spread
        // across general relays and don't need it.
        if (addressable) urls.add(DIVINE_RELAY)
        var sent = false
        for (url in urls) {
            if (relayPool.sendToRelayOrEphemeral(url, msg)) sent = true
        }
        if (!sent) {
            subManager.closeSubscription(subId)
            activeSubIds.remove(subId)
            _isLoading.value = false
            return
        }
        subManager.awaitEoseWithTimeout(subId, 10_000)
        subManager.closeSubscription(subId)
        activeSubIds.remove(subId)

        val event = findVideo(eventRepo, kind, author, dTag)
        if (event != null) parseAndEmit(event) else _isLoading.value = false
    }

    fun loadComments(
        kind: Int,
        author: String,
        dTag: String,
        videoEventId: String?,
        eventRepo: EventRepository,
        relayPool: RelayPool,
        outboxRouter: OutboxRouter,
        subManager: SubscriptionManager,
        metadataFetcher: MetadataFetcher,
        topRelayUrls: List<String>,
        relayListRepo: RelayListRepository? = null,
        relayHintStore: RelayHintStore? = null
    ) {
        this.relayPoolRef = relayPool
        this.topRelayUrls = topRelayUrls
        this.relayListRepoRef = relayListRepo
        this.relayHintStoreRef = relayHintStore
        this.currentVideoEventId = videoEventId
        _isCommentsLoading.value = true

        val coordinate = "$kind:$author:$dTag"
        val commentSubId = "video-comments"
        activeSubIds.add(commentSubId)

        // Also subscribe via e-tag if we have the video event ID — many clients
        // reply with e-tags pointing to the video event, not a-tags
        val eTagSubId = "video-comments-etag"
        if (videoEventId != null) {
            activeSubIds.add(eTagSubId)
        }

        // Collect comment events from both subscriptions
        collectorJob?.cancel()
        collectorJob = viewModelScope.launch {
            relayPool.relayEvents.collect { (event, relayUrl, subId) ->
                if (subId == commentSubId || subId == eTagSubId) {
                    if (event.kind != 1) return@collect
                    val isNew = event.id !in commentEvents
                    if (isNew) {
                        commentEvents[event.id] = event
                        eventRepo.cacheEvent(event)
                        eventRepo.addEventRelay(event.id, relayUrl)
                        if (eventRepo.getProfileData(event.pubkey) == null) {
                            metadataFetcher.addToPendingProfiles(event.pubkey)
                        }
                        // Track for incremental engagement subscriptions
                        synchronized(pendingMetadataIds) {
                            pendingMetadataIds.add(event.id)
                        }
                        scheduleRebuild(videoEventId)
                    }
                }
            }
        }

        // Collect engagement events (reactions, zaps, reposts)
        engagementCollectorJob?.cancel()
        engagementCollectorJob = viewModelScope.launch {
            relayPool.relayEvents.collect { (event, _, subId) ->
                if (!subId.startsWith("video-engage")) return@collect
                when (event.kind) {
                    7, 6 -> eventRepo.addEvent(event)
                    9735 -> {
                        eventRepo.addEvent(event)
                        val zapperPubkey = eventRepo.resolveZapSender(event).first
                        if (zapperPubkey != null && eventRepo.getProfileData(zapperPubkey) == null) {
                            metadataFetcher.addToPendingProfiles(zapperPubkey)
                        }
                    }
                }
            }
        }

        // Two-phase loading matching the article reader pattern
        loadJob = viewModelScope.launch {
            // Phase 1a: Subscribe for comments via `a` tag on author's read relays + top relays
            val commentFilter = Filter(kinds = listOf(1), aTags = listOf(coordinate))
            outboxRouter.subscribeToUserReadRelays(commentSubId, author, commentFilter)
            val aTagMsg = ClientMessage.req(commentSubId, commentFilter)
            for (url in topRelayUrls) {
                relayPool.sendToRelayOrEphemeral(url, aTagMsg)
            }

            // Phase 1b: Also subscribe via e-tag — many clients reply with e-tags
            if (videoEventId != null) {
                val eTagFilter = Filter(kinds = listOf(1), eTags = listOf(videoEventId))
                outboxRouter.subscribeToUserReadRelays(eTagSubId, author, eTagFilter)
                val eTagMsg = ClientMessage.req(eTagSubId, eTagFilter)
                for (url in topRelayUrls) {
                    relayPool.sendToRelayOrEphemeral(url, eTagMsg)
                }
            }

            // Wait for EOSE from both subscriptions
            subManager.awaitEoseWithTimeout(commentSubId, 5_000)
            if (videoEventId != null) {
                subManager.awaitEoseWithTimeout(eTagSubId, 3_000)
            }
            _isCommentsLoading.value = false
            metadataFetcher.sweepMissingProfiles()

            // Phase 2: Seed reply counts from loaded comments + subscribe engagement
            subscribeEngagement(relayPool, videoEventId, coordinate, author, eventRepo, subManager)

            // Start incremental engagement batching for late-arriving comments
            startMetadataBatching(relayPool, author)
        }
    }

    /**
     * Subscribe for engagement data (reactions, zaps, reposts) on the video event
     * itself and all comment events. Seeds reply counts upfront from loaded comments.
     */
    private suspend fun subscribeEngagement(
        relayPool: RelayPool,
        videoEventId: String?,
        coordinate: String,
        authorPubkey: String,
        eventRepo: EventRepository,
        subManager: SubscriptionManager
    ) {
        // Seed reply counts from already-loaded comments (before engagement subscriptions)
        for (event in commentEvents.values) {
            if (isIgnoredStrayKind1(event)) continue
            val parentId = Nip10.getReplyTarget(event) ?: videoEventId ?: continue
            eventRepo.addReplyCount(parentId, event.id)
        }

        // Collect all event IDs we need engagement for: video + comments
        val allEventIds = mutableListOf<String>()
        if (videoEventId != null) allEventIds.add(videoEventId)
        allEventIds.addAll(commentEvents.keys)
        if (allEventIds.isEmpty() && videoEventId == null) return

        // Track these as already subscribed for incremental batching
        metadataSubscribedIds.addAll(allEventIds)

        // Phase 1a: Video engagement via e-tag (high priority) — await EOSE
        if (videoEventId != null) {
            val eTagSubId = "video-engage"
            activeSubIds.add(eTagSubId)
            val eTagFilter = Filter(kinds = listOf(7, 6, 9735), eTags = listOf(videoEventId))
            sendToEngagementRelays(relayPool, eTagSubId, eTagFilter, authorPubkey)
            subManager.awaitEoseWithTimeout(eTagSubId, 3_500)
        }

        // Phase 1b: Video engagement via a-tag coordinate — many clients reference
        // addressable events by coordinate ("34236:<pubkey>:<dtag>") instead of event ID
        val aTagSubId = "video-engage-a"
        activeSubIds.add(aTagSubId)
        val aTagFilter = Filter(kinds = listOf(7, 6, 9735), aTags = listOf(coordinate))
        sendToEngagementRelays(relayPool, aTagSubId, aTagFilter, authorPubkey)
        subManager.awaitEoseWithTimeout(aTagSubId, 3_500)

        // Phase 2: Comment engagement (lower priority) — chunked, fire-and-forget
        val commentIds = commentEvents.keys.toList()
        if (commentIds.isNotEmpty()) {
            commentIds.chunked(50).forEachIndexed { index, batch ->
                val subId = "video-engage-${index + 1}"
                activeSubIds.add(subId)
                val filter = Filter(kinds = listOf(7, 6, 9735), eTags = batch)
                sendToEngagementRelays(relayPool, subId, filter, authorPubkey)
            }
        }
    }

    /**
     * Batch pending event IDs every 500ms into new engagement subscriptions.
     * Late-arriving comments get their engagement data fetched incrementally.
     */
    private fun startMetadataBatching(relayPool: RelayPool, authorPubkey: String) {
        metadataBatchJob = viewModelScope.launch {
            while (true) {
                delay(500)
                val batch = synchronized(pendingMetadataIds) {
                    val newIds = pendingMetadataIds.filter { it !in metadataSubscribedIds }
                    pendingMetadataIds.clear()
                    if (newIds.isEmpty()) null
                    else {
                        metadataSubscribedIds.addAll(newIds)
                        newIds.toList()
                    }
                } ?: continue
                metadataBatchIndex++
                val subId = "video-engage-b$metadataBatchIndex"
                activeSubIds.add(subId)
                val filter = Filter(kinds = listOf(7, 6, 9735), eTags = batch)
                sendToEngagementRelays(relayPool, subId, filter, authorPubkey)
            }
        }
    }

    /**
     * Send subscription to author's read relays + top scored relays.
     * Mirrors ArticleViewModel.sendToEngagementRelays().
     */
    private fun sendToEngagementRelays(
        relayPool: RelayPool, subId: String, filter: Filter, authorPubkey: String
    ) {
        val msg = ClientMessage.req(subId, filter)
        val sent = mutableSetOf<String>()
        for (url in getAuthorRelays(authorPubkey)) {
            if (relayPool.sendToRelayOrEphemeral(url, msg)) sent.add(url)
        }
        for (url in topRelayUrls) {
            if (url !in sent) relayPool.sendToRelayOrEphemeral(url, msg)
        }
    }

    private fun getAuthorRelays(pubkey: String): List<String> {
        val nip65 = relayListRepoRef?.getReadRelays(pubkey)
        if (!nip65.isNullOrEmpty()) return nip65
        val hints = relayHintStoreRef?.getHints(pubkey)
        if (!hints.isNullOrEmpty()) return hints.toList()
        return emptyList()
    }

    private fun scheduleRebuild(videoEventId: String?) {
        rebuildJob?.cancel()
        rebuildJob = viewModelScope.launch {
            delay(100)
            rebuildTree(videoEventId)
        }
    }

    /**
     * Kind 1 notes replying to a 1111 comment are main-feed notes, not comment
     * replies — hidden from the comment tree and never counted.
     */
    private fun isIgnoredStrayKind1(event: NostrEvent): Boolean =
        event.kind == 1 &&
            Nip22.isStrayKind1OnComment(event) { id -> commentEvents[id]?.kind }

    private fun rebuildTree(videoEventId: String?) {
        val parentToChildren = mutableMapOf<String, MutableList<NostrEvent>>()

        for (event in commentEvents.values) {
            if (isIgnoredStrayKind1(event)) continue
            val replyTarget = Nip10.getReplyTarget(event)
            val parentId = when {
                replyTarget != null && replyTarget in commentEvents -> replyTarget
                replyTarget != null && replyTarget == videoEventId -> "root"
                else -> "root"
            }
            parentToChildren.getOrPut(parentId) { mutableListOf() }.add(event)
        }

        for (children in parentToChildren.values) {
            children.sortBy { it.created_at }
        }

        // Video comments share note threads' progressive disclosure, like the
        // article reader's comments.
        _comments.value = ThreadFlattener.flatten(
            rootId = "root",
            rootEvent = null,
            parentToChildren = parentToChildren,
            expandedIds = expandedIds,
            // Fan-out ("show more replies") cap stays disabled for video comments.
            maxSiblingsInline = Int.MAX_VALUE
        )
    }

    /** Expand a folded comment subtree inline. */
    fun expandBranch(anchorId: String) {
        if (expandedIds.add(anchorId)) rebuildTree(currentVideoEventId)
    }

    fun collapseBranch(anchorId: String) {
        if (expandedIds.remove(anchorId)) rebuildTree(currentVideoEventId)
    }

    private fun parseAndEmit(event: NostrEvent) {
        _video.value = event
        _title.value = event.tags.firstOrNull { it.size >= 2 && it[0] == "title" }?.get(1)
        _publishedAt.value = event.tags.firstOrNull { it.size >= 2 && it[0] == "published_at" }
            ?.get(1)?.toLongOrNull()
        _hashtags.value = event.tags.filter { it.size >= 2 && it[0] == "t" }.map { it[1] }
        _metadata.value = Nip71.metadataOf(event)
        _isLoading.value = false
    }

    override fun onCleared() {
        super.onCleared()
        collectorJob?.cancel()
        engagementCollectorJob?.cancel()
        rebuildJob?.cancel()
        loadJob?.cancel()
        metadataBatchJob?.cancel()
        relayPoolRef?.let { pool ->
            for (subId in activeSubIds) pool.closeOnAllRelays(subId)
        }
        activeSubIds.clear()
    }

    companion object {
        private const val DIVINE_RELAY = "wss://relay.divine.video"
    }
}
