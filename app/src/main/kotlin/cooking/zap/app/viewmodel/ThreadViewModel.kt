package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip09
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.viewmodel.thread.ThreadFlattener
import cooking.zap.app.viewmodel.thread.ThreadItem
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.ml.NSpamClassifier
import cooking.zap.app.ml.NoteInput
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.RelayHintStore
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.repo.SafetyPreferences
import cooking.zap.app.repo.SpamAuthorCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ThreadViewModel : ViewModel() {
    private val _rootEvent = MutableStateFlow<NostrEvent?>(null)
    val rootEvent: StateFlow<NostrEvent?> = _rootEvent

    private val _flatThread = MutableStateFlow<List<ThreadItem>>(emptyList())
    val flatThread: StateFlow<List<ThreadItem>> = _flatThread

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _scrollToIndex = MutableStateFlow(-1)
    val scrollToIndex: StateFlow<Int> = _scrollToIndex

    private val _spamThread = MutableStateFlow<List<Pair<NostrEvent, Int>>>(emptyList())
    val spamThread: StateFlow<List<Pair<NostrEvent, Int>>> = _spamThread

    private val _spamExpanded = MutableStateFlow(false)
    val spamExpanded: StateFlow<Boolean> = _spamExpanded

    private val threadEvents = mutableMapOf<String, NostrEvent>()
    private var rootId: String = ""
    private var scrollTargetId: String? = null
    /**
     * Ids the live reply stream was scoped to when it opened — the root, the
     * seed, and the uppercase `E` anchors of every comment held at the time.
     * The ingest guard checks against this set so what the screen accepts
     * matches what the REQ actually asked the relays for.
     */
    private var streamTargets: Set<String> = emptySet()
    /**
     * The note this thread was opened on (the tapped note), before re-rooting.
     * `rootId` resolves to the conversation root, so this is the only handle on
     * "the note they came for": the default reply parent for the sticky bar.
     */
    private var seedEventId: String? = null
    /** Anchors whose depth-capped subtree the user expanded inline (Threads-style). */
    private val expandedIds = mutableSetOf<String>()
    private var muteRepo: MuteRepository? = null
    private val activeMetadataSubs = mutableListOf<String>()
    private var relayPoolRef: RelayPool? = null
    private var topRelayUrls: List<String> = emptyList()
    private var relayListRepoRef: RelayListRepository? = null
    private var relayHintStoreRef: RelayHintStore? = null
    private var currentUserPubkey: String? = null

    // Spam filter
    private var spamClassifier: NSpamClassifier? = null
    private var spamAuthorCache: SpamAuthorCache? = null
    private var safetyPrefs: SafetyPreferences? = null
    private var contactRepo: ContactRepository? = null
    private var eventRepoRef: EventRepository? = null
    private val spamScoringPubkeys = mutableSetOf<String>()

    // Jobs for cleanup
    private var collectorJob: Job? = null
    private var loadJob: Job? = null
    private var rebuildJob: Job? = null
    private var metadataBatchJob: Job? = null
    private var muteObserverJob: Job? = null
    private var deletionObserverJob: Job? = null

    // Incremental metadata tracking
    private val metadataSubscribedIds = mutableSetOf<String>()
    private val pendingMetadataIds = mutableSetOf<String>()
    private var metadataBatchIndex = 0

    fun clearScrollTarget() {
        _scrollToIndex.value = -1
        scrollTargetId = null
    }

    /** Scrolls to [eventId] once it appears in the flattened thread — e.g. a freshly
     *  published reply, which chronological sibling ordering can place far below
     *  the fold. Resolves immediately if the event is already in the thread;
     *  otherwise each rebuild retries until it shows up. */
    fun requestScrollTo(eventId: String) {
        scrollTargetId = eventId
        val index = _flatThread.value.indexOfFirst { it is ThreadItem.Post && it.event.id == eventId }
        if (index >= 0) _scrollToIndex.value = index
    }

    fun toggleSpamExpanded() {
        _spamExpanded.value = !_spamExpanded.value
    }

    /** Expand a folded subtree inline. Scroll-position anchoring is handled in the screen. */
    fun expandBranch(anchorId: String) {
        if (expandedIds.add(anchorId)) rebuildTree()
    }

    fun collapseBranch(anchorId: String) {
        if (expandedIds.remove(anchorId)) rebuildTree()
    }

    fun markNotSpam(pubkey: String) {
        safetyPrefs?.addToSpamSafelist(pubkey)
        scheduleRebuild()
    }

    /**
     * Event backing the sticky reply bar's parent — the note the thread was
     * opened on, not the re-rooted conversation root. Null only when the seed
     * event hasn't been fetched yet (cold deep-link); callers fall back to the
     * focal root.
     */
    val composerDefaultParent: NostrEvent?
        get() = threadEvents[seedEventId]

    fun loadThread(
        eventId: String,
        eventRepo: EventRepository,
        relayPool: RelayPool,
        outboxRouter: OutboxRouter,
        subManager: SubscriptionManager,
        metadataFetcher: MetadataFetcher,
        muteRepo: MuteRepository? = null,
        topRelayUrls: List<String> = emptyList(),
        relayListRepo: RelayListRepository? = null,
        relayHintStore: RelayHintStore? = null,
        spamClassifier: NSpamClassifier? = null,
        spamAuthorCache: SpamAuthorCache? = null,
        safetyPrefs: SafetyPreferences? = null,
        contactRepo: ContactRepository? = null,
        /** Looks for a Bite with this id, which the thread's own request leaves out. */
        findClip: (suspend (String) -> NostrEvent?)? = null,
    ) {
        seedEventId = eventId
        this.muteRepo = muteRepo
        this.spamClassifier = spamClassifier
        this.spamAuthorCache = spamAuthorCache
        this.safetyPrefs = safetyPrefs
        this.contactRepo = contactRepo
        this.eventRepoRef = eventRepo
        // Reactively rebuild thread when blocked users change (e.g. blocking mid-thread)
        muteObserverJob?.cancel()
        muteObserverJob = muteRepo?.let { repo ->
            viewModelScope.launch {
                repo.blockedPubkeys.collect { scheduleRebuild() }
            }
        }
        this.relayPoolRef = relayPool
        this.topRelayUrls = topRelayUrls
        this.relayListRepoRef = relayListRepo
        this.relayHintStoreRef = relayHintStore
        this.currentUserPubkey = eventRepo.currentUserPubkey

        // Resolve root from cached event (we clicked on it, so it's in cache)
        val cached = eventRepo.getEvent(eventId)
        if (cached != null) {
            val resolvedRoot = Nip10.getRootId(cached) ?: Nip10.getReplyTarget(cached) ?: eventId
            rootId = resolvedRoot
            scrollTargetId = if (resolvedRoot != eventId) eventId else null
            threadEvents[cached.id] = cached

            if (resolvedRoot != eventId) {
                val cachedRoot = eventRepo.getEvent(resolvedRoot)
                if (cachedRoot != null) {
                    _rootEvent.value = cachedRoot
                    threadEvents[cachedRoot.id] = cachedRoot
                }
            } else {
                _rootEvent.value = cached
            }
        } else {
            rootId = eventId
        }

        // Seed from cache: BFS walks nested replies (getCachedThreadEvents already filters deletions)
        val cachedEvents = eventRepo.getCachedThreadEvents(rootId)
        // Kind 1111 replays alongside kind 1: the reply-graph BFS can't see a
        // comment branch that hangs off a mid-thread note, but every comment
        // names the conversation root in its uppercase `E` tag. Dropping them
        // here made a reopened thread paint with the kind-1 replies only until
        // the live stream happened to re-deliver the comments — which the
        // `#e`-only half of the stream never fully did.
        val cachedComments = eventRepo.getCachedCommentsRootedOn(rootId)
        for (event in cachedEvents + cachedComments) {
            if (threadEvents.containsKey(event.id)) continue
            // Posts cached before the block. Dropped, with no "View" row to reveal them.
            if (MuteRepository.isAppBlocked(event.pubkey)) continue
            threadEvents[event.id] = event
            if (event.id == rootId) _rootEvent.value = event
        }
        streamTargets = buildStreamTargets()
        rebuildTree()
        if (cachedEvents.size + cachedComments.size > 1) {
            _isLoading.value = false
        }

        // Prune thread state when any event is removed (e.g. NIP-09 deletion processed by EventRepository
        // via the feed sub, thread-reactions sub, or anywhere else).
        deletionObserverJob?.cancel()
        deletionObserverJob = viewModelScope.launch {
            eventRepo.removedEvents.collect { removedId ->
                if (threadEvents.remove(removedId) != null) {
                    synchronized(pendingMetadataIds) { pendingMetadataIds.remove(removedId) }
                    metadataSubscribedIds.remove(removedId)
                    if (removedId == rootId) _rootEvent.value = null
                    scheduleRebuild()
                }
            }
        }

        // Direct RelayPool collection — no dependency on FeedViewModel
        collectorJob = viewModelScope.launch {
            relayPool.relayEvents.collect { (event, relayUrl, subscriptionId) ->
                if (subscriptionId != "thread-root" && subscriptionId != "thread-replies") return@collect

                // Route kind 5 deletions through EventRepository so they mark the target deleted
                // and fire removedEvents; the observer above will prune threadEvents.
                if (event.kind == 5) {
                    eventRepo.addEvent(event)
                    return@collect
                }

                // Admit NIP-22 comments (kind 1111): a reply to a comment must itself
                // be a comment, so a kind-1-only filter would show the thread as empty.
                if (event.kind != 1 && event.kind != Nip22.KIND_COMMENT) return@collect

                // Silently drop events the user has already deleted on some other client/session.
                if (eventRepo.deletedEventsRepo?.isDeleted(event) == true) return@collect

                eventRepo.cacheEvent(event)
                eventRepo.addEventRelay(event.id, relayUrl)

                if (Nip10.isStandaloneQuote(event)) return@collect

                // Validate: the event must belong to this thread by either
                // threading system's convention — a lowercase `e` naming a
                // stream target (NIP-10 replies) or an uppercase `E` naming
                // one (NIP-22 comments at any depth). Case matters: `E` and
                // `e` are different tags; a reply to a comment carries `e` =
                // that comment and `E` = the root, so a lowercase-only check
                // drops every comment-to-comment branch. Relays aren't fully
                // trusted here (some ignore tag filters), so the guard is
                // re-checked client-side against the ids the REQ scoped to.
                if (event.id != rootId && !Nip22.threadsOffRoot(event, streamTargets)) {
                    return@collect
                }

                val isNew = event.id !in threadEvents
                threadEvents[event.id] = event
                if (event.id == rootId) {
                    _rootEvent.value = event
                }
                if (isNew) {
                    // Queue profile fetch for new authors
                    if (eventRepo.getProfileData(event.pubkey) == null) {
                        metadataFetcher.addToPendingProfiles(event.pubkey)
                    }
                    // Track for incremental metadata subscriptions
                    synchronized(pendingMetadataIds) {
                        pendingMetadataIds.add(event.id)
                    }
                    scheduleRebuild()
                }
            }
        }

        // Also collect thread reactions/engagement + deletions for replies
        viewModelScope.launch {
            relayPool.relayEvents.collect { (event, _, subscriptionId) ->
                if (!subscriptionId.startsWith("thread-reactions")) return@collect
                when (event.kind) {
                    5, 7, 6, 1018 -> eventRepo.addEvent(event)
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

        // Two-phase loading with outbox routing
        loadJob = viewModelScope.launch {
            // Phase 1: Fetch root if not cached
            val needsFetchRoot = _rootEvent.value == null || _rootEvent.value?.id != rootId
            if (needsFetchRoot) {
                if (!eventRepo.isPrivate(rootId)) {
                    // Only for the post that was opened: its page is what checks for a deletion.
                    val clipSearch = findClip?.takeIf { rootId == seedEventId }?.let { find ->
                        launch { find(rootId)?.let { showClip(it, eventRepo, metadataFetcher) } }
                    }
                    val found = clipSearch?.let { search ->
                        launch {
                            _rootEvent.first { it != null }
                            search.cancel()
                        }
                    }
                    relayPool.sendToAll(ClientMessage.req("thread-root", Filter(ids = listOf(rootId))))
                    subManager.awaitEoseWithTimeout("thread-root", 5_000)
                    clipSearch?.join()
                    found?.cancel()
                }
                // The root can be unreachable — old notes get pruned from every
                // relay. Degrade: keep the seed as the screen root and keep
                // streaming — a truncated-but-correct branch beats an empty
                // screen. The seed's own `E` anchor joins the stream targets
                // below so its comment subtree still subscribes; the anchor
                // walk must NOT climb NIP-10 above a comment's anchor, since a
                // comment subtree can hang off a mid-thread note.
                val seedId = seedEventId
                if (_rootEvent.value == null && seedId != null && rootId != seedId) {
                    threadEvents[seedId]?.let { seed ->
                        rootId = seedId
                        _rootEvent.value = seed
                        scrollTargetId = null
                        streamTargets = buildStreamTargets()
                        rebuildTree()
                    }
                }
            }

            // Phase 2: Now we (hopefully) have the root — use outbox routing for replies.
            // Query for events tagging the root OR the seed — root catches the whole
            // tree, seed catches direct children that some relays store without the
            // root e-tag. NIP-22 comments add their uppercase `E` anchors — usually
            // the seed itself when the true root is unreachable — or the whole
            // comment branch is invisible to both filters.
            val rootEvent = _rootEvent.value
            streamTargets = buildStreamTargets()
            // [streamTargets] itself keeps the private replies: it also says what belongs in this thread.
            val targetList = eventRepo.withoutPrivate(streamTargets)
            // Two filters in ONE REQ gives relay-side OR; folding `#e` and `#E`
            // into a single filter would AND them and match nothing new. A
            // NIP-10 reply carries the root in a lowercase `e`, but a NIP-22
            // comment names only its *immediate parent* there and puts the root
            // in uppercase `E` — a `#e`-only REQ returns top-level comments and
            // strands every comment-to-comment branch below them (relay-verified
            // on a four-deep chain: `#e` returns one event, `#E` returns four).
            // Kind 5 rides the reply filter — a deletion e-tags its target like
            // a reply does, so deletions arrive alongside replies with no extra
            // round-trip.
            val repliesFilter = Filter(
                kinds = listOf(1, 5, Nip22.KIND_COMMENT),
                eTags = targetList,
                limit = 500
            )
            val commentRootFilter = Filter(
                kinds = listOf(Nip22.KIND_COMMENT),
                capitalETags = targetList,
                limit = 500
            )
            val twoFilterReq = ClientMessage.req("thread-replies", listOf(repliesFilter, commentRootFilter))
            if (targetList.isNotEmpty()) {
                if (rootEvent != null) {
                    outboxRouter.subscribeToUserReadRelays(
                        "thread-replies", rootEvent.pubkey, listOf(repliesFilter, commentRootFilter)
                    )
                } else {
                    // Root still not found — query all relays as fallback
                    relayPool.sendToAll(twoFilterReq)
                }
                // Also query top scored relays as safety net
                for (url in topRelayUrls) {
                    relayPool.sendToRelayOrEphemeral(url, twoFilterReq)
                }

                // Wait for replies EOSE, then hide spinner
                subManager.awaitEoseWithTimeout("thread-replies", 5_000)
            }
            _isLoading.value = false

            // Baseline metadata subscription for all events known at this point
            subscribeThreadMetadata(relayPool, eventRepo, subManager)

            // Start incremental metadata batching for late arrivals
            startMetadataBatching(relayPool, eventRepo)
        }
    }

    private fun showClip(clip: NostrEvent, eventRepo: EventRepository, metadataFetcher: MetadataFetcher) {
        if (clip.id != rootId || _rootEvent.value != null) return
        eventRepo.cacheEvent(clip)
        threadEvents[clip.id] = clip
        _rootEvent.value = clip
        if (eventRepo.getProfileData(clip.pubkey) == null) metadataFetcher.addToPendingProfiles(clip.pubkey)
        rebuildTree()
    }

    /**
     * The ids the reply stream and ingest guard scope to: the conversation
     * root, the seed (the tapped note), and the uppercase `E` anchor of every
     * kind-1111 comment already held — a NIP-22 subtree anchors on its `E`
     * root, which can sit mid-tree (a kind-1 thread that switched to comments
     * partway down), and when a held comment anchors elsewhere — typically the
     * seed itself when the true root is unreachable — that anchor must be
     * targeted or the whole comment branch is invisible to both filters.
     */
    private fun buildStreamTargets(): Set<String> {
        val targets = mutableSetOf(rootId)
        seedEventId?.let { targets.add(it) }
        for (event in threadEvents.values) {
            if (Nip22.isComment(event)) {
                Nip22.rootEventId(event)?.let { targets.add(it) }
            }
        }
        return targets
    }

    /**
     * Debounced tree rebuild — cancels any pending rebuild and waits 100ms.
     * 50 rapid events = 1 rebuild instead of 50.
     */
    private fun scheduleRebuild() {
        rebuildJob?.cancel()
        rebuildJob = viewModelScope.launch {
            delay(100)
            rebuildTree()
        }
    }

    /**
     * Get the best relay URLs for a pubkey: NIP-65 read relays, falling back to relay hints.
     */
    private fun getAuthorRelays(pubkey: String): List<String> {
        val nip65 = relayListRepoRef?.getReadRelays(pubkey)
        if (!nip65.isNullOrEmpty()) return nip65
        val hints = relayHintStoreRef?.getHints(pubkey)
        if (!hints.isNullOrEmpty()) return hints.toList()
        return emptyList()
    }

    /**
     * Send a subscription to author relays + top scored relays.
     */
    private fun sendToEngagementRelays(
        relayPool: RelayPool, subId: String, filter: Filter, authorPubkey: String?
    ) {
        val msg = ClientMessage.req(subId, filter)
        val sent = mutableSetOf<String>()
        if (authorPubkey != null) {
            for (url in getAuthorRelays(authorPubkey)) {
                if (relayPool.sendToRelayOrEphemeral(url, msg)) sent.add(url)
            }
        }
        for (url in topRelayUrls) {
            if (url !in sent) relayPool.sendToRelayOrEphemeral(url, msg)
        }
    }

    private suspend fun subscribeThreadMetadata(
        relayPool: RelayPool,
        eventRepo: EventRepository,
        subManager: SubscriptionManager
    ) {
        for (subId in activeMetadataSubs) relayPool.closeOnAllRelays(subId)
        activeMetadataSubs.clear()

        val eventIds = threadEvents.keys.toList()
        if (eventIds.isEmpty()) return

        for (event in threadEvents.values) {
            if (event.id == rootId) continue
            if (isIgnoredStrayKind1(event)) continue
            val parentId = Nip10.getReplyTarget(event) ?: rootId
            eventRepo.addReplyCount(parentId, event.id)
        }

        // Track these as already subscribed
        metadataSubscribedIds.addAll(eventIds)

        val rootAuthorPubkey = _rootEvent.value?.pubkey

        // Phase 1: Root note engagement (high priority) — await EOSE for reliable counts
        // The answers to a private reply come from the message relays, for all of the member's messages.
        if (!eventRepo.isPrivate(rootId)) {
            val rootSubId = "thread-reactions"
            activeMetadataSubs.add(rootSubId)
            // Include kind 5 so reply deletions (which reference the reply id, not the root) also arrive here.
            val rootFilter = Filter(kinds = listOf(5, 7, 6, 1018, 9735), eTags = listOf(rootId))
            sendToEngagementRelays(relayPool, rootSubId, rootFilter, rootAuthorPubkey)
            subManager.awaitEoseWithTimeout(rootSubId, 3_500)
        }

        // Phase 2: Reply engagement (lower priority) — fire-and-forget
        val replyIds = eventRepo.withoutPrivate(eventIds.filter { it != rootId })
        if (replyIds.isNotEmpty()) {
            replyIds.chunked(50).forEachIndexed { index, batch ->
                val subId = "thread-reactions-${index + 1}"
                activeMetadataSubs.add(subId)
                val filter = Filter(kinds = listOf(5, 7, 6, 1018, 9735), eTags = batch)
                sendToEngagementRelays(relayPool, subId, filter, rootAuthorPubkey)
            }
        }
    }

    /**
     * Batch pending metadata IDs every 500ms into new subscriptions.
     * Late-arriving events get their engagement data fetched incrementally.
     */
    private fun startMetadataBatching(relayPool: RelayPool, eventRepo: EventRepository) {
        metadataBatchJob = viewModelScope.launch {
            while (true) {
                delay(500)
                val batch = synchronized(pendingMetadataIds) {
                    val newIds = pendingMetadataIds.filter { it !in metadataSubscribedIds }
                    pendingMetadataIds.clear()
                    if (newIds.isEmpty()) null
                    else {
                        metadataSubscribedIds.addAll(newIds)
                        eventRepo.withoutPrivate(newIds).ifEmpty { null }
                    }
                } ?: continue
                metadataBatchIndex++
                val subId = "thread-reactions-b$metadataBatchIndex"
                activeMetadataSubs.add(subId)
                val filter = Filter(kinds = listOf(5, 7, 6, 1018, 9735), eTags = batch)
                sendToEngagementRelays(relayPool, subId, filter, _rootEvent.value?.pubkey)
            }
        }
    }

    private fun scoreAuthorsAsync(pubkeys: Set<String>) {
        val classifier = spamClassifier ?: return
        val cache = spamAuthorCache ?: return
        val repo = eventRepoRef ?: return
        viewModelScope.launch(Dispatchers.Default) {
            var changed = false
            for (pubkey in pubkeys) {
                val notes = repo.getCachedEventsByAuthor(pubkey, 1, 10)
                if (notes.isEmpty()) continue
                val inputs = notes.map { e -> NoteInput(e.content, e.tags, e.created_at) }
                val score = classifier.score(inputs) ?: continue
                cache.put(pubkey, score, inputs.size)
                if (score >= 0.7f) changed = true
            }
            if (changed) withContext(Dispatchers.Main) { scheduleRebuild() }
        }
    }

    override fun onCleared() {
        super.onCleared()
        collectorJob?.cancel()
        loadJob?.cancel()
        rebuildJob?.cancel()
        metadataBatchJob?.cancel()
        muteObserverJob?.cancel()
        deletionObserverJob?.cancel()
        relayPoolRef?.let { pool ->
            pool.closeOnAllRelays("thread-root")
            pool.closeOnAllRelays("thread-replies")
            for (subId in activeMetadataSubs) pool.closeOnAllRelays(subId)
        }
        activeMetadataSubs.clear()
    }


    /**
     * Kind 1 notes replying to a 1111 comment sit outside the comment namespace —
     * they are main-feed notes, not comment-thread replies, so they are hidden
     * from the thread tree and never counted. Private gift-wrapped replies are
     * exempt: private comment publishing is not implemented yet, so a
     * reply-to-a-comment rumor is still kind 1. Ports barrydeen/wisp#667.
     */
    private fun isIgnoredStrayKind1(event: NostrEvent): Boolean =
        event.kind == 1 &&
            eventRepoRef?.isPrivate(event) != true &&
            Nip22.isStrayKind1OnComment(event) { id ->
                (threadEvents[id] ?: eventRepoRef?.getEvent(id))?.kind
            }

    private fun rebuildTree() {
        val parentToChildren = mutableMapOf<String, MutableList<NostrEvent>>()
        val spamEnabled = safetyPrefs?.spamFilterEnabled?.value == true
        val spamEvents = mutableListOf<NostrEvent>()
        val pubkeysToScore = mutableSetOf<String>()

        val deletedRepo = eventRepoRef?.deletedEventsRepo

        val admissible = mutableListOf<NostrEvent>()
        val mutedEventIds = mutableSetOf<String>()
        for (event in threadEvents.values) {
            if (event.id == rootId) continue
            if (deletedRepo?.isDeleted(event) == true) continue
            // Muted replies stay in the tree, flagged for the UI's per-row
            // placeholder reveal (iOS/web parity) — their own replies still
            // hang off them. The placeholder wins over the filters below, as
            // on iOS, so quote/WoT/stray checks are skipped for them.
            val isMuted = muteRepo?.isBlocked(event.pubkey) == true
            if (!isMuted) {
                if (Nip10.isStandaloneQuote(event)) continue
                if (eventRepoRef?.isWotFiltered(event.pubkey, event.kind) == true) continue
                if (isIgnoredStrayKind1(event)) continue
            }
            admissible.add(event)
            if (isMuted) mutedEventIds.add(event.id)
        }

        // Degraded root: the conversation root never arrived, so the screen
        // re-rooted onto the seed while the stream is still scoped to the true
        // root — the `#E` result (and the cache replay keyed on it) carries the
        // seed's ancestors and siblings too, and re-parenting every
        // missing-parent event onto the root would render earlier comments as
        // descendants of the seed. Degrade to the seed's descendant closure: a
        // truncated-but-correct branch beats a mis-rooted one. Recomputed on
        // every rebuild, so a late arrival whose parent lands after it joins
        // on the next pass.
        val seed = seedEventId?.let { threadEvents[it] }
        if (seed != null && rootId == seed.id && (Nip10.getRootId(seed) ?: seed.id) != seed.id) {
            val closure = seedDescendantClosure(rootId, admissible)
            admissible.retainAll { it.id in closure }
        }

        for (event in admissible) {
            if (spamEnabled && spamClassifier != null &&
                event.pubkey != currentUserPubkey &&
                contactRepo?.isFollowing(event.pubkey) != true &&
                safetyPrefs?.isSpamSafelisted(event.pubkey) != true
            ) {
                val noteCount = eventRepoRef?.getCachedEventsByAuthor(event.pubkey, 1, 10)?.size ?: 0
                val cached = spamAuthorCache?.get(event.pubkey, noteCount)
                if (cached != null && cached >= 0.7f) {
                    spamEvents.add(event)
                    continue
                }
                if (cached == null && event.pubkey !in spamScoringPubkeys) {
                    pubkeysToScore.add(event.pubkey)
                }
            }

            var parentId = Nip10.getReplyTarget(event) ?: rootId
            if (parentId != rootId && parentId !in threadEvents) {
                parentId = rootId
            }
            parentToChildren.getOrPut(parentId) { mutableListOf() }.add(event)
        }

        spamEvents.sortBy { it.created_at }
        _spamThread.value = spamEvents.map { it to 0 }

        if (pubkeysToScore.isNotEmpty()) {
            spamScoringPubkeys.addAll(pubkeysToScore)
            scoreAuthorsAsync(pubkeysToScore)
        }

        // Chronological reply order (iOS parity). Previously own replies were
        // hoisted to the top of each sibling group; iOS just sorts by time.
        for (children in parentToChildren.values) {
            children.sortBy { it.created_at }
        }

        val root = threadEvents[rootId]
        val flattened = ThreadFlattener.flatten(
            rootId = rootId,
            rootEvent = root,
            parentToChildren = parentToChildren,
            expandedIds = expandedIds,
            scrollTargetId = scrollTargetId,
            // Fan-out ("show more replies") cap lands with its UI toggle in Phase 3.
            maxSiblingsInline = Int.MAX_VALUE,
            mutedIds = mutedEventIds
        )
        _flatThread.value = flattened

        val targetId = scrollTargetId
        if (targetId != null) {
            val index = flattened.indexOfFirst { it is ThreadItem.Post && it.event.id == targetId }
            if (index >= 0) {
                _scrollToIndex.value = index
            }
        }
    }
}

/**
 * The ids of [events] whose parent chain of **held** events walks down from
 * [rootId] — the seed's descendant closure the thread screen falls back to in
 * degraded mode (true root unreachable, screen re-rooted onto the seed).
 * [rootId] itself is not a member; the caller drops it from the render set
 * before filtering.
 *
 * Split out of [ThreadViewModel.rebuildTree] as a pure function so it is
 * unit-testable without a relay stack: the defect it pins — a root-scoped
 * result set re-rooted onto the seed, rendering the seed's ancestors as its
 * descendants — is a property of this walk, not of the view-model around it.
 *
 * Parent links come from `Nip10.getReplyTarget`, the same accessor
 * `rebuildTree` groups by. An event with no parent link (a malformed comment
 * carrying `E` without `e`) has no verifiable position in the tree and stays
 * out; that is the degraded mode's contract, not a regression of the
 * re-parenting the normal path still does. The walk runs over whatever is
 * held at call time, so the caller re-runs it on every rebuild and late
 * arrivals whose parent lands later join then.
 */
internal fun seedDescendantClosure(rootId: String, events: List<NostrEvent>): Set<String> {
    val childrenByParent = mutableMapOf<String, MutableList<NostrEvent>>()
    for (event in events) {
        Nip10.getReplyTarget(event)?.let { parentId ->
            childrenByParent.getOrPut(parentId) { mutableListOf() }.add(event)
        }
    }
    val closure = mutableSetOf<String>()
    val queue = ArrayDeque<String>()
    queue.add(rootId)
    while (queue.isNotEmpty()) {
        for (child in childrenByParent[queue.removeFirst()].orEmpty()) {
            if (closure.add(child.id)) queue.add(child.id)
        }
    }
    return closure
}
