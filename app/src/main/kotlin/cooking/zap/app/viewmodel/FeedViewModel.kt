package cooking.zap.app.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.R
import cooking.zap.app.relay.PostRelays
import cooking.zap.app.fresh.FreshFeedController
import cooking.zap.app.fresh.FreshFeedState
import cooking.zap.app.fresh.FreshFeedWiring
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.HttpClientFactory
import cooking.zap.app.relay.Relay
import cooking.zap.app.relay.RelayLifecycleManager
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayHealthTracker
import cooking.zap.app.relay.LoginAnswersFile
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.RelayScoreBoard
import cooking.zap.app.relay.ScoredRelay
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.AccountSigner
import cooking.zap.app.repo.GiftWrapOpener
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.BookmarkRepository
import cooking.zap.app.repo.BookmarkSetRepository
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.EncryptedUnsentGroceryStore
import cooking.zap.app.repo.GroupRepository
import cooking.zap.app.db.EventPersistence
import cooking.zap.app.db.WispObjectBox
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.ExtendedNetworkRepository
import cooking.zap.app.repo.SocialGraphDb
import cooking.zap.app.repo.Nip05Repository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.InterestRepository
import cooking.zap.app.repo.ListRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.LiveStreamRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.NotificationRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import cooking.zap.app.repo.PhoneRecipeFeedStore
import cooking.zap.app.repo.PinRepository
import cooking.zap.app.repo.PrivateMessages
import cooking.zap.app.repo.PrivatePostAccounts
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.NwcRepository
import cooking.zap.app.repo.SparkRepository
import cooking.zap.app.repo.WalletMode
import cooking.zap.app.repo.WalletModeRepository
import cooking.zap.app.repo.WalletProvider
import cooking.zap.app.repo.CustomEmojiRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.SafetyPreferences
import cooking.zap.app.repo.ZapPreferences
import cooking.zap.app.repo.RelayHintStore
import cooking.zap.app.repo.RelayInfoRepository
import cooking.zap.app.repo.TranslationRepository
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.repo.RelaySetRepository
import cooking.zap.app.repo.RoomMessages
import cooking.zap.app.repo.WaitingMessages
import cooking.zap.app.repo.ZapSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.Nip53
import cooking.zap.app.nostr.RelaySet
import android.content.Context
import cooking.zap.app.nostr.Filter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class FeedType {
    FOR_YOU, FOLLOWS, EXTENDED_FOLLOWS, RELAY, LIST, TRENDING, ONLY_FOOD, LIVE_VIDEO,

    /** The curated feed relay, on its own socket. Behind `FeatureFlags.FRESH_FEED_ENABLED`. */
    FRESH,
}

/** How the trending relay ranks posts: rising now, or most popular within a [TrendingTimeframe]. */
enum class TrendingSort(val search: String, val labelRes: Int) {
    HOT("sort:hot", R.string.trending_hot),
    TOP("sort:top", R.string.trending_top),
}

enum class TrendingTimeframe(val label: String, val days: Int?) {
    TODAY("Today", 1),
    WEEK("7d", 7),
    MONTH("30d", 30),
    YEAR("1y", 365),
    ALL("All", null)
}

/** The request for [PostRelays.TRENDING]. It answers in rank order, which the feed keeps. */
fun trendingFilter(
    sort: TrendingSort,
    timeframe: TrendingTimeframe,
    nowSeconds: Long = System.currentTimeMillis() / 1000,
): Filter = Filter(
    kinds = listOf(1),
    search = sort.search,
    since = if (sort == TrendingSort.TOP) timeframe.days?.let { nowSeconds - it * 86_400L } else null,
    limit = 100,
)

sealed interface RelayFeedStatus {
    data object Idle : RelayFeedStatus
    data object Connecting : RelayFeedStatus
    data object Subscribing : RelayFeedStatus
    data object Streaming : RelayFeedStatus
    data object NoEvents : RelayFeedStatus
    data object TimedOut : RelayFeedStatus
    data object RateLimited : RelayFeedStatus
    data class BadRelay(val reason: String) : RelayFeedStatus
    data class Cooldown(val remainingSeconds: Int) : RelayFeedStatus
    data class ConnectionFailed(val message: String) : RelayFeedStatus
    data object Disconnected : RelayFeedStatus
}

sealed class InitLoadingState {
    // Cold-start only (skipped when cached):
    data object SearchingProfile : InitLoadingState()
    data class FoundProfile(val name: String, val picture: String?) : InitLoadingState()
    data class FindingFriends(val found: Int, val total: Int) : InitLoadingState()

    // Common path (both cold and warm):
    data class DiscoveringNetwork(val fetched: Int, val total: Int) : InitLoadingState()
    data class ExpandingRelays(val relayCount: Int) : InitLoadingState()

    // Warm-start path (no progress bar, rotating text):
    data object WarmLoading : InitLoadingState()

    data object Subscribing : InitLoadingState()
    data object Done : InitLoadingState()
}

class FeedViewModel(app: Application) : AndroidViewModel(app) {
    // -- Infrastructure --
    val keyRepo = KeyRepository(app)
    private val pubkeyHex: String? = keyRepo.getPubkeyHex()

    /** True when the account has a local private key (i.e. not a remote/NIP-07 signer).
     *  DIP-03 private zaps require local signing for both ephemeral derivation and
     *  ECDH decryption, so this gates the UI toggle. */
    val hasLocalKeypair: Boolean = keyRepo.getKeypair() != null

    val signer: NostrSigner? get() = accountSigner.signer

    /**
     * Transient hand-off for "Save" from a Cheffy structured recipe reply
     * (concern 2.3c): the raw recipe markdown to pre-fill [RecipeComposeScreen].
     * Set on Save, consumed **once** by the compose route (read-then-null), so an
     * abandoned hand-off can't leak into a later FAB-launched empty compose. Not
     * persisted (no draft store — v1 deliberately has none).
     */
    var pendingComposeMarkdown: String? = null

    /**
     * One-shot deep-link request: drawer "My Kitchen" → Recipes tab with the My
     * Kitchen pill (Saved section) selected. Same transient hand-off idiom as
     * [pendingComposeMarkdown], but observable so an already-visible Recipes
     * screen reacts too (the pill lives in RecipeFeedScreen local state, and
     * navigate() to the current destination triggers no recomposition).
     * RecipeFeedScreen consumes it via [consumeOpenMyKitchen].
     */
    private val _openMyKitchenRequest = MutableStateFlow(false)
    val openMyKitchenRequest: StateFlow<Boolean> = _openMyKitchenRequest

    fun requestOpenMyKitchen() {
        _openMyKitchenRequest.value = true
    }

    fun consumeOpenMyKitchen() {
        _openMyKitchenRequest.value = false
    }

    fun setSigner(s: NostrSigner) = accountSigner.set(s)

    fun clearSigner() = accountSigner.clear()

    private fun signZapsWith(s: NostrSigner?) {
        zapSender.signer = s
    }

    val relayPool = RelayPool().also {
        LoginAnswersFile.deleteOwnerless(app)
        it.loadLoginAnswers(pubkeyHex, LoginAnswersFile.of(app, pubkeyHex))
    }
    private val accountSigner = AccountSigner(relayPool) { signZapsWith(it) }
    val healthTracker = RelayHealthTracker(app, pubkeyHex)
    val profileRepo = ProfileRepository(app)
    val muteRepo = MuteRepository(app, pubkeyHex)
    val nip05Repo = Nip05Repository()
    val relayHintStore = RelayHintStore(app)
    val deletedEventsRepo = DeletedEventsRepository(
        app, pubkeyHex, cooking.zap.app.report.ReportedPosts.of(app),
        ownAccounts = { keyRepo.getAccountList().mapTo(HashSet()) { it.pubkeyHex } },
        isFollowed = { contactRepo.isFollowing(it) },
    )
    private val recipeFeedPrefs =
        app.getSharedPreferences(PhoneRecipeFeedStore.PREFS_NAME, android.content.Context.MODE_PRIVATE)

