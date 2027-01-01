package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.mealplan.MealPlanCandidates
import cooking.zap.app.mealplan.MealPlanGeneration
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip23RecipeFormat
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeDiscoveryHoldOut
import cooking.zap.app.nostr.RecipeFormats
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SubscriptionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * I/O half of Cheffy candidate discovery. Pure event→candidate mapping lives
 * in [MealPlanCandidates]; this class runs the dedicated bounded queries so
 * Cheffy's set does not silently depend on whether the user opened Recipes
 * or My Recipes, and so [RecipeRepository.loadAuthoredRecipes] is never
 * called (that cancels the tab's `loadJob` and flips its spinner).
 *
 * Owned by [cooking.zap.app.viewmodel.FeedViewModel]; [cooking.zap.app.viewmodel.CheffyPlanViewModel]
 * is the first caller.
 */
class MealPlanCandidateSource(
    private val recipeRepo: RecipeRepository,
    private val eventRepo: EventRepository,
    private val bookmarkRepo: RecipeBookmarkRepository,
    private val relayPool: RelayPool,
    private val subManager: SubscriptionManager,
    private val scope: CoroutineScope,
    private val processingContext: CoroutineContext = Dispatchers.Default,
    private val userReadRelaysProvider: () -> List<String> = { emptyList() },
    private val isHeldOut: (String) -> Boolean = RecipeDiscoveryHoldOut::contains,
) {
    companion object {
        private const val TAG = "CheffyPlan"
        private const val EOSE_GRACE_MS = 2_000L
        /** Longer than [RecipeRepository.requestRecipeEventByCoordinate] waits, or one silent relay discards what the others sent. */
        private const val SAVED_TIMEOUT_MS = 12_000L
    }

    private val subCounter = AtomicInteger(0)

    /**
     * Discover wire-shaped candidates for [source]. [limit] is applied after
     * source-specific caps (explore 150, my-recipes 200). Phase 5 should pass
     * a generous limit and let [MealPlanGeneration.filterRecipeCandidates]
     * cap at 48 — truncating here would feed Cheffy an arbitrary slice.
     *
     * A source no relay answered about is incomplete, whatever the device had for it.
     */
    suspend fun collect(
        source: MealPlanGeneration.RecipeSource,
        userPubkey: String,
        limit: Int,
    ): MealPlanCandidates.Discovery {
        if (limit <= 0) return MealPlanCandidates.Discovery(emptyList())
        val found = when (source) {
            MealPlanGeneration.RecipeSource.MY_RECIPES -> loadMyRecipes(userPubkey)
            MealPlanGeneration.RecipeSource.SAVED -> loadSaved(userPubkey)
            MealPlanGeneration.RecipeSource.EXPLORE -> loadExplore()
            MealPlanGeneration.RecipeSource.ALL -> MealPlanCandidates.mergeLoaders(
                listOf(
                    { loadMyRecipes(userPubkey) },
                    { loadSaved(userPubkey) },
                    { loadExplore() },
                ),
            )
        }
        return found.take(limit)
    }

    /**
     * Dedicated authored query (kind 30023, #t recipe tags, authors =
     * [userPubkey], limit 200, 8s EOSE + grace). Cache-first from ObjectBox.
     * Does **not** touch [RecipeRepository.loadAuthoredRecipes].
     */
    private suspend fun loadMyRecipes(userPubkey: String): MealPlanCandidates.Discovery {
        val author = userPubkey.trim()
        if (author.isEmpty()) return MealPlanCandidates.Discovery(emptyList())
        return loadWindow(
            cache = {
                eventRepo.eventPersistence
                    ?.getEventsByAuthorAndKind(author, RecipeParser.RECIPE_KIND, MealPlanCandidates.MY_RECIPES_LIMIT)
                    .orEmpty()
                    .filter { it.pubkey == author }
            },
            filters = listOf(
                Nip23RecipeFormat.authorFeedFilter(author, MealPlanCandidates.MY_RECIPES_LIMIT),
            ),
            subPrefix = "cheffy-authored",
            cap = MealPlanCandidates.MY_RECIPES_LIMIT,
            authorGuard = author,
        )
    }

    /**
     * Dedicated explore query ([Nip23RecipeFormat.feedFilter]): the newest 150 by
     * accounts that aren't held out of discovery. Their recipes are still offered
     * to someone who saved or wrote them.
     * Does **not** read [RecipeRepository.recipes] — that corpus is the live
     * feed window plus paging, not a stable Cheffy set.
     */
    private suspend fun loadExplore(): MealPlanCandidates.Discovery = loadWindow(
        cache = {
            eventRepo.eventPersistence
                ?.getEventsByKind(RecipeParser.RECIPE_KIND, MealPlanCandidates.EXPLORE_FETCH_LIMIT)
                .orEmpty()
        },
        filters = listOf(Nip23RecipeFormat.feedFilter(MealPlanCandidates.EXPLORE_FETCH_LIMIT)),
        subPrefix = "cheffy-explore",
        cap = MealPlanCandidates.EXPLORE_LIMIT,
        authorGuard = null,
        skipAuthor = isHeldOut,
    )

    /**
     * Saved lists currently in memory. With none there, asks
     * [RecipeBookmarkRepository.listsKnown] whether that's true, which never
     * cancels an in-flight cookbook tab query. Login already paints them, from the phone, so
     * until a relay has answered too, the result can ask for them ([MealPlanCandidates.Discovery.askRelays]).
     *
     * Cache lookup is [RecipeRepository.findRecipeEventByCoordinate]: the
     * in-memory path already applies [RecipeFormats.forEvent] AND the deleted
     * filter; the ObjectBox fallback applies deleted but not the format gate.
     * We re-apply format + deleted + [HiddenRecipes] on every hit.
     */
    private suspend fun loadSaved(userPubkey: String): MealPlanCandidates.Discovery {
        val author = userPubkey.trim()
        if (!bookmarkRepo.listsKnown(author)) {
            return MealPlanCandidates.Discovery(emptyList(), incomplete = true)
        }
        val onlyFromPhone = !bookmarkRepo.haveListsAnswer(author)
        val lists = bookmarkRepo.lists.value
        val found = resolveSaved(lists)
        if (!onlyFromPhone) return found
        return found.copy(
            askRelays = {
                val answered = bookmarkRepo.listsAnswered(author)
                val newest = bookmarkRepo.lists.value
                val again = if (newest == lists) found else resolveSaved(newest)
                again.copy(incomplete = again.incomplete || !answered)
            },
        )
    }

    private suspend fun resolveSaved(lists: List<RecipeBookmarkRepository.CookbookList>): MealPlanCandidates.Discovery =
        MealPlanCandidates.resolveSaved(
            lists = lists,
            cacheLookup = { kind, author, dTag ->
                recipeRepo.findRecipeEventByCoordinate(kind, author, dTag)
            },
            networkFetch = { kind, author, dTag, noAnswer ->
                recipeRepo.requestRecipeEventByCoordinate(kind, author, dTag, noAnswer)
            },
            isUsable = ::isUsable,
            timeoutMs = SAVED_TIMEOUT_MS,
            onDrop = { a -> Log.w(TAG, "Dropped unresolved saved coordinate $a") },
        )

    private suspend fun loadWindow(
        cache: () -> List<NostrEvent>,
        filters: List<Filter>,
        subPrefix: String,
        cap: Int,
        authorGuard: String?,
        skipAuthor: (String) -> Boolean = { false },
    ): MealPlanCandidates.Discovery = withContext(processingContext) {
        val byA = LinkedHashMap<String, NostrEvent>()
        fun consider(event: NostrEvent) {
            if (authorGuard != null && event.pubkey != authorGuard) return
            if (skipAuthor(event.pubkey)) return
            if (!isUsable(event)) return
            val key = MealPlanCandidates.coordinateFromEvent(event) ?: return
            val current = byA[key]
            if (current == null || event.created_at > current.created_at ||
                (event.created_at == current.created_at && event.id < current.id)
            ) {
                byA[key] = event
            }
        }
        cache().forEach(::consider)

        val subId = "$subPrefix-${subCounter.getAndIncrement()}"
        val collector = scope.launch(processingContext) {
            relayPool.relayEvents.collect { relayEvent ->
                if (relayEvent.subscriptionId != subId) return@collect
                val event = relayEvent.event
                if (!isUsable(event) || !event.verifySignature()) return@collect
                eventRepo.cacheEvent(event)
                consider(event)
            }
        }
        val answer = subManager.watchAnswer(scope, subId)
        var answered = false
        var sent = 0
        for (url in readRelays()) {
            if (relayPool.askRelay(url, subId, filters)) sent++
        }
        try {
            if (sent > 0) {
                subManager.awaitEoseCount(
                    subId,
                    expectedCount = sent,
                    timeoutMs = MealPlanCandidates.FETCH_TIMEOUT_MS,
                )
                delay(EOSE_GRACE_MS)
            }
            answered = answer.isCompleted
        } finally {
            answer.cancel()
            collector.cancelAndJoin()
            subManager.closeSubscription(subId)
        }
        MealPlanCandidates.Discovery(
            candidates = byA.values
                .sortedByDescending { it.created_at }
                .take(cap)
                .mapNotNull { MealPlanCandidates.candidateFromEvent(it) },
            incomplete = !answered,
        )
    }

    /**
     * Format gate + deleted-event filter + HiddenRecipes. Applied on every
     * path, including cache-first reads: these candidates are written into a
     * signed encrypted plan, so a stale hidden/deleted cache hit is worse
     * here than in a feed.
     *
     * Explore ObjectBox (`getEventsByKind`) does not apply any of the three
     * on its own — all three are added here. Saved cache-first via
     * [RecipeRepository.findRecipeEventByCoordinate] already applies format
     * (in-memory path) and deleted (both paths); we still re-check all three
     * so the ObjectBox fallback cannot leak a non-recipe or a hidden coord.
     */
    private fun isUsable(event: NostrEvent): Boolean {
        if (RecipeFormats.forEvent(event) == null) return false
        if (eventRepo.deletedEventsRepo?.isEventDeleted(event) == true) return false
        return MealPlanCandidates.coordinateFromEvent(event) != null
    }

    /** Same widened recipe read union as [RecipeRepository] (copied, not called). */
    private fun readRelays(): List<String> {
        val union = LinkedHashSet<String>()
        fun add(url: String) { union.add(url.trim().trimEnd('/')) }
        RelayConfig.ARTICLES_RELAYS.forEach(::add)
        RelayConfig.DEFAULT_INDEXER_RELAYS.forEach(::add)
        RelayConfig.DEFAULTS.filter { it.read }.forEach { add(it.url) }
        userReadRelaysProvider().forEach(::add)
        return union.toList()
    }
}
