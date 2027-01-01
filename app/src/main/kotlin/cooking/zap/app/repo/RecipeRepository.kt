package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.HiddenRecipes
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeFormats
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.nostr.dedupeAcrossFormats
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SubscriptionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/**
 * Reads zap.cooking recipes (NIP-23 `kind 30023` tagged `#t zapcooking` /
 * legacy `nostrcooking`) from a **widened read union** ([readRelays]): the
 * `articles` aggregators ([RelayConfig.ARTICLES_RELAYS]) ∪ indexer/discovery
 * relays ([RelayConfig.DEFAULT_INDEXER_RELAYS]) ∪ the [RelayConfig.DEFAULTS]
 * read relays ∪ the signed-in user's own kind-10002 read relays. Coverage is
 * uneven across any single relay (a Step-0 live probe found `nostr.wine`
 * returned 0 for `#t zapcooking` while primal/nos.lol/eden carried the same
 * recipes), so every read fans the SAME registry filter to the whole union and
 * the results are de-duplicated by addressable coordinate. The union is
 * de-duped (trailing-slash normalized) so no relay is queried twice.
 *
 * Unlike [cooking.zap.app.viewmodel.HashtagFeedViewModel] — which keeps its
 * note list in the ViewModel — this repository OWNS the recipe flow. Both
 * the 1.5 home feed and the 1.3 recipe-detail screen read recipes, and both
 * need the same `kind:author:dTag` newest-wins dedup; owning the flow here
 * keeps that merge logic in one place instead of duplicating it per consumer.
 *
 * Premium recipes (`kind 35000`) are intentionally NOT handled — that is
 * Phase 3 (membership), and the kind is squatted, so the feed filter stays
 * `kinds:[30023]` only (build doc §1, §Phase 3).
 *
 * The subscription lifecycle is load-then-close: fan out a REQ, collect
 * until EOSE (or timeout), then close on ALL relays in a `finally` — no
 * persistent live tail is held.
 */
/**
 * Grace window kept open after an author or single-recipe query reaches EOSE
 * (or times out) — lets a slow aggregator's recent recipes still land before the
 * collector is cancelled. Collection-window only; does NOT affect paging or
 * exhaustion.
 */
private const val EOSE_GRACE_MS = 2_000L

/** Once a single recipe came in, how long the other relays get to send a newer version of it. */
private const val NEWER_VERSION_MS = 2_000L

/** What the Recipes grid reads from [RecipeRepository]. Tests stand in for it. */
interface RecipeFeedSource {
    val recipes: StateFlow<List<RecipeParser.Recipe>>
    val isLoading: StateFlow<Boolean>
    val isLoadingMore: StateFlow<Boolean>
    val isRefreshing: StateFlow<Boolean>
    val exhausted: StateFlow<Boolean>
    val lastPage: StateFlow<FinishedPage>

    /**
     * The newest page is in, and the gap between it and older recipes is being
     * fetched. What it finds is added in one go at the end.
     */
    val isFilling: StateFlow<Boolean>

    /** How many fills have added recipes. Goes up once those are in [recipes]. */
    val fills: StateFlow<Int>

    fun loadFeed(limit: Int = 100)
    fun refresh(limit: Int = 100)
    fun loadMore(pageSize: Int = 100)
}

/** What a tag page reads from [RecipeRepository]. Tests stand in for it. */
interface RecipeTagFeedSource {
    val tagRecipes: StateFlow<List<RecipeParser.Recipe>>
    val isTagLoading: StateFlow<Boolean>
    val isTagLoadingMore: StateFlow<Boolean>
    val isTagRefreshing: StateFlow<Boolean>
    val tagExhausted: StateFlow<Boolean>

    fun loadTagFeed(tag: String, limit: Int = 100)
    fun refreshTagFeed(limit: Int = 100)
    fun loadMoreTagFeed(pageSize: Int = 50)
}

/** How a page ended. */
enum class PageEnd {
    /** Older events came back. They may all be recipes we had. */
    MOVED,
    /** The relays that answered have nothing older. */
    NOTHING_OLDER,
    /** No relay answered. */
    FAILED,
}

/**
 * The last load-more page to finish, whether or not every relay answered.
 * [number] goes up by one each time, so two pages with the same outcome differ.
 */
data class FinishedPage(val number: Int = 0, val end: PageEnd = PageEnd.MOVED)