    val privatePosts = PrivatePostAccounts(pubkeyHex) { app.getSharedPreferences(it, Context.MODE_PRIVATE) }
    val eventPersistence: EventPersistence? = if (WispObjectBox.isInitialized) {
        EventPersistence(pubkeyHex, privatePosts, onPrune = { cutoff ->
            // Recipes go too, so the Recipes feed has to fetch the older ones again.
            recipeFeedPrefs.edit().putLong(PhoneRecipeFeedStore.PRUNED_BEFORE, cutoff).commit()
        }, prefs = app.getSharedPreferences("wisp_event_database", Context.MODE_PRIVATE))
    } else null
    val dmPersistence: cooking.zap.app.db.DmPersistence? = if (WispObjectBox.isInitialized) {
        cooking.zap.app.db.DmPersistence()
    } else null
    val eventRepo = EventRepository(profileRepo, muteRepo, relayHintStore).also {
        it.currentUserPubkey = pubkeyHex
        it.deletedEventsRepo = deletedEventsRepo
        it.eventPersistence = eventPersistence
        it.privatePosts = privatePosts
        it.keyRepo = keyRepo
        relayPool.onCopy = it.pantryPosts::arrived
    }
    val contactRepo: ContactRepository = ContactRepository(app, pubkeyHex).also {
        eventRepo.contactRepo = it
    }
    val listRepo = ListRepository(app, pubkeyHex)
    val dmRepo = DmRepository(app, pubkeyHex, dmPersistence)
    val groupRepo = GroupRepository(app, pubkeyHex)
    val liveStreamRepo = LiveStreamRepository()
    val notifRepo = NotificationRepository(app, pubkeyHex, muteRepo, eventRepo)
    val relayListRepo = RelayListRepository(app)
    val bookmarkRepo = BookmarkRepository(app, pubkeyHex)
    val bookmarkSetRepo = BookmarkSetRepository(app, pubkeyHex)
    val relaySetRepo = RelaySetRepository(app, pubkeyHex)
    val pinRepo = PinRepository(app, pubkeyHex)
    val blossomRepo = BlossomRepository(app, pubkeyHex)
    val interestRepo = InterestRepository(app, pubkeyHex, deletedEventsRepo)
    val relayInfoRepo = RelayInfoRepository()
    val relayScoreBoard = RelayScoreBoard(app, relayListRepo, contactRepo, pubkeyHex)
    val outboxRouter = OutboxRouter(relayPool, relayListRepo, relayHintStore, relayScoreBoard, eventRepo)
    val subManager = SubscriptionManager(relayPool)
    /** Memories ("On this day") service — read-only, shared by the teaser card + screen. */
    val memoriesRepo = cooking.zap.app.repo.MemoriesRepository(app, relayPool, eventRepo)
    val lifecycleManager = RelayLifecycleManager(
        context = app,
        relayPool = relayPool,
        scope = viewModelScope,
        onReconnected = { force ->
            Log.d("RLC", "[FeedVM] onReconnected(force=$force) feedType=${feedSub.feedType.value} selectedRelay=${feedSub.selectedRelay.value} feedSize=${eventRepo.feed.value.size}")
            feedSub.subscribeFeed()
            val myPubkey = getUserPubkey()
            if (myPubkey != null) startup.subscribeDmsAndNotifications(myPubkey)
            if (force) {
                startup.fetchRelayListsForFollows()
                // After a long pause, NIP-51 lists (bookmarks, hashtag sets, media servers, etc.)
                // may be stale. Re-fetch self-data so they're up to date.
                startup.refreshSelfData()
            }
            onGroupReconnect?.invoke()
        }
    )
    val socialGraphDb = SocialGraphDb(app, pubkeyHex)
    val extendedNetworkRepo = ExtendedNetworkRepository(
        app, contactRepo, muteRepo, relayListRepo, relayPool, subManager, relayScoreBoard, pubkeyHex, socialGraphDb
    )
    val safetyPrefs = SafetyPreferences(app, pubkeyHex)
    val spamAuthorCache = cooking.zap.app.repo.SpamAuthorCache()
    @Volatile
    var nspamClassifier: cooking.zap.app.ml.NSpamClassifier? = null
        private set

    init {
        eventRepo.safetyPrefs = safetyPrefs
        eventRepo.extendedNetworkRepo = extendedNetworkRepo
        notifRepo.spamAuthorCache = spamAuthorCache
        notifRepo.safetyPrefs = safetyPrefs
        notifRepo.contactRepo = contactRepo
        notifRepo.extendedNetworkRepo = extendedNetworkRepo
        viewModelScope.launch(Dispatchers.Default) {
            nspamClassifier = try {
                val weights = cooking.zap.app.ml.NSpamWeights.loadFromAssets(app)
                cooking.zap.app.ml.NSpamClassifier(weights)
            } catch (e: Exception) {
                Log.e("FeedVM", "Failed to load nspam weights", e)
                null
            }
            notifRepo.spamClassifier = nspamClassifier
        }
    }
    val customEmojiRepo = CustomEmojiRepository(app, pubkeyHex)
    val translationRepo = TranslationRepository()
    val zapPrefs = ZapPreferences(app, pubkeyHex)
    val powPrefs = PowPreferences(app)
    private val processingDispatcher = Dispatchers.Default

    val metadataFetcher = MetadataFetcher(
        relayPool, outboxRouter, subManager, profileRepo, eventRepo,
        viewModelScope, processingDispatcher
    ).also {
        eventRepo.metadataFetcher = it
        it.quoteRelayProvider = {
            relayScoreBoard.getScoredRelays().take(5).map { sr -> sr.url }
        }
    }