class RecipeRepository internal constructor(
    private val relayPool: RelayPool,
    private val eventRepo: EventRepository,
    private val subManager: SubscriptionManager,
    private val scope: CoroutineScope,
    private val processingContext: CoroutineContext = Dispatchers.Default,
    /** Resolves the signed-in user's kind-10002 READ relays for the read union. */
    private val userReadRelaysProvider: () -> List<String> = { emptyList() },
    private val store: RecipeFeedStore = PhoneRecipeFeedStore(eventRepo, null),
    private val timeouts: FeedTimeouts = FeedTimeouts(),
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    private val isGenuine: (NostrEvent) -> Boolean = NostrEvent::verifySignature,
) : RecipeFeedSource, RecipeTagFeedSource {
    internal data class FeedTimeouts(
        /** How long a page waits for relays that haven't answered. */
        val newestMs: Long = 10_000,
        val olderMs: Long = 8_000,
        /** How long one fill may start new pages for. Whatever is left carries on next time. */
        val fillMs: Long = 20_000,
    )

    /** Newest event per addressable coordinate ("kind:author:dTag"). */
    private val byCoordinate = LinkedHashMap<String, NostrEvent>()

    /**
     * Serializes ALL [byCoordinate] reads/writes. `loadFeed` and `loadMore`
     * each run a collector on the [processingContext] thread pool, and the
     * pagination cursor reads the same map — without this lock those could
     * race / throw ConcurrentModificationException.
     */
    private val coordMutex = Mutex()

    private val _recipes = MutableStateFlow<List<RecipeParser.Recipe>>(emptyList())
    /** The deduped, `publishedAt`-desc recipe feed. Single source of truth. */
    override val recipes: StateFlow<List<RecipeParser.Recipe>> = _recipes.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    override val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isLoadingMore = MutableStateFlow(false)
    /** A follow-up (older) page is in flight. */
    override val isLoadingMore: StateFlow<Boolean> = _isLoadingMore.asStateFlow()

    private val _exhausted = MutableStateFlow(false)
    /** True once a full-EOSE page returned nothing older — stop paging. */
    override val exhausted: StateFlow<Boolean> = _exhausted.asStateFlow()

    private val _lastPage = MutableStateFlow(FinishedPage())
    /**
     * Unlike [exhausted], this also reports a page some relays never answered.
     * A page cancelled by a refresh isn't reported.
     */
    override val lastPage: StateFlow<FinishedPage> = _lastPage.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    /** A pull-to-refresh (newest-window re-pull) is in flight. */
    override val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _isFilling = MutableStateFlow(false)
    override val isFilling: StateFlow<Boolean> = _isFilling.asStateFlow()

    private val _fills = MutableStateFlow(0)
    override val fills: StateFlow<Int> = _fills.asStateFlow()

    /**
     * What has been fetched. Opening a recipe, or painting stored ones, doesn't change
     * it. Null until the saved coverage has been read. Guarded by [coordMutex], like
     * the two below.
     */
    private var covered: RecipeFeedCoverage? = null
    /** A fill goes down to here: the oldest recipe stored at launch. */
    private var fillFloor: Long? = null
    /** Recipes a fill has found and not added yet. */
    private val found = ArrayList<NostrEvent>()
    /** A page couldn't be stored (a full disk), so [covered] mustn't be saved any more. */
    @Volatile private var storeFailed = false
    /** The newest page has come back since launch. */
    @Volatile private var newestLoaded = false
    /** The most relays that answered one page since launch. Guarded by [coordMutex]. */
    private var mostAnswered = 0

    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var refreshJob: Job? = null

    /**
     * The **self** authored session — the signed-in user's OWN published recipes
     * ("My Recipes" sub-tab + the recipe picker sheet). Backed by an
     * [AuthoredSession] so it can never be clobbered by a query for a different
     * author; see [profileAuthored].
     */
    private val selfAuthored = AuthoredSession("recipe-authored")
    val authoredRecipes: StateFlow<List<RecipeParser.Recipe>> = selfAuthored.recipes
    val isAuthoredLoading: StateFlow<Boolean> = selfAuthored.isLoading

    /**
     * The **profile** authored session — the recipes of whichever OTHER user's
     * profile is currently open. A second, fully independent [AuthoredSession]
     * instance: browsing strangers' profiles must not disturb [selfAuthored],
     * whose consumers cache "already loaded for this pubkey" and would otherwise
     * be left painting someone else's recipes.
     */
    private val profileAuthored = AuthoredSession("recipe-profile-authored")
    val profileAuthoredRecipes: StateFlow<List<RecipeParser.Recipe>> = profileAuthored.recipes
    val isProfileAuthoredLoading: StateFlow<Boolean> = profileAuthored.isLoading

    /** Independent state for the shared recipe-by-tag feed surface. */
    private val tagByCoordinate = LinkedHashMap<String, NostrEvent>()
    private val tagCoordMutex = Mutex()
    private val _tagRecipes = MutableStateFlow<List<RecipeParser.Recipe>>(emptyList())
    override val tagRecipes: StateFlow<List<RecipeParser.Recipe>> = _tagRecipes.asStateFlow()
    private val _isTagLoading = MutableStateFlow(false)
    override val isTagLoading: StateFlow<Boolean> = _isTagLoading.asStateFlow()
    private val _isTagLoadingMore = MutableStateFlow(false)
    override val isTagLoadingMore: StateFlow<Boolean> = _isTagLoadingMore.asStateFlow()
    private val _isTagRefreshing = MutableStateFlow(false)
    override val isTagRefreshing: StateFlow<Boolean> = _isTagRefreshing.asStateFlow()
    private val _tagExhausted = MutableStateFlow(false)
    override val tagExhausted: StateFlow<Boolean> = _tagExhausted.asStateFlow()
    @Volatile
    private var tagEpoch = 0L
    private var activeTag: String? = null
    /** How far down pages went whose recipes were all left out. The next page starts there. */
    private var tagReached: Long? = null
    private var tagLoadJob: Job? = null
    private var tagLoadMoreJob: Job? = null
    private var tagRefreshJob: Job? = null
    /**
     * Bumped on every reload/refresh. A [loadMore] started under a previous
     * epoch must NOT flip [exhausted] after a refresh has reset it. `@Volatile`
     * so the guard read on a [processingContext] thread sees main-thread writes.
     */
    @Volatile
    private var epoch = 0L
    /**
     * Subscription-id sequence. `AtomicInteger` because ids are minted from
     * multiple dispatchers — [collectRecipePage] runs on [processingContext]
     * while [loadFeed]/[loadMore] mint from the main thread — and a plain `++`
     * across threads is a data race that can yield duplicate (mis-routed) ids.
     */
    private val subCounter = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Single-flight guard for [preloadCatalog]: the background deep fill runs at
     * most once per process (recipe search triggers it). `AtomicBoolean` so the
     * check-and-flip is atomic — two concurrent callers can't both observe
     * `false` and each launch a job.
     */
    private val catalogPreloaded = java.util.concurrent.atomic.AtomicBoolean(false)
    private var preloadJob: Job? = null

    /**
     * The widened recipe read union (coverage). Recipes are discovered by
     * hashtag — not author write relays; the web does the same — so we fan the
     * SAME registry feedFilter to a UNION of:
     *   - [RelayConfig.ARTICLES_RELAYS] — the curated article aggregators
     *   - [RelayConfig.DEFAULT_INDEXER_RELAYS] — broad discovery/indexer relays
     *   - [RelayConfig.DEFAULTS] read relays — where recipes commonly land
     *   - the signed-in user's own kind-10002 READ relays
     * De-duplicated (trailing slash normalized) so no relay is queried twice.
     * Only WHERE we read widens — paging, dedup, and display are unchanged.
     */
    internal fun readRelays(): List<String> {
        val union = LinkedHashSet<String>()
        fun add(url: String) { union.add(url.trim().trimEnd('/')) }
        RelayConfig.ARTICLES_RELAYS.forEach(::add)
        RelayConfig.DEFAULT_INDEXER_RELAYS.forEach(::add)
        RelayConfig.DEFAULTS.filter { it.read }.forEach { add(it.url) }
        userReadRelaysProvider().forEach(::add)
        return union.toList()
    }

    /**
     * The newest page, then a fill if it doesn't reach what we already have. Used by
     * [loadFeed] and [refresh].
     */
    private fun launchNewestWindowQuery(limit: Int, loadingFlag: MutableStateFlow<Boolean>): Job {
        loadingFlag.value = true
        return scope.launch(processingContext) {
            var gap = false
            try {
                val end = fetchPage("recipe-feed", until = null, limit, timeouts.newestMs).end
                gap = end == PageEnd.MOVED && !finishIfComplete()
                // Before the loading flag drops, so nothing starts a page in between.
                if (gap) _isFilling.value = true
            } finally {
                loadingFlag.value = false
            }
            if (gap) fill(limit)
        }
    }

    private suspend fun finishIfComplete(): Boolean = coordMutex.withLock {
        val covered = covered ?: return@withLock false
        covered.isComplete(fillFloor).also { if (it) save(covered.completed(now())) }
    }

    private fun save(coverage: RecipeFeedCoverage) {
        if (coverage == covered) return
        covered = coverage
        if (!storeFailed) store.coverage = coverage
    }

    /**
     * Fetch what is missing between the newest page and the oldest stored recipe,
     * newest first. A gap left by an earlier fill is still in [covered], so it is
     * filled too.
     */
    private suspend fun fill(limit: Int) {
        try {
            val started = TimeSource.Monotonic.markNow()
            var pages = 0
            var end = PageEnd.MOVED
            while (end == PageEnd.MOVED && !finishIfComplete() &&
                pages < FILL_PAGE_LIMIT && started.elapsedNow().inWholeMilliseconds < timeouts.fillMs
            ) {
                end = fetchPage("recipe-fill", pageCursor(), limit, timeouts.olderMs, filling = true).end
                pages++
            }
            coordMutex.withLock {
                if (end == PageEnd.NOTHING_OLDER) covered?.let { save(it.completed(now())) }
                if (found.isNotEmpty()) {
                    takeFound()
                    emitRecipes()
                    _fills.value++
                }
            }
        } finally {
            _isFilling.value = false
        }
    }

    private fun takeFound() {
        found.forEach(::acceptEvent)
        found.clear()
    }

    /**
     * Where the next page starts: the bottom of what has been fetched without a gap.
     * Not the oldest recipe held, which may be one opened from a link. That is only
     * used when no page has ever come back.
     */
    private suspend fun pageCursor(): Long? = coordMutex.withLock {
        restoredCoverage().reached ?: byCoordinate.values.minOfOrNull { it.created_at }
    }

    /** [covered], read from the phone the first time. Call with [coordMutex] held. */
    private fun restoredCoverage(stored: List<NostrEvent>? = null): RecipeFeedCoverage =
        covered ?: run {
            val oldest = (stored ?: cachedFeedEvents(CACHE_LIMIT)).minOfOrNull { it.created_at }
            fillFloor = oldest?.let { maxOf(it, store.prunedBefore) }
            store.coverage.atLaunch(fillFloor, now()).also { covered = it }
        }

    /** What one relay sent for a page, by id. */
    private class Sent {
        /** Checked ones, without any newer than was asked for. */
        val genuine = HashSet<String>()
        /** The date of the oldest of those. */
        var oldest: Long? = null
        /** Failed the check. Each still fills a place in the relay's page. */
        val bad = HashSet<String>()
        /**
         * A few bad copies can happen. A relay that sends mostly those says nothing about the page.
         * One alone doesn't count against it: below its last recipe, nothing genuine comes with it.
         */
        val isUsable get() = bad.size <= maxOf(genuine.size, 1)

        fun isFull(limit: Int) = isUsable && (genuine + bad).size >= limit
    }

    /** How [fetchPage] ended, and whether every relay said it had sent everything. */
    private class Page(val end: PageEnd, val everyRelayAnswered: Boolean)

    /**
     * Fetch one page over the [readRelays] union, store it, and note how far down it
     * reached. Recipes go into [recipes] as they arrive or, with [filling], wait in
     * [found].
     *
     * Reads each relay's own answer rather than [RelayPool.relayEvents], which leaves
     * out events already seen anywhere in the app and can drop some in a burst. A
     * recipe left out here would never be fetched again.
     *
     * Those answers come unchecked, so each event is checked here. Call this on
     * [processingContext]: a fill can check hundreds.
     */
    private suspend fun fetchPage(
        subIdPrefix: String,
        until: Long?,
        limit: Int,
        timeoutMs: Long,
        filling: Boolean = false,
    ): Page {
        val subId = "$subIdPrefix-${subCounter.getAndIncrement()}"
        // Checked ones only.
        val events = LinkedHashMap<String, NostrEvent>()
        val recipes = ArrayList<NostrEvent>()
        val finished = HashSet<String>()
        val answered = HashSet<String>()
        val sent = HashMap<String, Sent>()
        val filters = RecipeFormats.active.map { it.feedFilter(limit, until) }
        val union = readRelays()
        val answers = relayPool.watchSubscription(subId)
        var asked = 0
        var changed = false

        suspend fun take(answer: RelayPool.RelayAnswer) {
            val event = answer.event
            val relay = sent.getOrPut(answer.relayUrl) { Sent() }
            if (event == null) {
                finished += answer.relayUrl
                if (!answer.refused && relay.isUsable) answered += answer.relayUrl
                return
            }
            // A copy that fails the check doesn't stand for its id, so another copy still can,
            // and its date says nothing. It only fills a place in its relay's page.
            val known = events[event.id]
            val checked = known ?: event.takeIf(isGenuine)
            if (checked == null) {
                relay.bad += event.id
                return
            }
            if (until == null || checked.created_at <= until) {
                relay.genuine += checked.id
                relay.oldest = minOf(relay.oldest ?: checked.created_at, checked.created_at)
            }
            if (known != null) return
            events[event.id] = event
            if (RecipeFormats.forEvent(event) == null) return
            // This listener gets events before the pool drops blocked accounts. Theirs are left
            // out only after being counted above, or a full page would look short.
            if (MuteRepository.isAppBlocked(event)) return
            recipes += event
            eventRepo.cacheEvent(event)
            eventRepo.requestProfileIfMissing(event.pubkey)
            if (!filling) coordMutex.withLock { if (acceptEvent(event)) changed = true }
        }

        suspend fun emitIfChanged() {
            if (changed) coordMutex.withLock { emitRecipes() }
            changed = false
        }

        try {
            for (url in union) if (relayPool.askRelay(url, subId, filters)) asked++
            withTimeoutOrNull(timeoutMs) {
                while (finished.size < asked) {
                    // Emit once per burst: each emit parses and sorts the whole list.
                    take(answers.tryReceive().getOrNull() ?: run { emitIfChanged(); answers.receive() })
                }
            }
            while (true) take(answers.tryReceive().getOrNull() ?: break)
        } finally {
            relayPool.unwatchSubscription(subId)
            subManager.closeSubscription(subId)
        }

        if (filling) coordMutex.withLock { found += recipes }
        // Stored before it counts as fetched, or closing the app in between would lose
        // these recipes for good.
        runCatching { store.store(recipes) }.onFailure { storeFailed = true }
        // Some relays ignore `until` and send their newest again. Those say nothing about this page.
        val dates = events.values.map { it.created_at }.filter { until == null || it <= until }
        val fullTo = sent.values.filter { it.isFull(limit) }.mapNotNull { it.oldest }.maxOrNull()
        val reach = pageReach(dates, until, limit, fullTo)
        coordMutex.withLock {
            if (!filling) {
                // All of them again: running out of time can interrupt one being added.
                if (recipes.count(::acceptEvent) > 0 || found.isNotEmpty()) changed = true
                takeFound()
            }
            val covered = restoredCoverage()
            if (reach != null) {
                // A recipe dated in the future would make later ones look fetched already.
                val newest = events.values.map { it.created_at }.filter { it <= now() }.maxOrNull() ?: reach
                // A short page reaches down to its last recipe. If the relay with most of
                // them was silent, that jumps over them. One that is always silent doesn't
                // count: other pages come back without it.
                val expected = if (until == null || mostAnswered == 0) union.size else mostAnswered
                val doubtful = dates.size < limit && answered.size < expected
                val reached = covered.plus(top = until ?: newest, bottom = reach)
                save(if (doubtful) reached.doubted(now()) else reached)
                if (until == null) newestLoaded = true
            }
            mostAnswered = maxOf(mostAnswered, answered.size)
        }
        emitIfChanged()
        val end = when {
            reach != null -> PageEnd.MOVED
            answered.isEmpty() && events.isEmpty() -> PageEnd.FAILED
            else -> PageEnd.NOTHING_OLDER
        }
        return Page(end, everyRelayAnswered = asked > 0 && answered.size >= asked)
    }

    /**
     * Fan the recipe feed filter to the widened read union ([readRelays]),
     * collect the newest window, dedup by coordinate, and publish to [recipes].
     * Cancels any in-flight load/refresh/page and resets pagination.
     */
    override fun loadFeed(limit: Int) {
        loadJob?.cancel()
        refreshJob?.cancel()
        // A fresh feed resets pagination state and invalidates any in-flight page.
        loadMoreJob?.cancel()
        epoch++
        _isLoadingMore.value = false
        _isRefreshing.value = false
        _exhausted.value = false
        // Cache-first paint: surface the full known recipe set so a slow first fetch
        // never leaves a short/partial list. The live query merges into the same
        // byCoordinate (newest-wins), so the grid converges to (cache ∪ live) and never
        // shrinks below the cached set, whichever arrives first.
        paintFeedFromCache()
        loadJob = launchNewestWindowQuery(limit, _isLoading)
    }

    /**
     * Pull-to-refresh: re-pull the newest window (no `until`) WITHOUT clearing
     * the grid. New recipes merge in via [byCoordinate] (newest-wins) and
     * surface at the top after the publishedAt sort. Bumps [epoch] so a stale
     * in-flight [loadMore] can't flip [exhausted] after the reset, and cancels
     * any in-flight page.
     */
    override fun refresh(limit: Int) {
        if (_isRefreshing.value) return
        // Supersede any in-flight initial load — both are newest-window queries;
        // running two concurrently would duplicate the fanout. Its finally sets
        // _isLoading=false on cancel.
        loadJob?.cancel()
        refreshJob?.cancel()
        loadMoreJob?.cancel()
        epoch++
        _isLoadingMore.value = false
        _exhausted.value = false
        refreshJob = launchNewestWindowQuery(limit, _isRefreshing)
    }

    /**
     * Fetch the next older page, from [pageCursor]. Single-flight, and waits for a
     * load, refresh or fill. A no-op once [exhausted].
     *
     * [exhausted] flips ONLY when every queried relay answered and none had anything
     * older. After a timeout a slow relay may still hold older recipes, so the next
     * scroll retries. A page of recipes we already had isn't the end either.
     */
    override fun loadMore(pageSize: Int) {
        if (_isLoading.value || _isRefreshing.value || _isFilling.value ||
            _isLoadingMore.value || _exhausted.value
        ) return
        _isLoadingMore.value = true
        // Snapshot the epoch: if a refresh bumps it mid-flight, this page must
        // not flip exhausted afterwards (its answers are stale).
        val startedEpoch = epoch
        loadMoreJob = scope.launch(processingContext) {
            try {
                val cursor = pageCursor() ?: return@launch
                val page = fetchPage("recipe-more", cursor, pageSize, timeouts.olderMs)
                // Before isLoadingMore drops, so whoever sees it drop can read this.
                if (epoch == startedEpoch) {
                    if (page.end == PageEnd.NOTHING_OLDER && page.everyRelayAnswered) _exhausted.value = true
                    _lastPage.value = FinishedPage(_lastPage.value.number + 1, page.end)
                }
            } finally {
                _isLoadingMore.value = false
            }
        }
    }

    /**
     * Resolve a single recipe by its addressable coordinate (the `naddr`
     * 1.3 navigates to). Cache-first; on a miss, REQ the `articles` union —
     * NOT [EventRepository.requestAddressableEvent], which routes to general
     * top relays where recipes may not live. Returns null if not found.
     */
    suspend fun requestRecipe(author: String, dTag: String): RecipeParser.Recipe? {
        if (HiddenRecipes.isHidden(30023, author, dTag)) return null
        if (RecipeFormats.active.any { isReported(it.kind, author, dTag) }) return null
        findRecipeEvent(author, dTag)?.let { cached ->
            return RecipeFormats.forEvent(cached)?.parse(cached)
        }
        val subId = "recipe-one-${subCounter.getAndIncrement()}"
        val matches = mutableListOf<NostrEvent>()
        // Must be a recipe in some active format AND address this coordinate.
        val isWanted = { event: NostrEvent ->
            event.pubkey == author && RecipeFormats.forEvent(event) != null && eventHasDTag(event, dTag)
        }
        // Listening before any relay is asked: relayEvents keeps nothing for a late listener.
        val collector = scope.launch(processingContext, CoroutineStart.UNDISPATCHED) {
            relayPool.relayEvents.collect { relayEvent ->
                if (relayEvent.subscriptionId != subId) return@collect
                val event = relayEvent.event
                if (!isWanted(event) || !isGenuine(event)) return@collect
                eventRepo.cacheEvent(event)
                matches.add(event)
            }
        }
        // One coordinate filter per active format (queries each format's kind).
        val filters = RecipeFormats.active.map { it.coordinateFilter(author, dTag) }
        val answers = relayPool.watchSubscription(subId)
        val asked = RelayConfig.ARTICLES_RELAYS.filter { relayPool.askRelay(it, subId, filters) }.toSet()
        try {
            subManager.awaitEachDone(answers, asked, timeoutMs = 8_000, settleMs = NEWER_VERSION_MS, isGenuine = isGenuine, wanted = isWanted)
            // The collector runs on its own: let it keep an event that came just before the end.
            delay(200)
        } finally {
            collector.cancel()
            relayPool.unwatchSubscription(subId)
            subManager.closeSubscription(subId)
        }
        // A slow relay may still answer now, so the collector must have stopped before this reads.
        collector.join()
        // Canonical-pick across formats (and across relay duplicates within one).
        val winner = dedupeAcrossFormats(matches) { RecipeFormats.rankOf(it) }.firstOrNull()
        return winner?.let { RecipeFormats.forEvent(it)?.parse(it) }
    }

    /**
     * Cache-first coordinate lookup for one concrete recipe kind.
     * Falls back to ObjectBox author+kind scan to recover cold-start events.
     * Only a genuine one counts.
     */
    suspend fun findRecipeEventByCoordinate(
        kind: Int, author: String, dTag: String,
    ): NostrEvent? = withContext(processingContext) {
        val normalizedAuthor = author.trim()
        val normalizedDTag = dTag.trim()
        if (normalizedAuthor.isBlank() || normalizedDTag.isBlank()) return@withContext null
        if (RecipeFormats.active.none { it.kind == kind }) return@withContext null
        if (HiddenRecipes.isHidden(kind, normalizedAuthor, normalizedDTag)) return@withContext null

        eventRepo.findAddressableEvent(kind, normalizedAuthor, normalizedDTag, isGenuine)?.let { cached ->
            if (RecipeFormats.forEvent(cached) != null &&
                eventRepo.deletedEventsRepo?.isEventDeleted(cached) != true
            ) {
                return@withContext cached
            }
        }
        val persistence = eventRepo.eventPersistence ?: return@withContext null
        val fromDb = persistence.getEventsByAuthorAndKind(normalizedAuthor, kind, limit = 200)
            .filter { eventHasDTag(it, normalizedDTag) }
            .withoutDeleted().withoutHidden()
        dedupeNewestPerCoordinate(fromDb).firstOrNull()
    }

    /** [event] is in a meal plan or a grocery list, so it has to be there offline too. */
    fun keepOnPhone(event: NostrEvent) {
        eventRepo.eventPersistence?.unsaved?.keep(event)
    }

    /**
     * Resolve one recipe event by exact coordinate (kind+author+d) from the same
     * widened recipe read union used by feed/tag queries.
     */
    suspend fun requestRecipeEventByCoordinate(
        kind: Int,
        author: String,
        dTag: String,
        /** Called when nothing was found and no relay answered, so the recipe may still exist. */
        onNoAnswer: () -> Unit = {},
    ): NostrEvent? {
        val normalizedAuthor = author.trim()
        val normalizedDTag = dTag.trim()
        if (normalizedAuthor.isBlank() || normalizedDTag.isBlank()) return null
        if (RecipeFormats.active.none { it.kind == kind }) return null
        if (HiddenRecipes.isHidden(kind, normalizedAuthor, normalizedDTag)) return null
        if (isReported(kind, normalizedAuthor, normalizedDTag)) return null

        val cached = findRecipeEventByCoordinate(kind, normalizedAuthor, normalizedDTag)
        if (cached != null) return cached

        val subId = "recipe-coordinate-${subCounter.getAndIncrement()}"
        val matches = mutableListOf<NostrEvent>()
        val isWanted = { event: NostrEvent ->
            event.kind == kind && event.pubkey == normalizedAuthor &&
                eventHasDTag(event, normalizedDTag) && RecipeFormats.forEvent(event) != null
        }
        // Listening before any relay is asked: relayEvents keeps nothing for a late listener.
        val collector = scope.launch(processingContext, CoroutineStart.UNDISPATCHED) {
            relayPool.relayEvents.collect { relayEvent ->
                if (relayEvent.subscriptionId != subId) return@collect
                val event = relayEvent.event
                if (!isWanted(event) || !isGenuine(event)) return@collect
                eventRepo.cacheEvent(event)
                eventRepo.requestProfileIfMissing(event.pubkey)
                matches.add(event)
            }
        }

        val filter = cooking.zap.app.nostr.Filter(
            kinds = listOf(kind),
            authors = listOf(normalizedAuthor),
            dTags = listOf(normalizedDTag),
            limit = 1,
        )
        val answer = subManager.watchAnswer(scope, subId)
        var answered = false
        val answers = relayPool.watchSubscription(subId)
        val asked = readRelays().filter { relayPool.askRelay(it, subId, listOf(filter)) }.toSet()
        try {
            if (asked.isNotEmpty()) {
                val found = subManager.awaitEachDone(
                    answers, asked, timeoutMs = 8_000, settleMs = NEWER_VERSION_MS, isGenuine = isGenuine, wanted = isWanted,
                )
                // Once it came, the others have had their time to send a newer version. The collector
                // runs on its own: let it keep an event that came just before the end.
                delay(if (found) 200 else EOSE_GRACE_MS)
            }
        } finally {
            collector.cancel()
            relayPool.unwatchSubscription(subId)
            answered = answer.isCompleted
            answer.cancel()
            subManager.closeSubscription(subId)
        }
        // A silent relay may still answer now, so the collector must have stopped before this reads.
        collector.join()

        if (matches.isEmpty() && !answered) onNoAnswer()
        return dedupeNewestPerCoordinate(matches).firstOrNull()
    }

    /**
     * The raw recipe event for a coordinate, from cache only, dispatched across
     * **all active formats** (the detail screen's engagement bar needs the raw
     * event; a future second-format recipe must resolve here too, not just in
     * the feed). Canonical-pick when the coordinate exists in more than one
     * format. Identical to a single NIP-23 cache lookup while one format is active.
     * Only a genuine one counts.
     */
    suspend fun findRecipeEvent(author: String, dTag: String): NostrEvent? = withContext(processingContext) {
        if (HiddenRecipes.isHidden(30023, author, dTag)) return@withContext null
        val cached = RecipeFormats.active.mapNotNull { eventRepo.findAddressableEvent(it.kind, author, dTag, isGenuine) }
        dedupeAcrossFormats(cached) { RecipeFormats.rankOf(it) }.firstOrNull()
    }

    /**
     * Search the **FULL persisted recipe catalog** (ObjectBox), not just the
     * grid window. Reads every persisted event of each active format's kind
     * (`kind` is `@Index` — cheap, bounded by [limit]), collapses to one event
     * per logical recipe (coordinate newest-wins → cross-format canonical pick,
     * the same two-stage dedup as the live feed), parses via the format
     * registry, and keeps those whose title or summary contains [query]
     * (case-insensitive). Format-agnostic: no hardcoded kind. Newest first.
     *
     * Returns empty when persistence is unavailable or the query is blank.
     */
    suspend fun searchCachedRecipes(
        query: String,
        limit: Int = 2_000,
    ): List<RecipeParser.Recipe> = withContext(processingContext) {
        val needle = query.trim()
        if (needle.isEmpty()) return@withContext emptyList()
        val persistence = eventRepo.eventPersistence ?: return@withContext emptyList()
        val events = RecipeFormats.active
            .flatMap { persistence.getEventsByKind(it.kind, limit) }
            .withoutDeleted().withoutHidden()
        dedupeAcrossFormats(events) { RecipeFormats.rankOf(it) }
            .mapNotNull { RecipeFormats.forEvent(it)?.parse(it) }
            .filter { recipe ->
                recipe.title?.contains(needle, ignoreCase = true) == true ||
                    recipe.summary?.contains(needle, ignoreCase = true) == true
            }
            .sortedByDescending { it.publishedAt }
    }

    /**
     * Background **deep fill** for recipe search: page the recipe feed all the
     * way back so old recipes (the "Mai Tai" case) land in ObjectBox and become
     * findable by [searchCachedRecipes]. Runs at most ONCE per process
     * (single-flight via [catalogPreloaded]) and is bounded — it stops when there is
     * nothing older, after two consecutive pages that got nowhere (slow-relay stall),
     * or at [maxPages] — so it can never run unbounded. The feed [recipes] flow also
     * fills in as pages land.
     */
    fun preloadCatalog(maxPages: Int = 40, perPage: Int = 100) {
        // Atomic check-and-flip: the first caller wins and launches; any
        // concurrent or later caller sees `true` and returns. Never reset, so
        // the deep fill runs exactly once per process.
        if (!catalogPreloaded.compareAndSet(false, true)) return
        preloadJob = scope.launch(processingContext) {
            var stalled = 0
            var pages = 0
            while (pages < maxPages && stalled < 2) {
                // Both go down from the same place, and what a fill finds belongs
                // further up the feed.
                isLoading.first { !it }
                isRefreshing.first { !it }
                isFilling.first { !it }
                // The newest page first, unless the Recipes tab has loaded it since launch.
                val cursor = if (newestLoaded) pageCursor() else null
                val page = fetchPage("recipe-preload", cursor, perPage, timeouts.olderMs)
                pages++
                if (page.end == PageEnd.NOTHING_OLDER && page.everyRelayAnswered) break
                if (page.end == PageEnd.MOVED) stalled = 0 else stalled++
            }
        }
    }

    /**
     * One **author-scoped recipe query and its results**, owned end-to-end: its
     * own coordinate map, mutex, flows, in-flight job, and "which author am I
     * showing" marker. Two instances exist ([selfAuthored], [profileAuthored])
     * so the signed-in user's My Recipes grid and an open stranger's profile can
     * be loaded concurrently without either clearing the other.
     *
     * [subIdPrefix] only distinguishes the two in relay logs — the numeric
     * suffix comes from the shared atomic [subCounter], so ids are unique across
     * sessions either way.
     */
    private inner class AuthoredSession(private val subIdPrefix: String) {
        private val byCoordinate = LinkedHashMap<String, NostrEvent>()
        private val coordMutex = Mutex()
        private val _recipes = MutableStateFlow<List<RecipeParser.Recipe>>(emptyList())
        val recipes: StateFlow<List<RecipeParser.Recipe>> = _recipes.asStateFlow()
        private val _isLoading = MutableStateFlow(false)
        val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()
        private var author: String? = null
        private var loadJob: Job? = null

        /**
         * Fan the format-agnostic [RecipeFormat.authorFeedFilter] for [pubkey]
         * over the SAME widened read union ([readRelays]) as the main feed, paint
         * cache-first from ObjectBox, then fill with an EOSE-grace window,
         * deduping by coordinate (newest-wins → cross-format canonical pick).
         *
         * **Not** the kind-30004 `zapcooking-my-recipes` pack — that list is an
         * export/share artifact, never the source of truth for display.
         *
         * Switching authors clears the prior author's grid; a reload for the same
         * author keeps it painted while the fresh window merges in.
         */
        fun load(pubkey: String, limit: Int) {
            val target = pubkey.trim()
            loadJob?.cancel()
            if (target.isBlank()) {
                reset()
                return
            }
            if (author != target) {
                byCoordinate.clear()
                _recipes.value = emptyList()
            }
            author = target
            _isLoading.value = true

            loadJob = scope.launch(processingContext) {
                // Cache-first paint: persisted recipes show instantly, before the
                // relay round-trip.
                val cached = cachedAuthoredEvents(target)
                if (cached.isNotEmpty() && author == target) {
                    coordMutex.withLock {
                        cached.forEach { accept(target, it) }
                        emit()
                    }
                }

                val subId = "$subIdPrefix-${subCounter.getAndIncrement()}"
                val seenIds = mutableSetOf<String>()
                val collector = launch {
                    relayPool.relayEvents.collect { relayEvent ->
                        if (relayEvent.subscriptionId != subId) return@collect
                        val event = relayEvent.event
                        if (event.id in seenIds) return@collect
                        if (event.pubkey != target) return@collect
                        if (RecipeFormats.forEvent(event) == null || !isGenuine(event)) return@collect
                        seenIds.add(event.id)
                        eventRepo.cacheEvent(event)
                        eventRepo.requestProfileIfMissing(event.pubkey)
                        coordMutex.withLock {
                            if (accept(target, event)) emit()
                        }
                    }
                }
                // One author-scoped filter per active format (NIP-23 only today),
                // fanned to the SAME widened union as the main feed.
                val filters = RecipeFormats.active.map { it.authorFeedFilter(target, limit) }
                val req = ClientMessage.req(subId, filters)
                var sent = 0
                for (url in readRelays()) {
                    if (relayPool.sendToRelayOrEphemeral(url, req)) sent++
                }
                try {
                    if (sent > 0) {
                        subManager.awaitEoseCount(subId, expectedCount = sent, timeoutMs = 8_000)
                        delay(EOSE_GRACE_MS)
                    }
                } finally {
                    collector.cancel()
                    subManager.closeSubscription(subId)
                    _isLoading.value = false
                }
            }
        }

        /** Cancel any in-flight query and drop this session's results. */
        fun reset() {
            loadJob?.cancel()
            author = null
            byCoordinate.clear()
            _recipes.value = emptyList()
            _isLoading.value = false
        }

        /** Drop [coordinate] from this session's grid; see [removeRecipe]. */
        suspend fun remove(coordinate: String) = coordMutex.withLock {
            if (byCoordinate.remove(coordinate) != null) emit()
        }

        /** Merge [event] into [byCoordinate] (author-guarded); true iff it became the winner. */
        private fun accept(author: String, event: NostrEvent): Boolean {
            if (event.pubkey != author) return false
            val key = recipeCoordinate(event)
            if (isReported(key)) return false
            val current = byCoordinate[key]
            val winner = if (current == null) event else preferNewer(current, event)
            if (winner === current) return false
            byCoordinate[key] = winner
            return true
        }

        private fun emit() {
            _recipes.value = dedupeAcrossFormats(byCoordinate.values) { RecipeFormats.rankOf(it) }
                .mapNotNull { RecipeFormats.forEvent(it)?.parse(it) }
                .sortedByDescending { it.publishedAt }
        }
    }

    /**
     * Load the recipes **authored by** [pubkey] — the signed-in user's OWN
     * published recipes (the "My Recipes" sub-tab), distinct from saved recipes.
     * Delegates to the [selfAuthored] session; see [AuthoredSession.load].
     *
     * For another user's profile use [loadProfileAuthoredRecipes] — routing a
     * stranger through here would clear the user's own grid.
     */
    fun loadAuthoredRecipes(pubkey: String, limit: Int = 200) =
        selfAuthored.load(pubkey, limit)

    /**
     * Load the recipes authored by [pubkey] for the **other-user profile**
     * screen's Recipes tab. Identical query to [loadAuthoredRecipes] but backed
     * by the independent [profileAuthored] session, so opening a stranger's
     * profile leaves My Recipes untouched.
     */
    fun loadProfileAuthoredRecipes(pubkey: String, limit: Int = 200) =
        profileAuthored.load(pubkey, limit)

    /**
     * Evict a deleted recipe from every in-memory grid this repo owns — the
     * main feed, the tag feed, and both [AuthoredSession]s — and re-emit each
     * one that actually held it.
     *
     * Called by [RecipePublisher.delete] after the author deletes their own
     * recipe. Nothing else would remove it: this repo has no deletion observer
     * (`EventRepository.removedEvents` has one consumer, `ThreadViewModel`),
     * and the blanked replacement cannot evict it either — every collector here
     * drops what [RecipeFormats.forEvent] can't parse, which a tombstone is by
     * design. Without this the member returns from the detail screen to a grid
     * still showing the recipe they just deleted.
     *
     * [coordinate] is `recipeCoordinate(event)` of the deleted recipe. Keyed on
     * the coordinate rather than the event id because that is what these maps
     * are keyed on, and because a replaceable event's identity *is* its address.
     *
     * Runs on [processingContext], like every other emit in this class: each of
     * the four re-emits re-parses and re-sorts a whole grid, which is not work
     * for the caller's thread — and the caller here is a `viewModelScope`
     * coroutine, i.e. the main thread.
     */
    suspend fun removeRecipe(coordinate: String) = withContext(processingContext) {
        coordMutex.withLock {
            if (byCoordinate.remove(coordinate) != null) emitRecipes()
        }
        tagCoordMutex.withLock {
            if (tagByCoordinate.remove(coordinate) != null) emitTagRecipes()
        }
        selfAuthored.remove(coordinate)
        profileAuthored.remove(coordinate)
    }

    /**
     * Drop events the author has already deleted.
     *
     * Every cache-first paint in this class reads ObjectBox directly, and
     * nothing on that path would otherwise suppress a deleted recipe:
     * `EventRepository.removeEvent` clears `eventCache` and the feed lists but
     * never the persisted row, and the blanked replacement cannot supersede the
     * recipe here either — [dedupeAcrossFormats] drops the tombstone, because
     * [RecipeFormats.rankOf] is null for anything that isn't a recipe, which a
     * tombstone is by design.
     *
     * Verified on device 2026-07-28: after deleting a recipe the relays held
     * only the tombstone and the local deletion record was written, yet the
     * Published grid still painted the recipe on the next cold start. This
     * filter is the missing half of that path.
     *
     * Applied to the raw rows, before any dedupe, so a deleted event can never
     * win a coordinate and mask a live one.
     * [DeletedEventsRepository.isEventDeleted] honours the deletion's
     * `created_at`, so a legitimate re-publish at the same coordinate — newer
     * than the deletion — is still admitted.
     */
    private fun List<NostrEvent>.withoutDeleted(): List<NostrEvent> {
        val deleted = eventRepo.deletedEventsRepo ?: return this
        return filter { !deleted.isEventDeleted(it) }
    }

    /** HiddenRecipes (exact coord + d-tag prefix) so search / tag / authored cache inherit the same hide as acceptEvent. */
    private fun List<NostrEvent>.withoutHidden(): List<NostrEvent> =
        filter { !HiddenRecipes.isHidden(recipeCoordinate(it)) }

    private suspend fun cachedAuthoredEvents(author: String, limit: Int = 2_000): List<NostrEvent> {
        val persistence = eventRepo.eventPersistence ?: return emptyList()
        val events = RecipeFormats.active.flatMap {
            persistence.getEventsByAuthorAndKind(author, it.kind, limit)
        }.withoutDeleted().withoutHidden()
        return dedupeAcrossFormats(events) { RecipeFormats.rankOf(it) }
            .filter { it.pubkey == author }
    }

    /**
     * Cache-first + union-backed category feed (e.g. "italian"), shared by
     * chips/search tag taps. Results are recipe cards only and dedup newest-wins
     * by replaceable coordinate, then canonicalized across formats.
     */
    override fun loadTagFeed(tag: String, limit: Int) {
        val normalizedTag = tag.trim().lowercase()
        if (normalizedTag.isBlank()) return

        tagLoadJob?.cancel()
        tagRefreshJob?.cancel()
        tagLoadMoreJob?.cancel()
        tagEpoch++
        activeTag = normalizedTag
        _isTagLoadingMore.value = false
        _isTagRefreshing.value = false
        _tagExhausted.value = false
        _isTagLoading.value = true
        tagReached = null
        tagByCoordinate.clear()
        _tagRecipes.value = emptyList()

        // Cache-first: ObjectBox by kind, then Kotlin tag match.
        scope.launch(processingContext) {
            val cached = cachedTagEvents(normalizedTag)
            if (cached.isNotEmpty() && activeTag == normalizedTag) {
                tagCoordMutex.withLock {
                    cached.forEach { acceptTagEvent(it) }
                    emitTagRecipes()
                }
            }
        }
        preloadCatalog()
        tagLoadJob = launchTagNewestWindowQuery(normalizedTag, limit, _isTagLoading)
    }

    /** Pull-to-refresh for the active tag feed. */
    override fun refreshTagFeed(limit: Int) {
        val tag = activeTag ?: return
        if (_isTagRefreshing.value) return
        tagLoadJob?.cancel()
        tagRefreshJob?.cancel()
        tagLoadMoreJob?.cancel()
        tagEpoch++
        _isTagLoadingMore.value = false
        _tagExhausted.value = false
        tagReached = null
        tagRefreshJob = launchTagNewestWindowQuery(tag, limit, _isTagRefreshing)
    }

    /** Backward pagination for the active tag feed. */
    override fun loadMoreTagFeed(pageSize: Int) {
        val tag = activeTag ?: return
        if (_isTagLoading.value || _isTagRefreshing.value || _isTagLoadingMore.value || _tagExhausted.value) return
        _isTagLoadingMore.value = true
        val startedEpoch = tagEpoch

        tagLoadMoreJob = scope.launch(processingContext) {
            val until = tagCoordMutex.withLock {
                listOfNotNull(tagByCoordinate.values.minOfOrNull { it.created_at }?.minus(1), tagReached).minOrNull()
            }
            if (until == null) {
                _isTagLoadingMore.value = false
                return@launch
            }

            try {
                val page = fetchTagPages("recipe-tag-more", tag, until, pageSize)
                // One that refused, or didn't finish in time, may have more: the next scroll asks again.
                if (tagEpoch == startedEpoch && page.everyRelayAnswered && page.added == 0 && page.reach == null) {
                    _tagExhausted.value = true
                }
            } finally {
                _isTagLoadingMore.value = false
            }
        }
    }

    /**
     * How many recipes a page added, how many of its recipes aren't left out, how far down it
     * went ([pageReach]), and whether every relay said it had sent everything.
     */
    private class TagPage(val added: Int, val shown: Int, val reach: Long?, val everyRelayAnswered: Boolean)

    /**
     * [fetchTagPage], and older pages while nothing comes of them. A whole page can be recipes that
     * are left out, by blocked accounts or reported here. That isn't the end, and with no new
     * recipe to show, nobody would scroll to ask for the next page.
     */
    private suspend fun fetchTagPages(subIdPrefix: String, tag: String, until: Long?, limit: Int): TagPage {
        val startedEpoch = tagEpoch
        var page = fetchTagPage(subIdPrefix, tag, until, limit)
        var pages = 1
        while (page.everyRelayAnswered) {
            // The newest page adds nothing when the phone had its recipes already.
            val isLeftOut = if (until == null) page.shown == 0 else page.added == 0
            val reach = page.reach?.takeIf { isLeftOut } ?: break
            tagCoordMutex.withLock { if (tagEpoch == startedEpoch) tagReached = reach }
            if (pages++ >= FILL_PAGE_LIMIT) break
            page = fetchTagPage(subIdPrefix, tag, reach, limit)
        }
        return page
    }

    /**
     * Fetch one page of [tag]'s recipes over the [readRelays] union into [tagRecipes].
     *
     * Reads each relay's own answer, like [fetchPage]. The fill before a search asks for the
     * same recipes at the same time, and [RelayPool.relayEvents] passes each one on only once,
     * to whichever asked first. Each answer is checked here.
     */
    private suspend fun fetchTagPage(subIdPrefix: String, tag: String, until: Long?, limit: Int): TagPage {
        val subId = "$subIdPrefix-${subCounter.getAndIncrement()}"
        val startedEpoch = tagEpoch
        val filters = RecipeFormats.active.map { it.tagFeedFilter(tag, limit, until) }
        val seen = HashSet<String>()
        /** Of every checked event that was asked for, also of those left out. */
        val dates = ArrayList<Long>()
        val finished = HashSet<String>()
        /** Relays that refused or sent a bad copy: they may have more. */
        val unsure = HashSet<String>()
        val recipes = ArrayList<NostrEvent>()
        val answers = relayPool.watchSubscription(subId)
        var asked = 0
        var added = 0
        var changed = false

        suspend fun take(answer: RelayPool.RelayAnswer) {
            val event = answer.event
            if (event == null) {
                finished += answer.relayUrl
                if (answer.refused) unsure += answer.relayUrl
                return
            }
            if (event.id in seen) return
            if (!isGenuine(event)) {
                unsure += answer.relayUrl
                return
            }
            seen += event.id
            if (until == null || event.created_at <= until) dates += event.created_at
            if (MuteRepository.isAppBlocked(event) || !eventMatchesCategoryTag(event, tag)) return
            if (RecipeFormats.forEvent(event) == null) return
            recipes += event
            eventRepo.cacheEvent(event)
            eventRepo.requestProfileIfMissing(event.pubkey)
            tagCoordMutex.withLock {
                // Another tag may have been opened.
                if (tagEpoch == startedEpoch && acceptTagEvent(event)) {
                    added++
                    changed = true
                }
            }
        }

        suspend fun emitIfChanged() {
            if (changed) tagCoordMutex.withLock { if (tagEpoch == startedEpoch) emitTagRecipes() }
            changed = false
        }

        try {
            for (url in readRelays()) if (relayPool.askRelay(url, subId, filters)) asked++
            withTimeoutOrNull(if (until == null) timeouts.newestMs else timeouts.olderMs) {
                while (finished.size < asked) {
                    // Emit once per burst: each emit parses and sorts the whole list.
                    take(answers.tryReceive().getOrNull() ?: run { emitIfChanged(); answers.receive() })
                }
            }
            while (true) take(answers.tryReceive().getOrNull() ?: break)
            tagCoordMutex.withLock {
                // All of them again: running out of time can interrupt one being added.
                val late = if (tagEpoch == startedEpoch) recipes.count(::acceptTagEvent) else 0
                added += late
                if (late > 0) changed = true
            }
            emitIfChanged()
        } finally {
            relayPool.unwatchSubscription(subId)
            subManager.closeSubscription(subId)
        }
        val shown = recipes.count { !isReported(recipeCoordinate(it)) }
        return TagPage(added, shown, pageReach(dates, until, limit), everyRelayAnswered = asked > 0 && finished.size >= asked && unsure.isEmpty())
    }

    /**
     * Search the persisted recipe catalog by one recipe category tag.
     * Cache-only and format-agnostic: no hardcoded kind.
     */
    suspend fun searchCachedRecipesByTag(
        tag: String,
        limit: Int = 2_000,
    ): List<RecipeParser.Recipe> = withContext(processingContext) {
        cachedTagEvents(tag, limit)
            .mapNotNull { RecipeFormats.forEvent(it)?.parse(it) }
            .sortedByDescending { it.publishedAt }
    }

    private fun launchTagNewestWindowQuery(
        tag: String,
        limit: Int,
        loadingFlag: MutableStateFlow<Boolean>,
    ): Job {
        loadingFlag.value = true
        return scope.launch(processingContext) {
            try {
                fetchTagPages("recipe-tag-feed", tag, until = null, limit)
            } finally {
                loadingFlag.value = false
            }
        }
    }

    private suspend fun cachedTagEvents(tag: String, limit: Int = 2_000): List<NostrEvent> {
        val normalizedTag = tag.trim().lowercase()
        if (normalizedTag.isBlank()) return emptyList()
        val persistence = eventRepo.eventPersistence ?: return emptyList()
        val events = RecipeFormats.active
            .flatMap { persistence.getEventsByKind(it.kind, limit) }
            .withoutDeleted().withoutHidden()
        return dedupeAcrossFormats(events) { RecipeFormats.rankOf(it) }
            .filter { eventMatchesCategoryTag(it, normalizedTag) }
    }

    private fun eventMatchesCategoryTag(event: NostrEvent, tag: String): Boolean {
        val normalizedTag = tag.trim().lowercase()
        if (normalizedTag.isBlank()) return false
        // Fast-path current NIP-23 recipes: derive category from tags only.
        if (event.kind == RecipeParser.RECIPE_KIND && matchesNip23CategoryTag(event, normalizedTag)) {
            return true
        }
        val recipe = RecipeFormats.forEvent(event)?.parse(event) ?: return false
        return recipe.categories.any { it.equals(normalizedTag, ignoreCase = true) }
    }

    private fun eventHasDTag(event: NostrEvent, dTag: String): Boolean {
        val needle = dTag.trim()
        return event.tags.any { it.size >= 2 && it[0] == "d" && it[1].trim() == needle }
    }

    private fun matchesNip23CategoryTag(event: NostrEvent, normalizedTag: String): Boolean {
        val hashtags = event.tags
            .asSequence()
            .filter { it.size >= 2 && it[0] == "t" }
            .map { it[1].trim().lowercase() }
            .toList()
        val root = hashtags.firstOrNull { it in RecipeParser.RECIPE_HASHTAGS } ?: return false
        val dTag = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)?.trim().orEmpty().lowercase()
        val slugTag = "$root-$dTag"
        val expected = "$root-$normalizedTag"
        return hashtags.any { it != root && it != slugTag && it == expected }
    }

    /** Ids and addresses of what was reported on this phone. It only ever grows. */
    val reportedHere: StateFlow<Set<String>>
        get() = eventRepo.deletedEventsRepo?.reported?.hidden ?: MutableStateFlow(emptySet())

    /** Reported on this phone, so a relay's copy doesn't bring it back. */
    private fun isReported(coordinate: String): Boolean =
        eventRepo.deletedEventsRepo?.reported?.isHidden(coordinate) == true

    private fun isReported(kind: Int, author: String, dTag: String): Boolean =
        isReported(DeletedEventsRepository.addressCoord(kind, author, dTag))

    private fun acceptTagEvent(event: NostrEvent): Boolean {
        val key = recipeCoordinate(event)
        if (isReported(key)) return false
        val current = tagByCoordinate[key]
        val winner = if (current == null) event else preferNewer(current, event)
        if (winner === current) return false
        tagByCoordinate[key] = winner
        return true
    }

    private fun emitTagRecipes() {
        _tagRecipes.value = dedupeAcrossFormats(tagByCoordinate.values) { RecipeFormats.rankOf(it) }
            .mapNotNull { RecipeFormats.forEvent(it)?.parse(it) }
            .sortedByDescending { it.publishedAt }
    }

    /** Drop the in-memory feed (e.g. on account switch). */
    fun clear() {
        loadJob?.cancel()
        loadMoreJob?.cancel()
        refreshJob?.cancel()
        preloadJob?.cancel()
        tagLoadJob?.cancel()
        tagLoadMoreJob?.cancel()
        tagRefreshJob?.cancel()
        epoch++
        tagEpoch++
        byCoordinate.clear()
        tagByCoordinate.clear()
        // Both authored sessions — an account switch invalidates the user's own
        // grid AND any profile grid left painted from the previous session.
        selfAuthored.reset()
        profileAuthored.reset()
        activeTag = null
        _recipes.value = emptyList()
        _tagRecipes.value = emptyList()
        _isLoading.value = false
        _isLoadingMore.value = false
        _isRefreshing.value = false
        _exhausted.value = false
        covered = null
        newestLoaded = false
        found.clear()
        _isTagLoading.value = false
        _isTagLoadingMore.value = false
        _isTagRefreshing.value = false
        _tagExhausted.value = false
    }

    /**
     * The cached recipe set for the MAIN feed: persisted events that pass
     * [RecipeFormats.forEvent] — the SAME predicate the live collector gates on
     * (kind + exact recipe hashtag via [RecipeParser.isRecipe]). Using forEvent
     * rather than a separate tag check keeps the cache scoping literally identical
     * to the live feed — no wider, no narrower. Read-only; [paintFeedFromCache]
     * merges these through the normal acceptEvent/emitRecipes path. Blocking
     * ObjectBox read — call off the main thread. Mirrors [cachedTagEvents].
     */
    private fun cachedFeedEvents(limit: Int): List<NostrEvent> =
        store.recipes(limit)
            .withoutDeleted().withoutHidden()
            .filter { RecipeFormats.forEvent(it) != null }

    /**
     * Cache-first paint for the main recipe feed (mirrors
     * [EventRepository.paintOnlyFoodFromCache]). On activation, merge the cached
     * recipe set into [byCoordinate] and emit it, so switching into Recipes shows
     * the full known set instead of a short/partial list while slow indexers are
     * still replying. The live newest-window query merges into the SAME
     * [byCoordinate] via the SAME acceptEvent/emitRecipes path (newest-wins per
     * coordinate), so — regardless of which arrives first — the grid converges to
     * (cache ∪ live) and never shrinks below the cached set. (The cache read is a
     * local store, so in practice it paints before the relay round-trip.)
     *
     * Epoch-guarded: [clear]/[loadFeed]/[refresh] bump [epoch], and this paint
     * re-checks it under [coordMutex] before EACH merge and again before the emit,
     * so a load/refresh/clear that supersedes this paint stops it mid-merge — a
     * stale paint can't resurrect a cleared feed or fight a newer load.
     */
    private fun paintFeedFromCache(cacheLimit: Int = CACHE_LIMIT) {
        val startedEpoch = epoch
        scope.launch(processingContext) {
            val cached = cachedFeedEvents(cacheLimit)
            coordMutex.withLock {
                restoredCoverage(cached)
                if (cached.isEmpty()) return@withLock
                var changed = false
                for (event in cached) {
                    if (epoch != startedEpoch) return@withLock  // superseded mid-merge → bail
                    if (acceptEvent(event)) changed = true
                }
                if (epoch != startedEpoch) return@withLock
                if (changed) emitRecipes()
            }
        }
    }

    /** Merge [event] into [byCoordinate]; return true iff it became the winner. */
    private fun acceptEvent(event: NostrEvent): Boolean {
        val key = recipeCoordinate(event)
        if (HiddenRecipes.isHidden(key) || isReported(key)) {
            // Drop permanently hidden coords (and any prior winner) so a
            // replaceable revision can't reappear after a hide-list update.
            return byCoordinate.remove(key) != null
        }
        val current = byCoordinate[key]
        val winner = if (current == null) event else preferNewer(current, event)
        if (winner === current) return false
        byCoordinate[key] = winner
        return true
    }

    private fun emitRecipes() {
        // Stage 1 (byCoordinate): newest-wins per "kind:author:dTag" — collapses
        // relay duplicates of the same replaceable event. Stage 2
        // (dedupeAcrossFormats): collapse the SAME logical recipe across formats
        // by RecipeKey(author, slug). With one format active, Stage 2 is a
        // pass-through, so the feed is byte-for-byte what it was.
        _recipes.value = dedupeAcrossFormats(byCoordinate.values) { RecipeFormats.rankOf(it) }
            .mapNotNull { RecipeFormats.forEvent(it)?.parse(it) }
            .sortedByDescending { it.publishedAt }
    }

    internal companion object {
        /** How many extra pages one load or refresh may fetch. Whatever is left carries on next time. */
        const val FILL_PAGE_LIMIT = 8

        private const val CACHE_LIMIT = 2_000
    }
}

// ---- Pure helpers (no Android deps — unit-tested directly) ----------

/**
 * How far down a page is complete, or null if nothing older came back.
 *
 * Each relay sends its own newest [limit], and they stop at different dates. Below the
 * [limit]-th newest of them all, one relay may have recipes it didn't send. [dates] are
 * of distinct events, counted before dropping articles that aren't recipes, as the
 * relays count them.
 *
 * [fullTo] is where a relay that sent a whole page stopped, the newest if several did. It
 * matters when some of that page failed the check: [dates] are then fewer than [limit],
 * though that relay may have more recipes below.
 */
internal fun pageReach(dates: List<Long>, until: Long?, limit: Int, fullTo: Long? = null): Long? {
    val newestFirst = dates.sortedDescending()
    val oldest = newestFirst.lastOrNull() ?: return null
    val reach = maxOf(if (newestFirst.size >= limit) newestFirst[limit - 1] else oldest, fullTo ?: oldest)
    if (until == null) return reach
    if (oldest >= until && newestFirst.size < limit && fullTo == null) return null
    // A whole page in one second can't be paged through, so step over it.
    return minOf(reach, until - 1)
}

/** Addressable coordinate "kind:pubkey:dTag" for a replaceable event (NIP-01). */
internal fun recipeCoordinate(event: NostrEvent): String {
    val d = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1) ?: ""
    return "${event.kind}:${event.pubkey}:$d"
}

/**
 * NIP-01 replaceable-event winner: the higher `created_at` wins; on an EQUAL
 * `created_at` the lexicographically lower event id is kept. Returns the
 * argument reference that wins (so callers can use identity to detect change).
 */
internal fun preferNewer(a: NostrEvent, b: NostrEvent): NostrEvent = when {
    a.created_at != b.created_at -> if (a.created_at > b.created_at) a else b
    else -> if (a.id <= b.id) a else b
}

/** Collapse events to the newest one per addressable coordinate. */
internal fun dedupeNewestPerCoordinate(events: Iterable<NostrEvent>): List<NostrEvent> {
    val byCoord = LinkedHashMap<String, NostrEvent>()
    for (event in events) {
        val key = recipeCoordinate(event)
        val current = byCoord[key]
        byCoord[key] = if (current == null) event else preferNewer(current, event)
    }
    return byCoord.values.toList()
}