    // Recipe reads (kind 30023 #t zapcooking/nostrcooking) target the
    // Reads a widened relay union (articles ∪ indexers ∪ DEFAULTS read ∪ the
    // user's kind-10002 read relays) — see RecipeRepository.readRelays(). Owns
    // the recipe feed flow shared by the home feed + recipe-detail screens.
    val recipeRepo = cooking.zap.app.repo.RecipeRepository(
        relayPool, eventRepo, subManager, viewModelScope, processingDispatcher,
        // Widen the recipe read union with the signed-in user's own kind-10002
        // READ relays (coverage), de-duped inside the repo.
        userReadRelaysProvider = { pubkeyHex?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
        store = PhoneRecipeFeedStore(eventRepo, recipeFeedPrefs),
    )

    /** Read-only Recipe Packs listing repository (PR A). */
    val recipePackRepo = cooking.zap.app.repo.RecipePackRepository(
        relayPool = relayPool,
        outboxRouter = outboxRouter,
        eventRepo = eventRepo,
        subManager = subManager,
        scope = viewModelScope,
        processingContext = processingDispatcher,
        userReadRelaysProvider = { pubkeyHex?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
        userPubkeyProvider = { getUserPubkey() },
    )

    /**
     * A14 canonical recipe bookmarks — the kind-30001 `nostrcooking-bookmarks`
     * list shared with the web client (separate from generic note bookmarks).
     */
    val recipeBookmarkRepo = cooking.zap.app.repo.RecipeBookmarkRepository(
        relayPool = relayPool,
        outboxRouter = outboxRouter,
        eventRepo = eventRepo,
        subManager = subManager,
        scope = viewModelScope,
        processingContext = processingDispatcher,
        userReadRelaysProvider = { pubkeyHex?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
        userPubkeyProvider = { getUserPubkey() },
        signerProvider = { signer },
        ownLists = { ownLists },
    )

    init {
        eventPersistence?.let { saved ->
            val kept = cooking.zap.app.repo.SavedByMember(
                isOwn = { author -> author == getUserPubkey() || keyRepo.getAccountList().any { it.pubkeyHex == author } },
                bookmarks = bookmarkRepo,
                bookmarkSets = bookmarkSetRepo,
                recipeCoordinates = { recipeBookmarkRepo.lists.value.flatMapTo(HashSet()) { it.coordinates } },
                recipesKnown = { getUserPubkey()?.let(recipeBookmarkRepo::areListsKnown) ?: true },
            )
            val unsaved = cooking.zap.app.repo.UnsavedPosts(
                onlyInPantry = eventRepo.pantryPosts::holds,
                isKept = kept::has,
                findOut = { getUserPubkey()?.let { recipeBookmarkRepo.listsKnown(it) } },
                mayBeSaved = eventRepo::mayBeSavedLater,
                scope = viewModelScope,
                save = saved::saveHeldBack,
            )
            saved.unsaved = unsaved
            eventRepo.pantryPosts.onPublic = unsaved::recheck
            bookmarkRepo.onChange = unsaved::recheckAll
            viewModelScope.launch(processingDispatcher) {
                merge(bookmarkSetRepo.ownSets, recipeBookmarkRepo.lists).collect { unsaved.recheckAll() }
            }
        }
    }

    /**
     * Encrypted grocery lists (kind 30078, NIP-44 self-encrypted) — My Kitchen
     * hub Grocery section. Writes exclude the members relay (see the repo doc).
     */
    val groceryRepo = cooking.zap.app.repo.GroceryRepository(
        relayPool = relayPool,
        outboxRouter = outboxRouter,
        eventRepo = eventRepo,
        scope = viewModelScope,
        processingContext = processingDispatcher,
        userReadRelaysProvider = { pubkeyHex?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
        userPubkeyProvider = { getUserPubkey() },
        signerProvider = { signer },
        unsentStore = cooking.zap.app.repo.EncryptedUnsentGroceryStore(app),
        laterStore = cooking.zap.app.repo.PlainGroceryStore(app),
    ).also { it.start() }

    /** Drafts kept on the phone, sent again when a relay connects. */
    private val draftSender = cooking.zap.app.repo.WaitingDraftSender(
        waiting = cooking.zap.app.repo.WaitingDrafts(app, keyRepo),
        relayPool = relayPool,
        scope = viewModelScope,
        context = processingDispatcher,
        author = { getUserPubkey() },
    ).also { it.start() }

    /**
     * Meal planner (arc PR 7) — kind 30078 `mealplan-{week}` events. Pantry
     * excluded on write (see [cooking.zap.app.repo.PlannerRepository.WRITE_EXCLUDE]).
     */
    val plannerRepo = cooking.zap.app.repo.PlannerRepository(
        relayPool = relayPool,
        outboxRouter = outboxRouter,
        eventRepo = eventRepo,
        processingContext = processingDispatcher,
        userReadRelaysProvider = { getUserPubkey()?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
        userPubkeyProvider = { getUserPubkey() },
        signerProvider = { signer },
        unsentStore = cooking.zap.app.repo.EncryptedUnsentGroceryStore(app, file = "wisp_unsent_planner"),
    )

    /**
     * Cheffy meal-plan candidate discovery (Phase 5). Dedicated queries so
     * Plan with Cheffy does not cancel the Recipes tab [recipeRepo] load.
     */
    val mealPlanCandidateSource = cooking.zap.app.repo.MealPlanCandidateSource(
        recipeRepo = recipeRepo,
        eventRepo = eventRepo,
        bookmarkRepo = recipeBookmarkRepo,
        relayPool = relayPool,
        subManager = subManager,
        scope = viewModelScope,
        processingContext = processingDispatcher,
        userReadRelaysProvider = { getUserPubkey()?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
    )

    /** zap.cooking backend client (membership today; Phase 2 AI endpoints). */
    val zapCookingApi = cooking.zap.app.api.ZapCookingApi()
    val memberBadgeRepo = cooking.zap.app.repo.MemberBadgeRepository(viewModelScope) {
        zapCookingApi.getMemberBadgeAnswer(it)
    }

    /** The member's own profile, follows, blocks and lists: what may be used, and how each is changed. */
    val ownLists: cooking.zap.app.repo.OwnLists by lazy {
        cooking.zap.app.repo.OwnLists(
            relayPool, outboxRouter,
            userReadRelaysProvider = { getUserPubkey()?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
            getUserPubkey = { getUserPubkey() },
            records = cooking.zap.app.repo.ownRecords(
                eventRepo, contactRepo, muteRepo, pinRepo, bookmarkRepo, blossomRepo, keyRepo, relayListRepo,
                relaySetRepo, listRepo, bookmarkSetRepo, interestRepo, customEmojiRepo, recipeBookmarkRepo, relayPool,
                getUserPubkey = { getUserPubkey() },
                getSigner = { signer },
                useInboxList = { event, certain -> eventRouter.useInboxList(event, certain) },
            ),
            mayBeAnothers = keyRepo::mayBeAnothers,
            asideFile = keyRepo::setAsideFile,
            oldRooms = cooking.zap.app.repo.oldRooms(groupRepo, keyRepo),
            onSigned = { eventRepo.cacheEvent(it) },
            waiting = cooking.zap.app.repo.WaitingLists(
                cooking.zap.app.repo.EncryptedUnsentGroceryStore(getApplication<Application>(), file = "wisp_unsent_lists"),
            ),
            onDropped = {
                eventRepo.eventPersistence?.removeEvent(it)
                eventRepo.removeEvent(it)
            },
        ).also { it.watch(viewModelScope) }
    }

    init {
        relayListRepo.isOwn = { it == getUserPubkey() }
        profileRepo.isOwn = { it == getUserPubkey() }
    }

    /** Reporting posts and people, from any screen (see [cooking.zap.app.ui.component.LocalReporter]). */
    val reporter = cooking.zap.app.report.ReportController(
        scope = viewModelScope,
        reported = checkNotNull(deletedEventsRepo.reported),
        account = { getUserPubkey() },
        signer = { signer },
        save = { zapCookingApi.sendReport(it) },
        publish = { event, group ->
            val message = cooking.zap.app.nostr.ClientMessage.event(event)
            if (group == null) relayPool.sendToWriteRelays(message)
            else relayPool.sendToRelayOrEphemeral(group.relayUrl, message, skipBadCheck = true)
        },
        removeFromScreens = { target ->
            target.eventId?.let { eventRepo.removeEvent(it) }
            target.address?.let { recipeRepo.removeRecipe(it) }
        },
        isBlocked = { muteRepo.isBlocked(it) },
        block = { blockUser(it) },
        staysInPantry = eventRepo.pantryPosts::holds,
    )

    /** The site's block lists, for recipe comments. The same for every account on this phone. */
    val commentBlockList by lazy {
        cooking.zap.app.repo.CommentBlockList(
            getApplication<Application>().getSharedPreferences("comment_block_list", android.content.Context.MODE_PRIVATE),
            zapCookingApi::getBlockLists,
        )
    }

    /** Keeps the cook's private message inbox (kind 10050) on a relay that exists. */
    val inboxMover: cooking.zap.app.repo.InboxMover = cooking.zap.app.repo.InboxMover(
        relayPool, outboxRouter,
        userReadRelaysProvider = { getUserPubkey()?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
        getUserPubkey = { getUserPubkey() },
        localRelays = { keyRepo.getDmRelays() },
        listSeen = { pubkey ->
            relayListRepo.getDmUpdatedAt(pubkey)?.takeIf { relayListRepo.isDmListChecked(pubkey) }?.let {
                cooking.zap.app.repo.InboxMover.SeenList(relayListRepo.getDmRelays(pubkey).orEmpty(), it)
            }
        },
        onSaved = { eventRouter.useInboxList(it) },
        onDeclined = { eventRouter.useInboxes(it) },
        isChecked = { keyRepo.relayListDate(Nip51.KIND_DM_RELAYS).isChecked },
        isFromEvent = { keyRepo.relayListDate(Nip51.KIND_DM_RELAYS).isFromEvent },
        wasEmptied = { keyRepo.hasEmptiedInboxes() },
    )

    fun moveInbox() {
        viewModelScope.launch { inboxMover.moveNow(signer) }
    }

    /** Looks for a newer version before an edit to one of the member's recipes is opened or published. */
    val recipeVersions = cooking.zap.app.repo.RecipeVersions(
        relayPool, outboxRouter, eventRepo,
        userReadRelaysProvider = { getUserPubkey()?.let { relayListRepo.getReadRelays(it) } ?: emptyList() },
    )

    /** Recipe create spine — sign + publish kind-30023 (Sous Chef Publish, concern 2.2). */
    val recipePublisher = cooking.zap.app.repo.RecipePublisher(relayPool, eventRepo, blossomRepo, recipeVersions)

    /** Note Review publish spine — explicit-with-timeout kind-1 reply (Phase 3). */
    val noteReviewPublisher: cooking.zap.app.repo.NoteReviewReplyPublisher =
        cooking.zap.app.repo.RelayNoteReviewReplyPublisher(relayPool, outboxRouter, eventRepo)

    /** Nourish health scores — auth'd read from the Pantry relay (concern 2.4a). */
    val nourishRepo = cooking.zap.app.repo.NourishRepository(relayPool)

    val interfacePrefs = InterfacePreferences(app)
    val nwcRepo = NwcRepository(app, relayPool, pubkeyHex)
    val sparkRepo = SparkRepository(app, pubkeyHex)
    val walletModeRepo = WalletModeRepository(app, pubkeyHex)

    val activeWalletProvider: WalletProvider
        get() = when (walletModeRepo.getMode()) {
            WalletMode.SPARK -> sparkRepo
            else -> nwcRepo
        }

    val zapSender = ZapSender(keyRepo, { activeWalletProvider }, relayPool, relayListRepo, HttpClientFactory.createRelayClient(), interfacePrefs)
    val powManager = PowManager(powPrefs, relayPool, outboxRouter, eventRepo, viewModelScope)

    // The feed each account picked. The one-time move of accounts already on
    // the device runs here: before any sign-in can add a new one.
    private val feedPrefs = app.getSharedPreferences(FeedChoiceStore.PREFS_NAME, Context.MODE_PRIVATE)
    private val feedChoice = FeedChoiceStore(feedPrefs).apply {
        migrate(accounts = keyRepo.getAccountList().map { it.pubkeyHex }, activePubkey = keyRepo.getPubkeyHex())
    }

    // -- Manager classes --
    val feedSub: FeedSubscriptionManager = FeedSubscriptionManager(
        relayPool, outboxRouter, subManager, eventRepo, contactRepo, listRepo, notifRepo,
        extendedNetworkRepo, interestRepo, keyRepo, healthTracker, relayScoreBoard, profileRepo,
        metadataFetcher, viewModelScope, processingDispatcher, pubkeyHex,
        feedPrefs, feedChoice,
    )

    val eventRouter: EventRouter = EventRouter(
        relayPool, eventRepo, muteRepo, notifRepo, listRepo,
        bookmarkSetRepo, customEmojiRepo, relayListRepo, interestRepo, relaySetRepo,
        relayScoreBoard, relayHintStore, keyRepo, dmRepo, extendedNetworkRepo, groupRepo, liveStreamRepo, metadataFetcher,
        ownLists = ownLists,
        getUserPubkey = { getUserPubkey() },
        getFeedSubId = { feedSub.feedSubId },
        getRelayFeedSubId = { feedSub.relayFeedSubId },
        getIsTrendingFeed = { feedSub.feedType.value == FeedType.TRENDING },
        getIsHashtagFeed = { feedSub.feedType.value == FeedType.ONLY_FOOD },
        onRelayFeedEventReceived = { feedSub.onRelayFeedEventReceived() }
    )

    val giftWrapOpener = GiftWrapOpener(dmRepo, eventRouter::showOpenedBySigner)

    /** Private items for an account with a signer app. Only [ask], after a tap, may bring up the signer. */
    fun openPrivateItems(signer: NostrSigner, ask: Boolean = false) {
        viewModelScope.launch(processingDispatcher) {
            if (ask) giftWrapOpener.openAsking(signer) else giftWrapOpener.openAllowed(signer)
        }
    }

    val socialActions: SocialActionManager = SocialActionManager(
        relayPool, outboxRouter, eventRepo, contactRepo, muteRepo, notifRepo, dmRepo,
        pinRepo, deletedEventsRepo, { activeWalletProvider }, customEmojiRepo, zapSender, powPrefs, interfacePrefs,
        relayListRepo, ownLists, metadataFetcher, viewModelScope,
        getSigner = { signer },
        getUserPubkey = { getUserPubkey() }
    )

    val listCrud: ListCrudManager = ListCrudManager(
        relayPool, subManager, eventRepo, listRepo, interestRepo, bookmarkSetRepo, bookmarkRepo, customEmojiRepo,
        metadataFetcher, outboxRouter, ownLists, viewModelScope, processingDispatcher,
        getSigner = { signer },
        getUserPubkey = { getUserPubkey() }
    )

    val startup: StartupCoordinator = StartupCoordinator(
        relayPool, outboxRouter, subManager, eventRepo, eventPersistence, contactRepo, muteRepo, notifRepo,
        listRepo, bookmarkRepo, bookmarkSetRepo, relaySetRepo, pinRepo, blossomRepo, deletedEventsRepo, interestRepo, customEmojiRepo,
        relayListRepo, relayScoreBoard, relayHintStore, healthTracker, keyRepo,
        extendedNetworkRepo, metadataFetcher, profileRepo, relayInfoRepo, nip05Repo,
        nwcRepo, sparkRepo, walletModeRepo, dmRepo, liveStreamRepo, zapPrefs, lifecycleManager, eventRouter, feedSub,
        viewModelScope, processingDispatcher, pubkeyHex,
        getUserPubkey = { getUserPubkey() },
        registerAuthSigner = { accountSigner.logInWithIt() },
        fetchEmojiSets = { listCrud.fetchEmojiSets() },
        getSigner = { signer },
        inboxMover = inboxMover,
        ownLists = ownLists,
        publishWaitingMutes = { socialActions.publishWaitingMutes() },
        migrateRecipeBookmarks = { migrateRecipeBookmarksIfNeeded() },
        isLiveContentHidden = { interfacePrefs.isLiveStreamsHidden() }
    )

    // -- Fresh feed (FeatureFlags.FRESH_FEED_ENABLED; build spec §1 "Fresh feed relay") --
    //
    // The controller is made the first time Fresh is shown, for the account
    // signed in then, and needs only its pubkey: a read-only account loads
    // Fresh like any other. It reads the feed relay on its own socket; the
    // shared pool carries only the engagement and profile queries for its rows.
    private val freshController = MutableStateFlow<FreshFeedController?>(null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val freshState: StateFlow<FreshFeedState> = freshController
        .flatMapLatest { it?.state ?: flowOf(FreshFeedState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, FreshFeedState())

    private fun freshForCurrentAccount(): FreshFeedController? {
        val pubkey = getUserPubkey() ?: return null
        freshController.value?.let { existing ->
            if (existing.pubkey == pubkey) return existing
            existing.close()
        }
        return FreshFeedWiring.controller(
            pubkey = pubkey,
            eventRepo = eventRepo,
            muteRepo = muteRepo,
            deletedEventsRepo = deletedEventsRepo,
            eventPersistence = eventPersistence,
            metadataFetcher = metadataFetcher,
            visitPrefs = getApplication<Application>().getSharedPreferences("fresh_feed", Context.MODE_PRIVATE),
        ).also { freshController.value = it }
    }

    init {
        feedSub.freshHooks = object : FreshFeedHooks {
            override fun selected() { freshForCurrentAccount()?.activate() }
            override fun deselected() { freshController.value?.deactivate() }
            override fun posts(): List<NostrEvent> = freshController.value?.state?.value?.posts ?: emptyList()
            override fun reset() {
                freshController.value?.close()
                freshController.value = null
            }
        }
        viewModelScope.launch {
            freshState.map { it.posts }.distinctUntilChanged().collect { feedSub.onFreshPostsChanged() }
        }
    }

    /** Fresh: put the posts the tail is holding into the list. The view scrolls to the top with it. */
    fun freshShowPending() { freshController.value?.showPending() }
    fun freshDismissPendingPill() { freshController.value?.dismissPendingPill() }

    /** Fresh: the row at [rowIndex] of [FreshFeedState.rows] appeared (paging). */
    fun freshRowAppeared(rowIndex: Int) { freshController.value?.rowAppeared(rowIndex) }

    // -- Exposed state --
    val feed: StateFlow<List<NostrEvent>> = combine(
        feedSub.feedType, eventRepo.feed, eventRepo.relayFeed, feedSub.feedContentFilter, freshState
    ) { type, main, relay, contentFilter, fresh ->
        FreshFeedSwitch.shownFeed(type, main, relay, contentFilter, fresh.posts)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** OnlyFood posts hidden by the WoT filter since the last (re)load — for the empty-state notice. */
    val onlyFoodWotDropped: StateFlow<Int> = eventRepo.onlyFoodWotDropped

    val liveNowStreams: StateFlow<List<cooking.zap.app.repo.LiveStream>> = liveStreamRepo.liveStreams
        .map { streams ->
            // Show every discovered fresh live stream — requiring a recent
            // chatter hid streams whose kind-1311 chat lives on relays this
            // account doesn't read. Staleness is handled by the sidecar
            // freshness rule (event republished within the last hour), not by
            // chat activity; ingest applies the same rule.
            val now = System.currentTimeMillis() / 1000
            streams.values
                .filter { Nip53.isLiveNow(it.activity, now) }
                .sortedWith(
                    compareByDescending<cooking.zap.app.repo.LiveStream> { it.chatters.size }
                        .thenByDescending { it.lastChatAt }
                )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val newNoteCount: StateFlow<Int> = eventRepo.newNoteCount

    // -- New notes button visibility --
    private val settingsPrefs = app.getSharedPreferences("wisp_settings", Context.MODE_PRIVATE)
    private val _newNotesButtonHidden = MutableStateFlow(
        settingsPrefs.getBoolean("new_notes_button_hidden", false)
    )
    val newNotesButtonHidden: StateFlow<Boolean> = _newNotesButtonHidden

    fun hideNewNotesButton(permanent: Boolean) {
        _newNotesButtonHidden.value = true
        if (permanent) {
            settingsPrefs.edit().putBoolean("new_notes_button_hidden", true).apply()
        }
    }

    fun showNewNotesButton() {
        _newNotesButtonHidden.value = false
        settingsPrefs.edit().putBoolean("new_notes_button_hidden", false).apply()
    }

    // Apply the "Hide live streams" switch immediately: start or tear down
    // NIP-53 discovery without waiting for the next app launch.
    private val liveContentPrefListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == InterfacePreferences.KEY_LIVE_STREAMS_HIDDEN) {
                if (prefs.getBoolean(key, false)) startup.stopLiveDiscovery()
                else startup.startLiveDiscovery()
            }
        }

    init {
        settingsPrefs.registerOnSharedPreferenceChangeListener(liveContentPrefListener)
    }

    val initialLoadDone: StateFlow<Boolean> = feedSub.initialLoadDone
    val initLoadingState: StateFlow<InitLoadingState> = feedSub.initLoadingState
    val feedType: StateFlow<FeedType> = feedSub.feedType
    val selectedRelay: StateFlow<String?> = feedSub.selectedRelay
    val selectedRelaySet: StateFlow<RelaySet?> = feedSub.selectedRelaySet
    val isRefreshing: StateFlow<Boolean> = combine(feedSub.isRefreshing, freshState) { pool, fresh ->
        pool || fresh.isRefreshing
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val relayFeedStatus: StateFlow<RelayFeedStatus> = feedSub.relayFeedStatus
    val loadingScreenComplete: StateFlow<Boolean> = feedSub.loadingScreenComplete
    val trendingSort: StateFlow<TrendingSort> = feedSub.trendingSort
    val trendingTimeframe: StateFlow<TrendingTimeframe> = feedSub.trendingTimeframe
    val feedContentFilter: StateFlow<FeedContentFilter> = feedSub.feedContentFilter
    val selectedList: StateFlow<cooking.zap.app.nostr.FollowSet?> = listRepo.selectedList
    val zapInProgress: StateFlow<Set<String>> = socialActions.zapInProgress
    /** Relay count per re-broadcast; 0 means nothing was reachable. */
    val broadcastResult: SharedFlow<Int> = socialActions.broadcastResult
    val deletedOnPhone: SharedFlow<Unit> = socialActions.deletedOnPhone
    /** To a private reply, or to a message in a chat. */
    val privateReactionNotSent: Flow<Unit> =
        relayPool.whenInFront(merge(socialActions.privateReactionNotSent, dmRepo.reactionNotSent))
    val stayedInPantry: SharedFlow<Unit> = socialActions.stayedInPantry
    val zapSuccess: SharedFlow<String> = socialActions.zapSuccess
    val zapFailures: StateFlow<List<ZapFailure>> = socialActions.zapFailures
    val reactionSent: SharedFlow<Unit> = socialActions.reactionSent
    /** Rejected cold-cache bookmark writes (relay check inconclusive — nothing published). */
    val recipeBookmarkWriteErrors: SharedFlow<String> = recipeBookmarkRepo.writeErrors
    /** Why a change to one of the member's own lists wasn't saved. */
    val ownListMessages: SharedFlow<String> get() = ownLists.messages

    // Feed chrome auto-hide: the feed screen's scroll-direction detector
    // hides the top/bottom bars on scroll-down; WispNavHost always shows the
    // bottom bar on non-feed routes.
    private val _barsVisible = MutableStateFlow(true)
    val barsVisible: StateFlow<Boolean> = _barsVisible

    fun setBarsVisible(visible: Boolean) {
        _barsVisible.value = visible
    }

    /** The wallet's own result, so an invoice card can tell a refusal (already paid, expired) from any other failure. */
    suspend fun payInvoice(bolt11: String): Result<String> =
        activeWalletProvider.payInvoice(bolt11)

    private val sendZapAndReportAction: suspend (NostrEvent, Long) -> Result<Unit> =
        { event, amountMsats -> socialActions.sendZapAndReport(event, amountMsats) }

    /**
     * An invoice card's "Zap instead", or null until a wallet is configured —
     * the zap sheet's own gate, so the offer is not made with nothing to pay from.
     */
    val zapInsteadAction: (suspend (NostrEvent, Long) -> Result<Unit>)?
        get() = if (activeWalletProvider.hasConnection()) sendZapAndReportAction else null

    val pendingFirstFollow: StateFlow<String?> = socialActions.pendingFirstFollow
    val firstFollowCheckDone: StateFlow<Boolean> = socialActions.firstFollowCheckDone

    fun getUserPubkey(): String? = keyRepo.getPubkeyHex()
    fun resetNewNoteCount() = eventRepo.resetNewNoteCount()
    fun translateEvent(eventId: String, content: String) = translationRepo.translate(eventId, content)
    fun queueProfileFetch(pubkey: String) = metadataFetcher.queueProfileFetch(pubkey)
    fun forceProfileFetch(pubkey: String) = metadataFetcher.forceProfileFetch(pubkey)
    fun markLoadingComplete() = feedSub.markLoadingComplete()

    // -- Startup delegates --
    init {
        relayPool.messageSends.kept = WaitingMessages(
            EncryptedUnsentGroceryStore(getApplication<Application>(), file = "wisp_unsent_messages"),
        )
        dmRepo.onOwnRemoved = { ids -> ids.forEach(relayPool.messageSends::forget) }
        groupRepo.onOwnRemoved = { ids -> ids.forEach(relayPool.messageSends::forget) }
    }

    /** Shows the messages that still waited when the app was closed or another account came in. */
    private var restoringMessages: Job? = null

    fun initRelays() {
        interfacePrefs.reload(getUserPubkey())
        startup.initRelays()
        val me = getUserPubkey() ?: return
        restoringMessages = viewModelScope.launch(processingDispatcher) {
            launch { RoomMessages(relayPool, groupRepo).restore(me) }
            launch { PrivateMessages(relayPool, dmRepo, relayListRepo).restore(me) }
        }
    }

    /** What signing out would delete from this phone, for the member. Null when that's nothing. */
    suspend fun signOutWarning(): String? {
        val me = getUserPubkey() ?: return null
        restoringMessages?.join()
        return OwnLists.signOutMessage(relayPool.messageSends.unsent, ownLists.unsent(me))
    }

    fun resetForAccountSwitch() {
        relayPool.clearLoginAnswers()
        startup.resetForAccountSwitch()
        groupRepo.clear()
        // Again: a message that finished signing before the two above were cleared is in there too.
        relayPool.messageSends.clear()
        liveStreamRepo.clear()
        recipeBookmarkRepo.reset()
        groceryRepo.reset()
        plannerRepo.reset()
    }
    fun reloadForNewAccount() {
        // NIP-98 headers are identity assertions — never let a cached one
        // survive into the next account's session (audit B2).
        zapCookingApi.clearAuthCache()
        relayPool.loadLoginAnswers(getUserPubkey(), LoginAnswersFile.of(getApplication(), getUserPubkey()))
        accountSigner.keepFor(getUserPubkey())
        safetyPrefs.reload(getUserPubkey())
        interfacePrefs.reload(getUserPubkey())
        zapPrefs.reload(getUserPubkey())
        startup.reloadForNewAccount()
        groupRepo.reload(getUserPubkey())
        recipeBookmarkRepo.load(getUserPubkey())
        groceryRepo.resume()
        draftSender.resume()
    }

    /** Cache-first paint + relay refresh of the canonical recipe-bookmark list. */
    fun loadRecipeBookmarks() {
        recipeBookmarkRepo.paintFromCache()
        recipeBookmarkRepo.load()
    }

    /**
     * Toggle a recipe's bookmark in the canonical kind-30001 list by coordinate.
     * Resolves the event by id (recipe surfaces pass the recipe event id); a
     * no-op for non-recipe events or read-only accounts.
     */
    fun toggleRecipeBookmark(eventId: String) {
        val event = eventRepo.getEvent(eventId) ?: return
        // Off the Main dispatcher — toggle() reads ObjectBox and signs the event.
        viewModelScope.launch(processingDispatcher) { recipeBookmarkRepo.toggle(event) }
    }

    /**
     * Toggle a recipe's membership in a specific kind-30001 list (the list
     * chooser; multi-membership). Off the Main dispatcher for the same reason as
     * [toggleRecipeBookmark].
     */
    fun toggleRecipeInList(dTag: String, eventId: String) {
        val event = eventRepo.getEvent(eventId) ?: return
        viewModelScope.launch(processingDispatcher) { recipeBookmarkRepo.toggleRecipeInList(dTag, event) }
    }

    /** Create a new named collection from [title] and add [eventId]'s recipe to it. */
    fun createRecipeListAndSave(title: String, eventId: String) {
        val event = eventRepo.getEvent(eventId) ?: return
        viewModelScope.launch(processingDispatcher) { recipeBookmarkRepo.createList(title, seedEvent = event) }
    }

    /**
     * A14 PR 2 — one-time, one-shot background migration of legacy kind-10003
     * recipe bookmarks into the canonical kind-30001 list, so existing Android
     * bookmarks sync to web. Idempotent: guarded by a per-user persisted flag
     * (mirrors KeyRepository.migrateRemoveRemoteSigner). ADD-ONLY — the legacy
     * 10003 list is never mutated (PR 1's read-union dedups by coordinate, so no
     * double-display and no bookmark can be stranded).
     */
    fun migrateRecipeBookmarksIfNeeded() {
        val s = signer ?: return
        val prefs = getApplication<Application>().getSharedPreferences(
            "wisp_recipe_bookmark_migration_${s.pubkeyHex}", android.content.Context.MODE_PRIVATE
        )
        if (prefs.getBoolean("recipe_bookmarks_migrated_v1", false)) return
        viewModelScope.launch(processingDispatcher) {
            try {
                // Let a freshly-synced 10003 list land before reading legacy ids;
                // persisted ids (the common case) are already available.
                kotlinx.coroutines.delay(2_000)
                val legacyIds = bookmarkRepo.getBookmarkedIds()
                if (legacyIds.isNotEmpty()) {
                    val outcome = recipeBookmarkRepo.migrateLegacyBookmarks(legacyIds)
                    if (outcome.added.isNotEmpty()) {
                        Log.d("FeedVM", "Recipe bookmark migration: added ${outcome.added.size} canonical coordinate(s)")
                    }
                    // Don't burn the one-shot flag if relays were unreachable for
                    // un-cached ids — retry on a later launch so nothing is stranded.
                    if (!outcome.complete) {
                        Log.d("FeedVM", "Recipe bookmark migration incomplete (relays unreachable); will retry next launch")
                        return@launch
                    }
                }
                prefs.edit().putBoolean("recipe_bookmarks_migrated_v1", true).apply()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Leave the flag unset so the migration retries on a later launch.
                Log.w("FeedVM", "Recipe bookmark migration failed; will retry next launch", e)
            }
        }
    }
    /** Called after relay reconnect to re-subscribe notified group channels. */
    var onGroupReconnect: (() -> Unit)? = null
    fun onAppPause() {
        freshController.value?.backgrounded()
        startup.onAppPause()
    }
    fun onAppResume(pausedMs: Long) {
        // Forwarded whatever feed is selected, so Fresh always knows.
        freshController.value?.foregrounded()
        feedSub.movedToFreshLine.reopened(pausedMs)
        startup.onAppResume(pausedMs)
    }
    fun refreshRelays() = startup.refreshRelays()
    fun refreshDmsAndNotifications() = startup.refreshDmsAndNotifications()
    fun integrateExtendedNetwork() = startup.integrateExtendedNetwork()
    fun refreshNotifRepliesEtag() = startup.refreshNotifRepliesEtag()

    // -- Feed subscription delegates --
    fun setFeedType(type: FeedType) {
        feedSub.setFeedType(type)
        // Entering the Live Video feed re-kicks NIP-53 discovery (honors the
        // "Show live streams" switch — a no-op while it's off).
        if (type == FeedType.LIVE_VIDEO) startup.startLiveDiscovery()
    }
    fun setSelectedRelay(url: String) = feedSub.setSelectedRelay(url)
    /** Re-run NIP-53 discovery now (pull-to-refresh on the Live Video feed). */
    fun startLiveDiscovery() = startup.startLiveDiscovery()
    fun refreshFeed() {
        if (feedType.value == FeedType.FRESH) freshController.value?.refresh() else feedSub.refreshFeed()
    }
    fun retryRelayFeed() = feedSub.retryRelayFeed()
    fun loadMore() {
        if (feedType.value == FeedType.FRESH) freshController.value?.loadMore() else feedSub.loadMore()
    }
    fun onVisibleRangeChanged(first: Int, last: Int) = feedSub.onViewportChanged(first, last)
    fun setTrendingSort(sort: TrendingSort) = feedSub.setTrendingSort(sort)
    fun setTrendingTimeframe(timeframe: TrendingTimeframe) = feedSub.setTrendingTimeframe(timeframe)
    fun setFeedContentFilter(filter: FeedContentFilter) = feedSub.setFeedContentFilter(filter)
    fun pauseEngagement() = feedSub.pauseEngagement()
    fun resumeEngagement() = feedSub.resumeEngagement()

    // -- Relay info delegates --
    fun getRelayUrls(): List<String> = relayPool.getRelayUrls()
    fun getScoredRelays(): List<ScoredRelay> = relayScoreBoard.getScoredRelays()

    fun getRelayCoverageCounts(): Map<String, Int> {
        val counts = mutableMapOf<String, Int>()
        for ((url, count) in relayScoreBoard.getCoverageCounts()) {
            counts[url] = (counts[url] ?: 0) + count
        }
        for ((url, count) in extendedNetworkRepo.getCoverageCounts()) {
            counts[url] = (counts[url] ?: 0) + count
        }
        return counts
    }

    suspend fun probeRelay(input: String): String? {
        // If the caller already provided a full URL, try only that
        if (input.startsWith("ws://") || input.startsWith("wss://")) {
            return if (tryConnect(input)) input else null
        }
        // Bare domain — try wss:// first, fall back to ws://
        val wssUrl = "wss://$input"
        if (tryConnect(wssUrl)) return wssUrl
        val wsUrl = "ws://$input"
        if (tryConnect(wsUrl)) return wsUrl
        return null
    }

    private suspend fun tryConnect(url: String): Boolean {
        val client = HttpClientFactory.createRelayClient()
        val relay = Relay(RelayConfig(url, read = true, write = false), client)
        relay.autoReconnect = false
        return try {
            relay.connect()
            val connected = relay.awaitConnected(timeoutMs = 4_000L)
            relay.disconnect()
            connected
        } catch (e: Exception) {
            relay.disconnect()
            false
        }
    }

    // -- Social action delegates --
    fun toggleFollow(pubkey: String) = socialActions.toggleFollow(pubkey)
    fun confirmFirstFollow() = socialActions.confirmFirstFollow()
    fun dismissFirstFollow() = socialActions.dismissFirstFollow()
    fun blockUser(pubkey: String) = socialActions.blockUser(pubkey)
    fun unblockUser(pubkey: String) = socialActions.unblockUser(pubkey)
    fun updateMutedWords() = socialActions.updateMutedWords()
    fun sendRepost(event: NostrEvent) = socialActions.sendRepost(event)
    fun broadcastEvent(event: NostrEvent) = socialActions.broadcastEvent(event)
    fun sendReaction(event: NostrEvent, content: String = "+") = socialActions.toggleReaction(event, content)
    fun toggleReaction(event: NostrEvent, emoji: String) = socialActions.toggleReaction(event, emoji)
    fun sendZap(event: NostrEvent, amountMsats: Long, message: String = "", isAnonymous: Boolean = false, isPrivate: Boolean = false, extraRelayHints: List<String> = emptyList(), recipientOverride: String? = null, eventATag: String? = null) = socialActions.sendZap(event, amountMsats, message, isAnonymous, isPrivate, extraRelayHints, recipientOverride, eventATag)
    fun togglePin(eventId: String) = socialActions.togglePin(eventId)
    /** Set while Bites is on. Deleting a clip takes more than an ordinary post: see BiteDeletion. */
    var onDeleteBite: ((NostrEvent) -> Unit)? = null
    fun deleteEvent(eventId: String, kind: Int) {
        val bite = if (cooking.zap.app.bites.BiteRules.isClipKind(kind)) eventRepo.getEvent(eventId) else null
        val ask = onDeleteBite
        if (bite != null && ask != null) ask(bite) else socialActions.deleteEvent(eventId, kind)
    }
    fun followAll(pubkeys: Set<String>) = socialActions.followAll(pubkeys)
    fun muteThread(rootEventId: String) = socialActions.muteThread(rootEventId)
    fun publishPollVote(pollEventId: String, optionIds: List<String>) = socialActions.publishPollVote(pollEventId, optionIds)
    fun sendZapPollVote(pollEvent: NostrEvent, optionIndex: Int, amountMsats: Long, message: String = "", isAnonymous: Boolean = false) =
        socialActions.sendZapPollVote(pollEvent, optionIndex, amountMsats, message, isAnonymous)

    /** Publish a NIP-38 user status (kind 30315). Empty string clears the status. */
    fun publishUserStatus(status: String) {
        val pubkey = pubkeyHex ?: return
        // Optimistic local update so UI feels instant (before signer check so the
        // UI always responds, even if the signer is momentarily unavailable after
        // process-death recovery).
        eventRepo.setUserStatus(pubkey, status.ifBlank { null })
        val s = signer ?: return
        viewModelScope.launch {
            val tags = mutableListOf(listOf("d", "general"))
            val event = s.signEvent(kind = 30315, content = status, tags = tags)
            relayPool.sendToWriteRelays(ClientMessage.event(event))
            eventRepo.addEvent(event)
        }
    }

    // -- List CRUD delegates --
    fun createList(name: String, isPrivate: Boolean = false) = listCrud.createList(name, isPrivate)
    fun addToList(dTag: String, pubkey: String) = listCrud.addToList(dTag, pubkey)
    fun removeFromList(dTag: String, pubkey: String) = listCrud.removeFromList(dTag, pubkey)
    fun deleteList(dTag: String) = listCrud.deleteList(dTag)
    fun fetchUserLists(pubkey: String) = listCrud.fetchUserLists(pubkey)
    fun createBookmarkSet(name: String, isPrivate: Boolean = false) = listCrud.createBookmarkSet(name, isPrivate)
    fun addNoteToBookmarkSet(dTag: String, eventId: String) = listCrud.addNoteToBookmarkSet(dTag, eventId)
    fun removeNoteFromBookmarkSet(dTag: String, eventId: String) = listCrud.removeNoteFromBookmarkSet(dTag, eventId)
    fun deleteBookmarkSet(dTag: String) = listCrud.deleteBookmarkSet(dTag)
    fun fetchBookmarkSetEvents(dTag: String) = listCrud.fetchBookmarkSetEvents(dTag)

    fun fetchBookmarkEvents() = listCrud.fetchBookmarkEvents()

    fun toggleBookmark(eventId: String) = listCrud.changeBookmark(eventId, add = !bookmarkRepo.isBookmarked(eventId))

    fun removeBookmark(eventId: String) = listCrud.changeBookmark(eventId, add = false)

    /** Change one of the member's lists. [build] runs once their newest version is known. */
    private fun editOwn(kind: Int, dTag: String = "", build: suspend () -> Draft?) {
        val s = signer ?: return
        viewModelScope.launch { ownLists.edit(s, kind, dTag) { build() } }
    }
    fun createEmojiSet(name: String, emojis: List<cooking.zap.app.nostr.CustomEmoji>) = listCrud.createEmojiSet(name, emojis)
    fun updateEmojiSet(dTag: String, title: String, emojis: List<cooking.zap.app.nostr.CustomEmoji>) = listCrud.updateEmojiSet(dTag, title, emojis)
    fun deleteEmojiSet(dTag: String) = listCrud.deleteEmojiSet(dTag)
    fun publishUserEmojiList(emojis: List<cooking.zap.app.nostr.CustomEmoji>, setRefs: List<String>) = listCrud.publishUserEmojiList(emojis, setRefs)
    fun addSetToEmojiList(pubkey: String, dTag: String) = listCrud.addSetToEmojiList(pubkey, dTag)
    fun removeSetFromEmojiList(pubkey: String, dTag: String) = listCrud.removeSetFromEmojiList(pubkey, dTag)

    // -- Interest set CRUD delegates --
    fun followHashtag(tag: String, dTag: String) = listCrud.followHashtag(tag, dTag)
    fun followHashtags(tags: Set<String>, dTag: String, setTitle: String? = null) =
        listCrud.followHashtags(tags, dTag, setTitle)
    fun unfollowHashtag(tag: String, dTag: String) = listCrud.unfollowHashtag(tag, dTag)
    fun createInterestSet(name: String) = listCrud.createInterestSet(name)
    fun renameInterestSet(dTag: String, newName: String) = listCrud.renameInterestSet(dTag, newName)
    fun deleteInterestSet(dTag: String) = listCrud.deleteInterestSet(dTag)

    private val _interestSetsFetched = MutableStateFlow(false)
    val interestSetsFetched: StateFlow<Boolean> = _interestSetsFetched

    private val _hashtagPickerRequested = MutableStateFlow(false)
    val hashtagPickerRequested: StateFlow<Boolean> = _hashtagPickerRequested
    fun requestHashtagPicker() { _hashtagPickerRequested.value = true }
    fun clearHashtagPickerRequest() { _hashtagPickerRequested.value = false }

    /**
     * Fetch interest sets (kind 30015) from relays if none are cached locally.
     * Called when entering hashtag feed to ensure we have up-to-date data.
     */
    suspend fun fetchInterestSetsIfMissing() {
        if (interestRepo.sets.value.isNotEmpty()) {
            _interestSetsFetched.value = true
            return
        }
        val myPubkey = getUserPubkey() ?: run {
            _interestSetsFetched.value = true
            return
        }

        val subId = "interest_fetch_${myPubkey.take(8)}"
        val filter = Filter(
            kinds = listOf(Nip51.KIND_INTEREST_SET),
            authors = listOf(myPubkey),
            limit = 50
        )

        // Query own write (outbox) relays first, with fallback to all connected relays
        outboxRouter.subscribeToUserWriteRelays(subId, myPubkey, filter)
        // Also try indexer relays as safety net
        val reqMsg = ClientMessage.req(subId, filter)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
        }

        // Wait for events or timeout
        withTimeoutOrNull(4000L) {
            relayPool.relayEvents.first { it.subscriptionId == subId }
        }

        val closeMsg = ClientMessage.close(subId)
        relayPool.closeOnAllRelays(subId)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelay(url, closeMsg)
        }
        _interestSetsFetched.value = true
    }

    fun setSelectedList(followSet: cooking.zap.app.nostr.FollowSet) {
        listRepo.selectList(followSet)
    }

    // -- Relay set delegates --
    fun setSelectedRelaySet(relaySet: RelaySet) = feedSub.setSelectedRelaySet(relaySet)

    fun toggleFavoriteRelay(url: String) {
        val add = !relaySetRepo.isFavorite(url)
        val relay = url.trim().trimEnd('/')
        fun changed(now: List<String>) = if (add) (now + relay).distinct() else now - relay
        // An account that can't sign keeps its favorites on this phone.
        if (signer == null) return relaySetRepo.keepFavoritesHere(changed(relaySetRepo.favoriteRelays.value))
        editOwn(Nip51.KIND_FAVORITE_RELAYS) {
            val now = relaySetRepo.favoriteRelays.value
            val urls = changed(now)
            if (urls == now) null else Draft(Nip51.buildRelaySetTags(urls))
        }
    }

    /** [change] gets the newest version, or null when there's no such set. */
    private fun editRelaySet(dTag: String, change: (RelaySet?) -> RelaySet?) {
        fun current() = relaySetRepo.ownRelaySets.value.firstOrNull { it.dTag == dTag }
        if (signer == null) {
            change(current())?.let(relaySetRepo::keepSetHere)
            return
        }
        editOwn(Nip51.KIND_RELAY_SET, dTag) {
            val now = current()
            change(now)?.takeIf { it != now }?.let { Draft(Nip51.buildRelaySetNamedTags(dTag, it.relays, it.name)) }
        }
    }

    fun addRelayToSet(url: String, dTag: String) = editRelaySet(dTag) { it?.copy(relays = it.relays + url.trim().trimEnd('/')) }

    fun removeRelayFromSet(url: String, dTag: String) = editRelaySet(dTag) { it?.copy(relays = it.relays - url.trim().trimEnd('/')) }

    /** When they already have a set with this name, the relays are added to it. */
    fun createRelaySet(name: String, relays: Set<String> = emptySet()) {
        val pubkey = getUserPubkey() ?: return
        val dTag = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        val urls = relays.map { it.trim().trimEnd('/') }.filter { RelayConfig.isValidUrl(it) }
        editRelaySet(dTag) { existing ->
            val set = existing ?: RelaySet(pubkey, dTag, name, emptySet(), createdAt = 0)
            set.copy(relays = set.relays + urls)
        }
    }

    fun removeRelaySet(dTag: String) {
        relaySetRepo.removeRelaySet(dTag)
    }

    /**
     * Fetch DM relays (kind 10050) for a pubkey if not already cached.
     * Returns true if the pubkey has DM relays (from cache or fresh fetch).
     */
    suspend fun fetchDmRelaysIfMissing(pubkey: String): Boolean = socialActions.fetchDmRelaysIfMissing(pubkey)

    override fun onCleared() {
        super.onCleared()
        freshController.value?.close()
        nwcRepo.disconnect()
        sparkRepo.disconnect()
        relayPool.disconnectAll()
        notifRepo.shutdown()
    }
}
