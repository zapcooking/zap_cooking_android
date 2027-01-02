package cooking.zap.app

import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import cooking.zap.app.media.MediaNotCleanException
import cooking.zap.app.media.uploadErrorText
import cooking.zap.app.ui.component.UploadProblemDialog
import cooking.zap.app.ui.screen.BroadcastStatusBar
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrUriData
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.ProfileData
import cooking.zap.app.nostr.RelayHints
import cooking.zap.app.bites.BitePage
import cooking.zap.app.bites.BiteRules
import cooking.zap.app.bites.BitesWiring
import android.app.Activity
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.RemoteSigner
import cooking.zap.app.nostr.SignResult
import cooking.zap.app.nostr.SignerIntentBridge
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.SignUpExit
import cooking.zap.app.repo.SigningMode
import android.content.Context
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import cooking.zap.app.ui.component.GroceryDeleteStoppedDialog
import cooking.zap.app.ui.component.text
import cooking.zap.app.ui.component.DraftSavedPill
import cooking.zap.app.ui.component.HapticHelper
import cooking.zap.app.ui.component.NotifBlipSound
import cooking.zap.app.ui.component.BottomTab
import cooking.zap.app.ui.component.WispBottomBar
import cooking.zap.app.ui.component.WispDrawerContent
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import cooking.zap.app.ui.component.ZapDialog
import cooking.zap.app.ui.component.pendingEmojiReactCallback
import cooking.zap.app.ui.component.AuthApprovalDialog
import cooking.zap.app.ui.screen.BlossomServersScreen
import cooking.zap.app.ui.screen.AuthScreen
import cooking.zap.app.ui.screen.SplashScreen
import cooking.zap.app.ui.screen.ComposeScreen
import cooking.zap.app.ui.screen.LazarusScreen
import cooking.zap.app.ui.screen.ContactPickerScreen
import cooking.zap.app.ui.screen.DmConversationScreen
import cooking.zap.app.ui.screen.DmListScreen
import cooking.zap.app.ui.screen.WaitingItems
import cooking.zap.app.ui.screen.DraftsScreen
import cooking.zap.app.ui.screen.FeedScreen
import cooking.zap.app.ui.screen.ProfileEditScreen
import cooking.zap.app.ui.screen.RelayScreen
import cooking.zap.app.ui.screen.ThreadScreen
import cooking.zap.app.ui.screen.NotificationsScreen
import cooking.zap.app.ui.screen.AboutScreen
import cooking.zap.app.ui.screen.SafetyScreen
import cooking.zap.app.ui.screen.UserProfileScreen
import cooking.zap.app.ui.screen.ConsoleScreen
import cooking.zap.app.ui.screen.RelayHealthScreen
import cooking.zap.app.ui.screen.CustomEmojiScreen
import cooking.zap.app.ui.screen.SearchScreen
import cooking.zap.app.ui.screen.SocialGraphScreen
import cooking.zap.app.ui.screen.BookmarkSetScreen
import cooking.zap.app.ui.screen.ArticleScreen
import cooking.zap.app.ui.screen.VideoScreen
import cooking.zap.app.ui.screen.COOKING_CONTROLS_HEIGHT
import cooking.zap.app.ui.screen.CookingScreen
import cooking.zap.app.ui.screen.RecipeDetailScreen
import cooking.zap.app.ui.screen.RecipeComposeScreen
import cooking.zap.app.ui.screen.GroceryListDetailScreen
import cooking.zap.app.ui.screen.RecipeFeedScreen
import cooking.zap.app.ui.screen.RecipePackDetailScreen
import cooking.zap.app.ui.screen.RecipeTagFeedScreen
import cooking.zap.app.ui.screen.OnlyFoodFeedScreen
import cooking.zap.app.ui.screen.CheffyScreen
import cooking.zap.app.ui.screen.NourishExploreScreen
import cooking.zap.app.ui.screen.SousChefScreen
import cooking.zap.app.ui.screen.BookmarksScreen
import cooking.zap.app.ui.screen.HashtagFeedScreen
import cooking.zap.app.ui.screen.BackupKeyScreen
import cooking.zap.app.ui.screen.KeysScreen
import cooking.zap.app.ui.screen.ListScreen
import cooking.zap.app.ui.screen.LiveStreamScreen
import cooking.zap.app.ui.screen.ExistingUserOnboardingScreen
import cooking.zap.app.ui.screen.WatchOnlyOnboardingScreen
import cooking.zap.app.ui.screen.LoadingScreen
import cooking.zap.app.ui.screen.ListsHubScreen
import cooking.zap.app.ui.screen.InterfaceScreen
import cooking.zap.app.ui.screen.PowSettingsScreen
import cooking.zap.app.ui.screen.OnboardingScreen
import cooking.zap.app.ui.component.AddNoteToListDialog
import cooking.zap.app.ui.component.CrashReportDialog
import androidx.media3.exoplayer.ExoPlayer
import cooking.zap.app.ui.component.FloatingAudioPlayer
import cooking.zap.app.ui.component.FloatingVideoPlayer
import cooking.zap.app.ui.component.PipController
import cooking.zap.app.ui.component.FullScreenVideoPlayer
import cooking.zap.app.ui.component.FullScreenVideoState
import cooking.zap.app.ui.component.KeyBackupBanner
import cooking.zap.app.ui.component.NsecPasteWarningOverlay
import cooking.zap.app.ui.screen.OnboardingSuggestionsScreen
import cooking.zap.app.ui.screen.OnboardingTopicsScreen
import cooking.zap.app.ui.screen.OnboardingSaveRecipesScreen
import cooking.zap.app.ui.screen.OnboardingFirstPostScreen
import cooking.zap.app.ui.screen.RelayDetailScreen
import cooking.zap.app.ui.screen.WalletScreen
import cooking.zap.app.viewmodel.BlossomServersViewModel
import cooking.zap.app.viewmodel.ArticleViewModel
import cooking.zap.app.viewmodel.VideoViewModel
import cooking.zap.app.viewmodel.RecipeDetailViewModel
import cooking.zap.app.viewmodel.NourishExploreViewModel
import cooking.zap.app.viewmodel.RecipeComposeViewModel
import cooking.zap.app.viewmodel.RecipeFeedViewModel
import cooking.zap.app.viewmodel.CookbookViewModel
import cooking.zap.app.viewmodel.RecipePackDetailViewModel
import cooking.zap.app.viewmodel.RecipePacksViewModel
import cooking.zap.app.viewmodel.RecipeTagFeedViewModel
import cooking.zap.app.viewmodel.OnlyFoodFeedViewModel
import cooking.zap.app.viewmodel.CheffyViewModel
import cooking.zap.app.viewmodel.AboutViewModel
import cooking.zap.app.viewmodel.AlreadyOnPhone
import cooking.zap.app.viewmodel.SousChefViewModel
import cooking.zap.app.viewmodel.AuthViewModel
import cooking.zap.app.viewmodel.ComposeViewModel
import cooking.zap.app.viewmodel.DmConversationViewModel
import cooking.zap.app.viewmodel.DmListViewModel
import cooking.zap.app.viewmodel.FeedType
import cooking.zap.app.viewmodel.FeedViewModel
import cooking.zap.app.viewmodel.ProfileViewModel
import cooking.zap.app.viewmodel.RelayViewModel
import cooking.zap.app.viewmodel.ThreadViewModel
import cooking.zap.app.viewmodel.UserProfileViewModel
import cooking.zap.app.nostr.Nip88
import cooking.zap.app.nostr.Nip89
import cooking.zap.app.nostr.RecipeTagCatalog
import cooking.zap.app.viewmodel.NotificationFilter
import cooking.zap.app.viewmodel.NotificationsViewModel
import cooking.zap.app.viewmodel.ConsoleViewModel
import cooking.zap.app.viewmodel.RelayHealthViewModel
import cooking.zap.app.viewmodel.DraftsViewModel
import cooking.zap.app.viewmodel.LazarusViewModel
import cooking.zap.app.lazarus.LazarusLocalStores
import cooking.zap.app.viewmodel.SearchViewModel
import cooking.zap.app.viewmodel.HashtagFeedViewModel
import cooking.zap.app.viewmodel.OnboardingViewModel
import cooking.zap.app.viewmodel.PowStatus
import cooking.zap.app.viewmodel.SplashViewModel
import cooking.zap.app.viewmodel.LiveStreamViewModel
import cooking.zap.app.viewmodel.WalletViewModel
import cooking.zap.app.viewmodel.underWay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import androidx.compose.runtime.CompositionLocalProvider
import cooking.zap.app.ui.util.LocalCanSign
import cooking.zap.app.ui.component.CookingUtilitiesSheet
import cooking.zap.app.ui.component.FloatingTimerBar
import cooking.zap.app.ui.component.TimerCompletionOverlay
import cooking.zap.app.ui.component.groceryProblemText
import cooking.zap.app.viewmodel.CookingTimerViewModel
import cooking.zap.app.viewmodel.CookingViewModel
import android.widget.Toast

object Routes {
    const val SPLASH = "splash"
    const val AUTH = "auth"
    const val GOOGLE_AUTH = "google_auth"
    const val FEED = "feed"
    const val COMPOSE = "compose"
    const val RELAYS = "relays"
    const val PROFILE_EDIT = "profile/edit"
    const val USER_PROFILE = "profile/{pubkey}"
    const val THREAD = "thread/{eventId}?relays={relays}"
    const val DM_LIST = "dms"
    const val DM_CONVERSATION = "dm/{pubkey}"
    const val DM_CONVERSATION_GROUP = "dm/group/{conversationKey}"
    const val CONTACT_PICKER = "contact_picker"
    const val GROUP_ROOM = "group_room/{encodedRelay}/{groupId}?scrollTo={scrollTo}"
    const val GROUP_DETAIL = "group_detail/{encodedRelay}/{groupId}"
    const val REPORTS = "reports?groupId={groupId}"
    const val NOTIFICATIONS = "notifications"
    const val BLOSSOM_SERVERS = "blossom_servers"
    const val WALLET = "wallet"
    const val SAFETY = "safety"
    const val ABOUT = "about"
    const val LAZARUS = "lazarus_recovery"

    /**
     * The data recovery destination's declared pattern. `kind` is an optional
     * query argument that opens one kind directly (the profile's Restore opens
     * the follow list), so plain [LAZARUS] (the drawer's kind list) still
     * matches this destination.
     */
    const val LAZARUS_ROUTE = "lazarus_recovery?kind={kind}"

    fun lazarus(kind: Int): String = "lazarus_recovery?kind=$kind"
    const val SEARCH = "search"
    const val CONSOLE = "console"
    const val KEYS = "keys"
    const val LIST_DETAIL = "list/{pubkey}/{dTag}"
    const val LISTS_HUB = "lists"
    const val BOOKMARKS = "bookmarks"
    const val BOOKMARK_SET_DETAIL = "bookmark_set/{pubkey}/{dTag}"
    const val LOADING = "loading"
    const val BACKUP_KEY = "backup_key?reprompt={reprompt}"
    const val ONBOARDING_PROFILE = "onboarding/profile"
    const val ONBOARDING_SUGGESTIONS = "onboarding/suggestions"
    const val ONBOARDING_TOPICS = "onboarding/topics"
    const val ONBOARDING_SAVE_RECIPES = "onboarding/save-recipes"
    const val ONBOARDING_FIRST_POST = "onboarding/first-post"
    const val RELAY_DETAIL = "relay_detail/{relayUrl}"
    const val CUSTOM_EMOJIS = "custom_emojis"
    const val HASHTAG_FEED = "hashtag/{tag}"
    const val HASHTAG_SET_FEED = "hashtag_set/{name}/{tags}"
    const val EXISTING_USER_ONBOARDING = "onboarding/existing"
    const val WATCH_ONLY_ONBOARDING = "onboarding/watch-only"
    const val DRAFTS = "drafts"
    const val SOCIAL_GRAPH = "social_graph"
    const val POW_SETTINGS = "pow_settings"
    const val INTERFACE_SETTINGS = "interface_settings"
    const val RELAY_HEALTH = "relay_health"
    const val ARTICLE = "article/{kind}/{author}/{dTag}?relayHint={relayHint}"
    const val VIDEO = "video/{kind}/{author}/{dTag}?relayHint={relayHint}"
    const val LIVE_STREAM = "live_stream/{hostPubkey}/{dTag}?relayHint={relayHint}"
    const val RECIPE_DETAIL = "recipe/{author}/{dTag}"
    /** Only ever opened from [RECIPE_DETAIL], whose page holds the session. */
    const val COOKING = "cooking"
    const val RECIPE_PACK_DETAIL = "recipe_pack/{author}/{dTag}"
    const val RECIPE_COLLECTION = "recipe_collection/{dTag}"
    const val GROCERY_LIST = "grocery_list/{listId}"
    const val RECIPE_TAG_FEED = "recipe_tag/{tag}"
    const val RECIPES = "recipes"
    const val NOURISH = "nourish"
    const val ONLY_FOOD = "onlyfood"
    const val MEMORIES = "memories"
    const val BITES = "bites"
    const val SOUS_CHEF = "souschef"
    const val RECIPE_COMPOSE = "recipe_compose"

    /**
     * The compose destination's declared pattern. `editEventId` is an optional
     * query argument, so plain [RECIPE_COMPOSE] still matches this destination
     * and every existing "create a recipe" entry point is unchanged.
     *
     * It carries the **event id**, not the `(author, d-tag)` coordinate, so the
     * editor loads exactly the version the member was looking at. A coordinate
     * would be re-resolved a frame later and could pick a different version —
     * and "edit" is the one action where showing a different version than the
     * one tapped means editing on top of something the member never read.
     */
    const val RECIPE_COMPOSE_ROUTE = "recipe_compose?editEventId={editEventId}"
    const val ARG_EDIT_EVENT_ID = "editEventId"

    /** Build a compose route that opens [eventId] for editing. */
    fun recipeEdit(eventId: String): String = "recipe_compose?editEventId=$eventId"
    const val CHEFFY = "cheffy"

    /**
     * Build a recipe-detail route, URL-encoding the d-tag. Recipe kind is the
     * constant 30023, so the route carries only author + d-tag. Real recipe
     * d-tags contain `(`, `)`, and even `/` (e.g.
     * "mai-tai-barcadi-(german/-deutsch)") — an un-encoded d-tag would break
     * the NavController path. See [encodePathArg] for how it is read back.
     */
    fun recipe(author: String, dTag: String): String =
        "recipe/$author/${encodePathArg(dTag)}"

    /** A post opened by its link, with the relays the link names. */
    fun thread(eventId: String, relays: List<String>): String =
        if (relays.isEmpty()) "thread/$eventId"
        else "thread/$eventId?relays=${encodePathArg(relays.joinToString(","))}"

    /**
     * Encode a value for one path segment. Navigation decodes path arguments
     * itself (`Uri.decode`), so the destination must use the argument as is:
     * decoding it again turns `+` into a space and throws on a bare `%`
     * ("…-100%-beef"). `Uri.decode` leaves `+` alone, so a space goes as `%20`.
     */
    private fun encodePathArg(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** Build a recipe-pack detail route (stubbed in PR A, implemented in PR B). */
    fun recipePack(author: String, dTag: String): String =
        "recipe_pack/$author/${java.net.URLEncoder.encode(dTag, "UTF-8")}"

    /** Build a cookbook-collection detail route (the user's own kind-30001 list). */
    fun recipeCollection(dTag: String): String =
        "recipe_collection/${java.net.URLEncoder.encode(dTag, "UTF-8")}"

    /** Build a grocery-list detail route (the user's own encrypted 30078 list). */
    fun groceryList(listId: String): String =
        "grocery_list/${java.net.URLEncoder.encode(listId, "UTF-8")}"

    /** Build a recipe-by-tag feed route, URL-encoding the slug-like tag. */
    fun recipeTag(tag: String): String =
        "recipe_tag/${java.net.URLEncoder.encode(tag.trim().lowercase(), "UTF-8")}"

    /**
     * The article route (kind 30023 long-form). A link doesn't say whether it
     * leads to a recipe, so this screen loads the event and hands a recipe over
     * to [recipe]. `relayHint` is the relay the link names, where the event may
     * be when ours don't have it.
     */
    fun article(kind: Int, author: String, dTag: String, relayHint: String? = null): String {
        val route = "article/$kind/$author/${encodePathArg(dTag)}"
        return if (relayHint != null) "$route?relayHint=${encodePathArg(relayHint)}" else route
    }

    /**
     * Build the video reader route (NIP-71, kinds 21/22/34235/34236), URL-encoding
     * the d-tag — diVine video d-tags are content hashes, but the encoding keeps
     * any shape of d-tag from breaking the NavController path (same reason as
     * [article]). `relayHint` carries the naddr's hinted relay (optional query
     * argument, like [LIVE_STREAM]) so a cold cache can find the video where
     * only the hint has it.
     */
    fun video(kind: Int, author: String, dTag: String, relayHint: String? = null): String {
        val route = "video/$kind/$author/${java.net.URLEncoder.encode(dTag, "UTF-8")}"
        return if (relayHint != null) {
            "$route?relayHint=${java.net.URLEncoder.encode(relayHint, "UTF-8")}"
        } else route
    }

    /**
     * Build the key-backup route. `reprompt=false` (creation flow) advances to
     * onboarding on dismiss; `reprompt=true` (banner / cold-launch nudge) sits on
     * top of the feed and pops back to it.
     */
    fun backupKey(reprompt: Boolean): String = "backup_key?reprompt=$reprompt"
}

/**
 * Open an addressable 30023 event as a **recipe** if it carries the recipe
 * tag, otherwise as a plain article. Detection reads the already-cached
 * event ([EventRepository.findAddressableEvent]) — in a feed tap the event is
 * normally present. **Cache-miss guard:** if the event was evicted between
 * render and tap (or it simply isn't a recipe), fall back to the article
 * route — never route to a recipe screen with no event behind it.
 */
fun NavController.openArticleOrRecipe(
    eventRepo: cooking.zap.app.repo.EventRepository,
    kind: Int,
    author: String,
    dTag: String,
) {
    val event = eventRepo.findAddressableEvent(kind, author, dTag)
    if (event != null && cooking.zap.app.nostr.RecipeParser.isRecipe(event)) {
        navigate(Routes.recipe(author, dTag))
    } else {
        navigate(Routes.article(kind, author, dTag))
    }
}

/**
 * Returns true when the given pubkey's profile has a non-blank lightning address (lud16).
 * Falls back to true so the ZapDialog opens and shows the error naturally.
 */
private fun zapRecipientHasLud16(vm: cooking.zap.app.viewmodel.FeedViewModel, pubkey: String): Boolean =
    vm.profileRepo.get(pubkey)?.lud16?.isNotBlank() ?: true

/**
 * Map a decoded NIP-19 entity to a navigation route, or null if there is no
 * route for it (e.g. an addressable event whose kind we don't render).
 */
fun NostrUriData.toRoute(): String? = when (this) {
    is NostrUriData.ProfileRef -> "profile/$pubkey"
    is NostrUriData.NoteRef -> Routes.thread(eventId, relays)
    is NostrUriData.AddressRef ->
        when {
            kind == 30023 && author != null ->
                Routes.article(kind, author, dTag, relays.firstNotNullOfOrNull { RelayHints.sanitizeOrNull(it) })
            kind != null && Nip71.isVideoKind(kind) && author != null ->
                Routes.video(kind, author, dTag, relays.firstOrNull())
            else -> null
        }
}

/**
 * Where the app opens, from the Open-on Interface setting (Feed by default;
 * Recipes stays a tap away). Read at each landing, never reactive: changing
 * the setting applies on the next launch or login, never mid-session.
 */
fun startupLandingRoute(context: Context): String =
    when (InterfacePreferences(context).getStartupTab()) {
        InterfacePreferences.StartupTab.RECIPES -> Routes.RECIPES
        InterfacePreferences.StartupTab.FEED -> Routes.FEED
    }

/** Search is a tab, or with Bites as a tab, a screen on top of the one the cook is on. */
private fun NavController.openSearch(tab: String) = navigate(Routes.SEARCH) {
    if (!FeatureFlags.BITES_TAB_ENABLED) {
        popUpTo(tab) { saveState = true }
        restoreState = true
    }
    launchSingleTop = true
}

/** Every "More Bites". What the cook came from stays underneath, so Back returns to it. */
private fun NavController.openBites() {
    if (FeatureFlags.BITES_TAB_ENABLED && popBackStack(Routes.BITES, inclusive = false)) return
    navigate(Routes.BITES) { launchSingleTop = true }
}

/**
 * Whether the tab was still open underneath, and is on screen again as the cook left it. Only
 * around Bites and Search: from any other screen, tapping a tab opens it anew, as always.
 */
private fun NavController.backToTab(tab: String, from: String?): Boolean =
    FeatureFlags.BITES_TAB_ENABLED &&
        (tab == Routes.BITES || from == Routes.BITES || from == Routes.SEARCH) &&
        popBackStack(tab, inclusive = false)

/** Whether a link may be opened on top of [currentRoute]. Until the app has [loaded], it's about to go to the loading screen. */
internal fun canOpenLink(currentRoute: String?, nonAppRoutes: Set<String>, loaded: Boolean): Boolean =
    loaded && currentRoute != null && currentRoute !in nonAppRoutes

@Composable
fun WispNavHost(
    deepLinkUri: String? = null,
    onDeepLinkConsumed: () -> Unit = {},
    isDarkTheme: Boolean = true,
    onToggleTheme: () -> Unit = {},
    accentColor: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color(0xFFFF5722),
    isLargeText: Boolean = false,
    onInterfaceChanged: () -> Unit = {}
) {
    val navController = rememberNavController()
    val authViewModel: AuthViewModel = viewModel()
    val feedViewModel: FeedViewModel = viewModel()
    val composeViewModel: ComposeViewModel = viewModel()
    val relayViewModel: RelayViewModel = viewModel()
    val profileViewModel: ProfileViewModel = viewModel()
    val dmListViewModel: DmListViewModel = viewModel()
    val groupListViewModel: cooking.zap.app.viewmodel.GroupListViewModel = viewModel()
    val blossomServersViewModel: BlossomServersViewModel = viewModel()
    val appContentResolver = LocalContext.current.contentResolver
    val walletViewModel: WalletViewModel = viewModel(
        factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                return WalletViewModel(
                    feedViewModel.nwcRepo,
                    feedViewModel.sparkRepo,
                    feedViewModel.walletModeRepo,
                    feedViewModel.eventRepo,
                    feedViewModel.relayPool,
                    feedViewModel.keyRepo,
                    contentResolver = appContentResolver,
                    ownLists = feedViewModel.ownLists,
                ) as T
            }
        }
    )
    val notificationsViewModel: NotificationsViewModel = viewModel()
    val draftsViewModel: DraftsViewModel = viewModel()
    val searchViewModel: SearchViewModel = viewModel()
    val consoleViewModel: ConsoleViewModel = viewModel()
    val relayHealthViewModel: RelayHealthViewModel = viewModel()
    val onboardingViewModel: OnboardingViewModel = viewModel()
    val topicOnboardingViewModel: cooking.zap.app.viewmodel.TopicOnboardingViewModel = viewModel()
    val recipeOnboardingViewModel: cooking.zap.app.viewmodel.RecipeOnboardingViewModel = viewModel()
    val splashViewModel: SplashViewModel = viewModel()
    val cookingTimerViewModel: CookingTimerViewModel = viewModel()

    relayViewModel.relayPool = feedViewModel.relayPool
    relayViewModel.ownLists = feedViewModel.ownLists
    blossomServersViewModel.ownLists = feedViewModel.ownLists
    profileViewModel.ownLists = feedViewModel.ownLists

    // Signer for the active account — reactive on login/logout/account-switch.
    val context = LocalContext.current
    val signingMode by authViewModel.signingModeFlow.collectAsState()
    val npub by authViewModel.npub.collectAsState()
    val activeSigner = remember(signingMode, npub) {
        when (signingMode) {
            SigningMode.LOCAL -> {
                authViewModel.keyRepo.getKeypair()?.let { LocalSigner(it.privkey, it.pubkey) }
            }
            SigningMode.REMOTE -> {
                val pubkeyHex = authViewModel.keyRepo.getPubkeyHex()
                val pkg = authViewModel.keyRepo.getSignerPackage()
                if (pubkeyHex != null && pkg != null) RemoteSigner(pubkeyHex, context.contentResolver, pkg)
                else null
            }
            SigningMode.READ_ONLY -> null
            null -> null
        }
    }

    // NIP-55 intent-based signing fallback — launches signer UI when ContentResolver fails
    val pendingSignRequest by SignerIntentBridge.pendingRequest.collectAsState()
    pendingSignRequest?.let { request ->
        // Every question has a launcher of its own.
        key(request.id) {
            val signerLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { activityResult ->
                if (activityResult.resultCode == Activity.RESULT_OK) {
                    val data = activityResult.data
                    val signature = data?.getStringExtra("signature") ?: data?.getStringExtra("result") ?: ""
                    val event = data?.getStringExtra("event")
                    if (signature.isNotEmpty() || !event.isNullOrBlank()) {
                        request.answer(SignResult.Success(signature, event))
                    } else {
                        request.answer(SignResult.Rejected)
                    }
                } else {
                    request.answer(SignResult.Cancelled)
                }
            }
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            LaunchedEffect(lifecycle) {
                val inFront = lifecycle.currentStateFlow.map { it == Lifecycle.State.RESUMED }
                inFront.first { it }
                // Once per question: a new copy of this screen gets the answer of the page that's open.
                val openedHere = request.open()
                if (openedHere) {
                    try {
                        signerLauncher.launch(request.intent)
                    } catch (_: android.content.ActivityNotFoundException) {
                        request.answer(SignResult.Cancelled) // The signer app was removed
                    }
                }
                request.cancelWhenPageIsGone(inFront, openedHere)
            }
        }
    }

    // Push signer into FeedViewModel when it becomes available
    LaunchedEffect(activeSigner) {
        activeSigner?.let { feedViewModel.setSigner(it) }
    }

    // With the composer's text, not in this screen, which Android may rebuild.
    var replyTarget by composeViewModel.answered::replyTo
    var quoteTarget by composeViewModel.answered::quoteTo
    var scrollToTopTrigger by remember { mutableStateOf(0) }
    var addToListEventId by remember { mutableStateOf<String?>(null) }

    // Multi-account state
    val accounts by authViewModel.accountsFlow.collectAsState()
    var groupListInitKey by rememberSaveable { mutableStateOf(0) }

    // Cheffy Note Photo Review target — one sheet hosted below the NavHost
    // serves every wired trigger surface. Null = closed. Declared here so
    // the account-switch handlers can end the session (audit S1): a
    // note-review session is identity-bound (its poll, payment, and draft
    // jobs capture the signer) and must never survive a switch.
    var noteReviewTarget by remember { mutableStateOf<NostrEvent?>(null) }
    val noteReviewViewModel: cooking.zap.app.viewmodel.NoteReviewViewModel = viewModel()

    // Every way into an account ends here. The groups start again for that account, once its list is loaded.
    val reloadForNewAccount: () -> Unit = {
        feedViewModel.reloadForNewAccount()
        groupListViewModel.reset()
        groupListInitKey++
    }

    // Everything that has to stop before the active account changes…
    val beforeAccountChange: () -> Unit = {
        // End any note-review session BEFORE identity changes — no
        // mixed-identity poll/payment/draft may survive (audit S1).
        noteReviewViewModel.onSheetClosed()
        noteReviewTarget = null
        // First: a change to a room that is under way must not end up in the next account's rooms.
        groupListViewModel.reset()
        feedViewModel.clearSigner()
        feedViewModel.resetForAccountSwitch()
        walletViewModel.suspendForAccountSwitch()  // disconnect only, preserve credentials
    }
    // …and everything that has to load once it has.
    val afterAccountChange: () -> Unit = {
        reloadForNewAccount()
        relayViewModel.reload()
        blossomServersViewModel.reload()
        composeViewModel.reloadBlossomRepo()
        walletViewModel.refreshState()
        // initRelays() is called by the LOADING composable's LaunchedEffect
        navController.navigate(Routes.LOADING) {
            popUpTo(0) { inclusive = true }
        }
    }

    val onSwitchAccount: (String) -> Unit = { pubkeyHex ->
        beforeAccountChange()
        authViewModel.switchAccount(pubkeyHex)
        afterAccountChange()
    }

    LaunchedEffect(Unit) {
        authViewModel.alreadyOnPhone.collect { kept ->
            val message = when (kept) {
                AlreadyOnPhone.SWITCHED -> R.string.auth_already_on_phone
                AlreadyOnPhone.KEY_USED_INSTEAD_OF_SIGNER -> R.string.auth_already_on_phone_signer
            }
            Toast.makeText(context, context.getString(message), Toast.LENGTH_LONG).show()
        }
    }

    val onAddAccount: () -> Unit = {
        noteReviewViewModel.onSheetClosed()
        noteReviewTarget = null
        authViewModel.previousAccountPubkey = authViewModel.keyRepo.getPubkeyHex()
        authViewModel.isAddingAccount = true
        // First, as in beforeAccountChange.
        groupListViewModel.reset()
        feedViewModel.resetForAccountSwitch()
        walletViewModel.suspendForAccountSwitch()  // disconnect only, preserve credentials
        navController.navigate(Routes.SPLASH) {
            popUpTo(0) { inclusive = true }
        }
    }

    val startDestination = rememberSaveable {
        when {
            !authViewModel.isLoggedIn -> Routes.SPLASH
            !authViewModel.keyRepo.isOnboardingComplete() -> Routes.ONBOARDING_PROFILE
            else -> Routes.LOADING
        }
    }

    // Initialize relays when logged in and onboarding is complete
    if (authViewModel.isLoggedIn && startDestination == Routes.LOADING) {
        LaunchedEffect(Unit) {
            feedViewModel.initRelays()
        }
    }

    // App lifecycle observer — handles relay pause/resume regardless of which screen is active.
    // Previously lived in FeedScreen's DisposableEffect, which meant pauses/resumes on
    // Notifications, DMs, or any other screen were silently ignored.
    val activity = LocalContext.current as ComponentActivity
    DisposableEffect(activity) {
        var pausedAt = 0L
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    pausedAt = System.currentTimeMillis()
                    feedViewModel.onAppPause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (pausedAt > 0L) {
                        val pausedMs = System.currentTimeMillis() - pausedAt
                        pausedAt = 0L
                        feedViewModel.onAppResume(pausedMs)
                    }
                }
                else -> {}
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }

    // Initialize compose viewmodel with shared repos
    LaunchedEffect(Unit) {
        composeViewModel.init(
            feedViewModel.profileRepo,
            feedViewModel.contactRepo,
            feedViewModel.relayPool,
            feedViewModel.eventRepo,
            feedViewModel.eventPersistence,
            feedViewModel.dmRepo,
            feedViewModel.relayListRepo
        )
    }

    // Initialize DM list viewmodel with shared repo
    LaunchedEffect(Unit) {
        dmListViewModel.init(feedViewModel.dmRepo)
    }

    // Initialize group list viewmodel with shared repo; key changes on account switch to re-init
    LaunchedEffect(groupListInitKey) {
        feedViewModel.onGroupReconnect = { groupListViewModel.resubscribeNotifiedGroups() }
        groupListViewModel.init(feedViewModel.groupRepo, feedViewModel.relayPool, feedViewModel.eventRepo,
            feedViewModel.notifRepo, feedViewModel.getUserPubkey(), feedViewModel.ownLists)
    }

    // Initialize notifications viewmodel with shared repos
    LaunchedEffect(Unit) {
        notificationsViewModel.init(
            feedViewModel.notifRepo, feedViewModel.eventRepo, feedViewModel.contactRepo,
            feedViewModel.dmRepo, feedViewModel.relayPool, feedViewModel.relayListRepo,
            feedViewModel.powPrefs, feedViewModel.profileRepo, feedViewModel.eventPersistence
        )
    }

    // Resolve deep link URI to a navigation route
    val deepLinkRoute = remember(deepLinkUri) {
        val uri = deepLinkUri ?: return@remember null
        Nip19.decodeNostrUri(uri)?.toRoute()
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    // From the route, not the wallet's own screen: that stays a moment longer, while it moves away.
    SideEffect { walletViewModel.isOnScreen = currentRoute == Routes.WALLET }

    // Active key-backup re-prompt: once per process, when we first land on the feed and
    // the deferred reminder is due (1st skip → next launch, then backing off), re-show
    // the backup screen on top of the feed. The passive banner handles ongoing nudging.
    var launchRepromptHandled by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(currentRoute) {
        if (!launchRepromptHandled && currentRoute == Routes.FEED) {
            launchRepromptHandled = true
            if (authViewModel.isLoggedIn && authViewModel.shouldRepromptKeyBackup()) {
                navController.navigate(Routes.backupKey(reprompt = true))
            }
        }
    }

    val nonAppRoutes = setOf(Routes.SPLASH, Routes.AUTH, Routes.GOOGLE_AUTH, Routes.LOADING, Routes.BACKUP_KEY, Routes.ONBOARDING_PROFILE, Routes.ONBOARDING_SUGGESTIONS, Routes.ONBOARDING_TOPICS, Routes.ONBOARDING_SAVE_RECIPES, Routes.ONBOARDING_FIRST_POST, Routes.EXISTING_USER_ONBOARDING, Routes.WATCH_ONLY_ONBOARDING)
    val hideBottomBarRoutes = nonAppRoutes + Routes.DM_CONVERSATION + Routes.DM_CONVERSATION_GROUP + Routes.CONTACT_PICKER + Routes.GROUP_ROOM + Routes.GROUP_DETAIL + Routes.REPORTS + Routes.LIVE_STREAM + Routes.COOKING
    val socialGraphDiscoveryState by feedViewModel.extendedNetworkRepo.discoveryState.collectAsState()
    val socialGraphComputing = currentRoute == Routes.SOCIAL_GRAPH && (
        socialGraphDiscoveryState is cooking.zap.app.repo.DiscoveryState.FetchingFollowLists ||
        socialGraphDiscoveryState is cooking.zap.app.repo.DiscoveryState.BuildingGraph ||
        socialGraphDiscoveryState is cooking.zap.app.repo.DiscoveryState.ComputingNetwork ||
        socialGraphDiscoveryState is cooking.zap.app.repo.DiscoveryState.Filtering ||
        socialGraphDiscoveryState is cooking.zap.app.repo.DiscoveryState.FetchingRelayLists)
    // Hide the bottom nav while the composer's keyboard is open — otherwise its
    // reserved height sits as dead space between the Publish button and the keyboard.
    // The `imeOpen` derivedStateOf absorbs per-frame inset changes so only the flip
    // (open⇄closed) recomposes, and it's scoped to the compose route so no other
    // screen's footer is affected.
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeOpen by remember(imeInsets, density) { derivedStateOf { imeInsets.getBottom(density) > 0 } }
    val hideBarForComposerKeyboard = currentRoute == Routes.COMPOSE && imeOpen
    val showBottomBar by remember(currentRoute, socialGraphComputing, hideBarForComposerKeyboard) {
        derivedStateOf {
            currentRoute != null && currentRoute !in hideBottomBarRoutes &&
                !socialGraphComputing && !hideBarForComposerKeyboard
        }
    }

    // After process death, Navigation restores the last screen but the ViewModel
    // is fresh (no relay connections, empty feed). Redirect to LOADING to re-fetch.
    val loadingComplete by feedViewModel.loadingScreenComplete.collectAsState()
    // A link that arrives while the app is open. During sign-in, loading and key backup it waits for the first app screen.
    val linkCanOpen = canOpenLink(currentRoute, nonAppRoutes, loadingComplete)
    LaunchedEffect(deepLinkUri, linkCanOpen) {
        val route = deepLinkRoute ?: return@LaunchedEffect
        if (!linkCanOpen || !authViewModel.isLoggedIn) return@LaunchedEffect
        onDeepLinkConsumed()
        navController.navigate(route)
    }
    if (currentRoute != null && currentRoute !in nonAppRoutes && !loadingComplete) {
        LaunchedEffect(Unit) {
            feedViewModel.initRelays()
            navController.navigate(Routes.LOADING) {
                popUpTo(0) { inclusive = true }
            }
        }
    }

    val newNoteCount by feedViewModel.newNoteCount.collectAsState()
    val hasUnreadDms by dmListViewModel.hasUnreadDms.collectAsState()
    val hasUnreadNotifications by notificationsViewModel.hasUnread.collectAsState()

    var isZapAnimating by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        notificationsViewModel.zapReceived.collect {
            isZapAnimating = true
            kotlinx.coroutines.delay(900)
            isZapAnimating = false
        }
    }

    var isReplyAnimating by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        notificationsViewModel.replyReceived.collect {
            if (NotificationFilter.REPLIES in notificationsViewModel.enabledTypes.value) {
                isReplyAnimating = true
                kotlinx.coroutines.delay(1000)
                isReplyAnimating = false
            }
        }
    }

    val notifSoundPrefs = remember { cooking.zap.app.repo.NotificationSoundPreferences.get(context) }
    val notifSoundEnabled by notifSoundPrefs.soundsEnabled.collectAsState()
    val notifSoundName by notifSoundPrefs.activitySound.collectAsState()
    val notifBlipSound = remember(notifSoundName) { NotifBlipSound(context, notifSoundName) }
    DisposableEffect(notifSoundName) {
        onDispose { notifBlipSound.release() }
    }
    LaunchedEffect(Unit) { HapticHelper.init(context) }
    val currentNotifSoundEnabled by rememberUpdatedState(notifSoundEnabled)
    LaunchedEffect(Unit) {
        notificationsViewModel.notifReceived.collect { kind ->
            if (!currentNotifSoundEnabled) return@collect
            val enabled = notificationsViewModel.enabledTypes.value
            val filter = when (kind) {
                7 -> NotificationFilter.REACTIONS
                6, 16 -> NotificationFilter.REPOSTS
                1 -> NotificationFilter.MENTIONS
                Nip88.KIND_POLL_RESPONSE -> NotificationFilter.VOTES
                else -> null
            }
            if (filter == null || filter in enabled) {
                notifBlipSound.play()
                HapticHelper.blip()
            }
        }
    }
    LaunchedEffect(Unit) {
        notificationsViewModel.zapReceived.collect {
            if (currentNotifSoundEnabled && NotificationFilter.ZAPS in notificationsViewModel.enabledTypes.value) {
                HapticHelper.zapBuzz()
            }
        }
    }
    LaunchedEffect(Unit) {
        notificationsViewModel.replyReceived.collect {
            if (currentNotifSoundEnabled && NotificationFilter.REPLIES in notificationsViewModel.enabledTypes.value) {
                HapticHelper.pulse()
            }
        }
    }
    LaunchedEffect(Unit) {
        notificationsViewModel.dmReceived.collect {
            if (NotificationFilter.DMS in notificationsViewModel.enabledTypes.value) {
                isReplyAnimating = true
                kotlinx.coroutines.delay(1000)
                isReplyAnimating = false
            }
            if (currentNotifSoundEnabled && NotificationFilter.DMS in notificationsViewModel.enabledTypes.value) {
                HapticHelper.pulse()
            }
        }
    }
    // Open private items the signer app allows without asking
    val pendingDmCount by feedViewModel.dmRepo.pendingDecryptCount.collectAsState()
    LaunchedEffect(pendingDmCount, activeSigner) {
        if (pendingDmCount > 0) {
            activeSigner?.let { feedViewModel.openPrivateItems(it) }
        }
    }
    LaunchedEffect(Unit) {
        feedViewModel.reactionSent.collect { HapticHelper.blip() }
    }
    // A payment that ended after its own wallet page was left.
    LaunchedEffect(Unit) {
        walletViewModel.resultsElsewhere.collect { message ->
            Toast.makeText(context, context.getString(message), Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(Unit) {
        feedViewModel.zapSuccess.collect { HapticHelper.zapBuzz() }
    }
    // One app-wide collector: Broadcast is offered from every note surface, so
    // toasting here beats repeating it in each screen.
    LaunchedEffect(Unit) {
        feedViewModel.broadcastResult.collect { relayCount ->
            val text = if (relayCount > 0) {
                context.resources.getQuantityString(
                    R.plurals.broadcast_sent_to_relays, relayCount, relayCount
                )
            } else {
                context.getString(R.string.broadcast_failed)
            }
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(Unit) {
        feedViewModel.privateReactionNotSent.collect {
            Toast.makeText(context, context.getString(R.string.msg_private_reaction_not_sent), Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(Unit) {
        feedViewModel.stayedInPantry.collect {
            Toast.makeText(context, context.getString(R.string.msg_pantry_post_stays), Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(Unit) {
        feedViewModel.deletedOnPhone.collect {
            Toast.makeText(context, context.getString(R.string.msg_deleted_on_phone), Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(Unit) {
        var fired = false
        feedViewModel.relayPool.broadcastState.collect { state ->
            if (state != null && state.accepted > 0 && !fired) {
                fired = true
                HapticHelper.pulse()
            } else if (state == null) {
                fired = false
            }
        }
    }

    var lastInboxRefreshElapsedMs by rememberSaveable { mutableLongStateOf(0L) }
    fun refreshInboxSubscriptionsIfStale() {
        val now = SystemClock.elapsedRealtime()
        // Inbox subscriptions already stay live in the background; avoid re-sending the
        // same REQs every time the user bounces between top-level tabs.
        if (now - lastInboxRefreshElapsedMs < 30_000L) return
        lastInboxRefreshElapsedMs = now
        feedViewModel.refreshDmsAndNotifications()
    }

    // Crash report dialog — check on launch if a crash log exists
    var showCrashDialog by remember { mutableStateOf(CrashHandler.hasCrashLog(context)) }
    if (showCrashDialog) {
        val crashLog = remember { CrashHandler.getCrashLog(context) }
        CrashReportDialog(
            crashLog = crashLog,
            onSend = {
                showCrashDialog = false
                CrashHandler.clearCrashLog(context)
                kotlinx.coroutines.MainScope().launch(kotlinx.coroutines.Dispatchers.Default) {
                    CrashHandler.sendCrashDm(authViewModel.keyRepo, feedViewModel.relayPool, crashLog)
                }
            },
            onDismiss = {
                showCrashDialog = false
                CrashHandler.clearCrashLog(context)
            }
        )
    }

    // Deleting a Bite: one dialog for every place that offers it.
    val biteDeletion = remember(feedViewModel) { if (FeatureFlags.BITES_ENABLED) BitesWiring.deletion(feedViewModel) else null }
    val biteDeleteViewModel: cooking.zap.app.viewmodel.BiteDeleteViewModel? =
        if (FeatureFlags.BITES_ENABLED) viewModel<cooking.zap.app.viewmodel.BiteDeleteViewModel>() else null
    // Making and posting a Bite, for every place that starts one.
    val biteStudio: cooking.zap.app.ui.component.BiteStudio? = if (biteDeleteViewModel != null) {
        val making: cooking.zap.app.viewmodel.BiteMakerViewModel = viewModel()
        val posting: cooking.zap.app.viewmodel.BitePostingViewModel = viewModel()
        remember(making, posting, feedViewModel, biteDeleteViewModel) {
            cooking.zap.app.ui.component.BiteStudio(making, posting, feedViewModel, context) {
                biteDeleteViewModel.ui.value != null
            }
        }
    } else null
    val deleteBite: ((NostrEvent, List<String>) -> Unit)? = if (biteDeleteViewModel != null && biteStudio != null) {
        val sources = remember(feedViewModel, biteStudio) {
            BitesWiring.deleteSources(context.applicationContext, feedViewModel, biteStudio.posting)
        }
        cooking.zap.app.ui.component.BiteDeleteDialog(biteDeleteViewModel, activeSigner?.pubkeyHex)
        remember(biteDeleteViewModel, sources) {
            { clip: NostrEvent, seenOn: List<String> -> biteDeleteViewModel.open(clip, seenOn, sources) }
        }
    } else null
    LaunchedEffect(deleteBite) {
        feedViewModel.onDeleteBite = deleteBite?.let { delete ->
            { clip: NostrEvent -> delete(clip, BitesWiring.seenOn(feedViewModel, clip)) }
        }
    }
    val canDeleteBites = signingMode != SigningMode.READ_ONLY
    if (biteStudio != null) {
        cooking.zap.app.ui.component.BiteStudioHost(biteStudio, activeSigner?.pubkeyHex) { onPick, onDismiss ->
            val cookbookViewModel: CookbookViewModel = viewModel()
            LaunchedEffect(Unit) {
                cookbookViewModel.bind(feedViewModel.recipeBookmarkRepo, feedViewModel.recipeRepo) { feedViewModel.getUserPubkey() }
            }
            cooking.zap.app.ui.component.RecipePickerSheet(
                cookbookViewModel = cookbookViewModel,
                recipeRepo = feedViewModel.recipeRepo,
                userPubkey = activeSigner?.pubkeyHex,
                onSelect = { address, title -> onPick(cooking.zap.app.bites.BiteDraft.Recipe(address, title)) },
                onDismiss = onDismiss,
                // The Bite would have to be closed for these.
                onBrowseRecipes = null,
                onCreateRecipe = null,
            )
        }
    }

    // Add Note to List dialog — shared across all screens
    if (addToListEventId != null) {
        val ownSets by feedViewModel.bookmarkSetRepo.ownSets.collectAsState()
        val bookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
        val isPrivate = remember(addToListEventId) { feedViewModel.eventRepo.isPrivate(addToListEventId!!) }
        AddNoteToListDialog(
            eventId = addToListEventId!!,
            bookmarkSets = ownSets,
            isBookmarked = addToListEventId!! in bookmarkedIds,
            isPrivate = isPrivate,
            onToggleBookmark = { eventId -> feedViewModel.toggleBookmark(eventId) },
            onAddToSet = { dTag, eventId -> feedViewModel.addNoteToBookmarkSet(dTag, eventId) },
            onRemoveFromSet = { dTag, eventId -> feedViewModel.removeNoteFromBookmarkSet(dTag, eventId) },
            onCreateSet = { name -> feedViewModel.createBookmarkSet(name, isPrivate = isPrivate) },
            onDismiss = { addToListEventId = null }
        )
    }

    // NIP-42 AUTH approval dialog — shown when a tier-2 relay (DM delivery or joined chat relay)
    // requests authentication so the user can decide whether to reveal their pubkey.
    val pendingAuth by feedViewModel.relayPool.pendingAuthRequest.collectAsState()
    pendingAuth?.let { request ->
        AuthApprovalDialog(
            relayUrl = request.relayUrl,
            onAllow = { feedViewModel.relayPool.approveAuth(request) },
            onDeny = { feedViewModel.relayPool.denyAuth(request) }
        )
    }

    // Feed is the home anchor. On non-FEED app screens: pop the back stack,
    // falling back to FEED if empty. On FEED: let the system handle back
    // (minimizes the app). Recipes is still a root tab, but Feed is "home".
    val isAppRoute = currentRoute != null && currentRoute !in nonAppRoutes
    BackHandler(enabled = isAppRoute && currentRoute != Routes.FEED) {
        val popped = navController.popBackStack()
        if (!popped) {
            navController.navigate(Routes.FEED) {
                popUpTo(0) { inclusive = true }
                launchSingleTop = true
            }
        }
    }

    // ───── Hoisted navigation drawer ─────
    // Shared by the Recipes & Feed root tabs (and reachable from every screen
    // that opens it via onOpenDrawer). Lives here, not inside FeedScreen, so
    // Recipes — the default/home tab — can open the same drawer.
    val drawerScope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val onOpenDrawer: () -> Unit = { drawerScope.launch { drawerState.open() } }
    // Refresh the wallet when the drawer opens, so the mini-wallet's figure
    // is live rather than only as fresh as the last wallet-tab visit. Keyed
    // off targetValue, which flips as soon as the drawer starts opening.
    // Skipped while a connection attempt is already in flight — refreshState()
    // is NOT idempotent mid-handshake: the not-yet-connected branch would
    // restart NWC negotiation on every drawer open. Skipped for watch-only
    // accounts, which can't run a wallet. (Configured wallets still connect
    // eagerly at ViewModel init — WalletViewModel.init — so this call is a
    // balance refresh in the common case, not the first connection.)
    val drawerOpening by remember {
        derivedStateOf { drawerState.targetValue == DrawerValue.Open }
    }
    LaunchedEffect(drawerOpening) {
        if (drawerOpening && activeSigner != null &&
            walletViewModel.walletState.value !is cooking.zap.app.viewmodel.WalletState.Connecting) {
            walletViewModel.refreshState()
        }
    }
    // Edge-swipe-to-open is allowed only on the root tabs — never on sub-screens
    // (recipe detail, threads, DM/group rooms, settings, etc.).
    val rootTabRoutes = remember {
        // SEARCH is a root tab since the bottom-bar parity change — without it
        // the drawer (Wallet's only entry) can't be edge-swiped open on Search.
        // With Bites as a tab, Search opens on top of a tab and has a back arrow instead.
        val middle = if (FeatureFlags.BITES_TAB_ENABLED) Routes.BITES else Routes.SEARCH
        setOf(Routes.RECIPES, Routes.FEED, middle, Routes.WALLET, Routes.DM_LIST, Routes.NOTIFICATIONS)
    }
    val drawerPubkey = feedViewModel.getUserPubkey()
    val drawerProfileVersion by feedViewModel.eventRepo.profileVersion.collectAsState()
    val drawerProfile = drawerProfileVersion.let {
        drawerPubkey?.let { pk -> feedViewModel.eventRepo.getProfileToShow(pk) }
    }
    val drawerStatusVersion by feedViewModel.eventRepo.statusVersion.collectAsState()
    val drawerHasEmbeddedWallet =
        walletViewModel.walletMode.collectAsState().value == cooking.zap.app.repo.WalletMode.SPARK
    // Mini-wallet widget state (wisp-ios #474). The balance is null whenever
    // it's unknown so the stripe shows "…" rather than a bogus "0".
    val drawerWalletConfigured =
        walletViewModel.walletMode.collectAsState().value != cooking.zap.app.repo.WalletMode.NONE
    val drawerWalletBalanceMsats =
        (walletViewModel.walletState.collectAsState().value as? cooking.zap.app.viewmodel.WalletState.Connected)?.balanceMsats
    val closeDrawerAndNavigate: (String) -> Unit = { route ->
        drawerScope.launch { drawerState.close() }
        navController.navigate(route)
    }
    // Network diagnostics relocated from the Feed top-bar chips (PR 3): the
    // counts feed the Advanced "Network" rows, and the online-members sheet is
    // hosted here so it survives the chip removal.
    val drawerConnectedCount by feedViewModel.relayPool.connectedCount.collectAsState()
    val drawerOnlinePubkeys by feedViewModel.eventRepo.onlinePubkeys.collectAsState()
    var showOnlineNowSheet by remember { mutableStateOf(false) }
    var showCookingUtilitiesSheet by remember { mutableStateOf(false) }
    var utilitiesOpenOnTimers by remember { mutableStateOf(false) }

    // Active account still needs to back up its key — drives the drawer dot + feed banner.
    val keyBackupNudge by authViewModel.keyBackupNudge.collectAsState()

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = currentRoute in rootTabRoutes,
        drawerContent = {
            // The drawer composable sits OUTSIDE the NavHost's
            // LocalCanSign provider, and the composition-local defaults to
            // true — so a watch-only account would see the signing UI (the
            // mini-wallet included). Scope the same provider over the
            // drawer's content explicitly.
            CompositionLocalProvider(
                LocalCanSign provides (signingMode != SigningMode.READ_ONLY),
                cooking.zap.app.ui.component.LocalReporter provides feedViewModel.reporter,
            ) {
            WispDrawerContent(
                profile = drawerProfile,
                pubkey = drawerPubkey,
                isDarkTheme = isDarkTheme,
                onToggleTheme = onToggleTheme,
                accounts = accounts,
                onSwitchAccount = { pubkeyHex ->
                    drawerScope.launch { drawerState.close() }
                    onSwitchAccount(pubkeyHex)
                },
                onAddAccount = {
                    drawerScope.launch { drawerState.close() }
                    onAddAccount()
                },
                onMoveAccount = { pubkeyHex, offset -> authViewModel.moveAccount(pubkeyHex, offset) },
                onProfile = {
                    drawerScope.launch { drawerState.close() }
                    drawerPubkey?.let { navController.navigate("profile/$it") }
                },
                onFeed = {
                    drawerScope.launch { drawerState.close() }
                    navController.navigate(Routes.FEED) {
                        popUpTo(Routes.FEED) { inclusive = false }
                        launchSingleTop = true
                    }
                },
                onSearch = {
                    drawerScope.launch { drawerState.close() }
                    navController.openSearch(tab = Routes.FEED)
                },
                onMessages = { closeDrawerAndNavigate(Routes.DM_LIST) },
                onWallet = { closeDrawerAndNavigate(Routes.WALLET) },
                onMyKitchen = {
                    drawerScope.launch { drawerState.close() }
                    // One-shot hand-off consumed by RecipeFeedScreen: selects the
                    // My Kitchen pill (Saved section). Observable, so it works
                    // whether or not the Recipes destination gets recomposed by
                    // this navigate (e.g. drawer opened from Recipes itself).
                    feedViewModel.requestOpenMyKitchen()
                    navController.navigate(Routes.RECIPES) {
                        popUpTo(Routes.FEED) { inclusive = false }
                        launchSingleTop = true
                    }
                },
                onRecipes = {
                    drawerScope.launch { drawerState.close() }
                    navController.navigate(Routes.RECIPES) {
                        popUpTo(Routes.FEED) { inclusive = false }
                        launchSingleTop = true
                    }
                },
                onSousChef = { closeDrawerAndNavigate(Routes.SOUS_CHEF) },
                onCheffy = { closeDrawerAndNavigate(Routes.CHEFFY) },
                onMemories = { closeDrawerAndNavigate(Routes.MEMORIES) },
                onBites = if (FeatureFlags.BITES_ENABLED && !FeatureFlags.BITES_TAB_ENABLED) ({ closeDrawerAndNavigate(Routes.BITES) }) else null,
                hasWaitingBite = {
                    biteStudio != null && feedViewModel.getUserPubkey()?.let { BitesWiring.isWaiting(context, it) } == true
                },
                onLists = { closeDrawerAndNavigate(Routes.LISTS_HUB) },
                onDrafts = { closeDrawerAndNavigate(Routes.DRAFTS) },
                onGadgets = {
                    drawerScope.launch {
                        drawerState.close()
                        showCookingUtilitiesSheet = true
                    }
                },
                onMediaServers = { closeDrawerAndNavigate(Routes.BLOSSOM_SERVERS) },
                onSocialGraph = { closeDrawerAndNavigate(Routes.SOCIAL_GRAPH) },
                onSafety = { closeDrawerAndNavigate(Routes.SAFETY) },
                onAbout = { closeDrawerAndNavigate(Routes.ABOUT) },
                onLazarus = { closeDrawerAndNavigate(Routes.LAZARUS) },
                onCustomEmojis = { closeDrawerAndNavigate(Routes.CUSTOM_EMOJIS) },
                onKeys = { closeDrawerAndNavigate(Routes.KEYS) },
                keyBackupNeeded = keyBackupNudge,
                onPowSettings = { closeDrawerAndNavigate(Routes.POW_SETTINGS) },
                onConsole = { closeDrawerAndNavigate(Routes.CONSOLE) },
                onReports = { closeDrawerAndNavigate("reports") },
                connectedRelayCount = drawerConnectedCount,
                onlineCount = drawerOnlinePubkeys.size,
                onNetworkStatus = { closeDrawerAndNavigate(Routes.RELAY_HEALTH) },
                onOnlineNow = {
                    // Close the drawer, THEN present the sheet in the same
                    // coroutine so the modal doesn't overlap the drawer scrim.
                    drawerScope.launch {
                        drawerState.close()
                        showOnlineNowSheet = true
                    }
                },
                onRelaySettings = { closeDrawerAndNavigate(Routes.RELAYS) },
                onInterfaceSettings = { closeDrawerAndNavigate(Routes.INTERFACE_SETTINGS) },
                onLogout = {
                    drawerScope.launch { drawerState.close() }
                    // Capture the account being removed BEFORE clearSigner()/logOut() switch away,
                    // so we can drop exactly its draft cache (and never a remaining account's).
                    val removedPubkey = feedViewModel.getUserPubkey()
                    // Before its folder goes: one that's being posted would put its draft back.
                    biteStudio?.accountChanged(null)
                    groupListViewModel.reset()
                    feedViewModel.clearSigner()
                    feedViewModel.resetForAccountSwitch()
                    walletViewModel.disconnectWallet()  // full clear — intentional logout
                    val hasRemaining = authViewModel.logOut()
                    // Clear the compose "continue where you left off" cache so a logged-out account's
                    // draft can't resurrect on next login (it's pubkey-keyed and survives logout).
                    val lastDraftCache = cooking.zap.app.repo.LastDraftCache(context)
                    val waitingDrafts = cooking.zap.app.repo.WaitingDrafts(context, authViewModel.keyRepo)
                    when (cooking.zap.app.repo.LastDraftCache.logoutCacheAction(hasRemaining)) {
                        cooking.zap.app.repo.LastDraftCache.LogoutCacheAction.CLEAR_REMOVED_ACCOUNT ->
                            removedPubkey?.let {
                                lastDraftCache.clear(it)
                                waitingDrafts.clear(it)
                            }
                        cooking.zap.app.repo.LastDraftCache.LogoutCacheAction.CLEAR_ALL -> {
                            lastDraftCache.clearAll()
                            waitingDrafts.clearAll()
                        }
                    }
                    removedPubkey?.let { composeViewModel.keptPosts.forget(it) }
                    removedPubkey?.let { left ->
                        drawerScope.launch(Dispatchers.IO) {
                            cooking.zap.app.bites.BiteShots.run { forget(root(context), left) }
                        }
                    }
                    if (hasRemaining) {
                        // logOut() already switched to the first remaining account
                        reloadForNewAccount()
                        relayViewModel.reload()
                        blossomServersViewModel.reload()
                        composeViewModel.reloadBlossomRepo()
                        walletViewModel.refreshState()
                        // initRelays() triggered by LOADING composable LaunchedEffect
                        navController.navigate(Routes.LOADING) {
                            popUpTo(0) { inclusive = true }
                        }
                    } else {
                        // Full logout — reset UI preferences and refresh in-memory theme state
                        cooking.zap.app.repo.InterfacePreferences(context).reset()
                        onInterfaceChanged()
                        navController.navigate(Routes.SPLASH) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                },
                hasEmbeddedWallet = drawerHasEmbeddedWallet,
                userStatus = drawerStatusVersion.let {
                    drawerPubkey?.let { pk -> feedViewModel.eventRepo.getUserStatus(pk) }
                },
                onUpdateStatus = { status -> feedViewModel.publishUserStatus(status) },
                onScanResult = { route ->
                    drawerScope.launch { drawerState.close() }
                    navController.navigate(route)
                },
                walletConfigured = drawerWalletConfigured,
                walletBalanceMsats = drawerWalletBalanceMsats,
                stableBalance = walletViewModel.stableBalance.collectAsState().value
            )
            }
        }
    ) {

    // Relocated "Online Now" members sheet (was the Feed top-bar online chip).
    if (showOnlineNowSheet) {
        cooking.zap.app.ui.component.OnlineNowSheet(
            onlinePubkeys = drawerOnlinePubkeys,
            profileProvider = { pk -> feedViewModel.eventRepo.getProfileData(pk) },
            onProfileClick = { pk ->
                showOnlineNowSheet = false
                navController.navigate("profile/$pk")
            },
            onDismiss = { showOnlineNowSheet = false },
        )
    }

    if (showCookingUtilitiesSheet) {
        CookingUtilitiesSheet(
            timerViewModel = cookingTimerViewModel,
            onMinimize = { showCookingUtilitiesSheet = false },
            onDismiss = { showCookingUtilitiesSheet = false },
            openOnTimers = utilitiesOpenOnTimers,
        )
        DisposableEffect(Unit) { onDispose { utilitiesOpenOnTimers = false } }
    }

    // Global surface for rejected recipe-bookmark writes (cold-cache relay check
    // inconclusive — nothing was published). One collector covers every save
    // entry point: feed grids, recipe detail, the list chooser, and onboarding's
    // save-recipes step.
    LaunchedEffect(feedViewModel) {
        feedViewModel.recipeBookmarkWriteErrors.collect { message ->
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    // The same for the member's own profile, follows and lists. The words are longer than a toast shows.
    var ownListMessage by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(feedViewModel) {
        feedViewModel.ownListMessages.collect { ownListMessage = it }
    }
    // Lists that were set aside after an update, told once. After any other message, not over it.
    val setAsideNotice by feedViewModel.ownLists.setAsideNotice.collectAsState()
    setAsideNotice?.takeIf { ownListMessage == null }?.let { message ->
        AlertDialog(
            onDismissRequest = { feedViewModel.ownLists.setAsideNoticeSeen() },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { feedViewModel.ownLists.setAsideNoticeSeen() }) { Text(stringResource(R.string.btn_ok)) }
            },
        )
    }
    // A post that wasn't published, or that no relay confirmed. It stays until OK is tapped, also after a restart.
    LaunchedEffect(activeSigner) {
        composeViewModel.showKeptPosts(activeSigner, feedViewModel.relayPool, feedViewModel.deletedEventsRepo)
    }
    val keptPost by composeViewModel.keptPosts.notice.collectAsState()
    keptPost?.takeIf { ownListMessage == null && setAsideNotice == null }?.let { post ->
        AlertDialog(
            onDismissRequest = {},
            text = {
                Text(stringResource(cooking.zap.app.viewmodel.keptPostText(post)))
            },
            confirmButton = {
                TextButton(onClick = { activeSigner?.let { composeViewModel.keptPosts.noticeSeen(it.pubkeyHex, post) } }) {
                    Text(stringResource(R.string.btn_ok))
                }
            },
        )
    }
    ownListMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { ownListMessage = null },
            text = { Text(cooking.zap.app.ui.screen.withSupportLink(message)) },
            confirmButton = {
                TextButton(onClick = { ownListMessage = null }) { Text(stringResource(R.string.btn_ok)) }
            },
        )
    }

    // A zap can be sent from almost every screen, and can fail after that screen was left.
    cooking.zap.app.ui.component.ZapFailureDialog(feedViewModel.socialActions)

    // Global surface for grocery publish failures (arc discipline: "sent to 0
    // relays" is a visible state, never silence). Global because the debounced
    // save can complete after the user has already left the grocery screens.
    // Android cuts a toast at two lines, so why a delete stopped goes in a dialog.
    var stoppedDeletes by rememberSaveable { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(feedViewModel) {
        feedViewModel.groceryRepo.writeResults.collect { result ->
            val message = when (result) {
                is cooking.zap.app.repo.GroceryRepository.WriteResult.SignerMissing ->
                    context.getString(R.string.grocery_error_signer_missing)
                is cooking.zap.app.repo.GroceryRepository.WriteResult.SaveStopped -> {
                    // When it's open on screen, a notice there already says why.
                    val open = navController.currentBackStackEntry?.let { entry ->
                        entry.destination.route == Routes.GROCERY_LIST &&
                            entry.arguments?.getString("listId") == result.listId
                    } == true
                    if (open) null else context.getString(R.string.grocery_unsaved_one, "“${result.title}”")
                }
                is cooking.zap.app.repo.GroceryRepository.WriteResult.DeleteStopped -> {
                    val why = context.getString(result.why.text, result.title)
                    if (why !in stoppedDeletes) stoppedDeletes = stoppedDeletes + why
                    null
                }
                is cooking.zap.app.repo.GroceryRepository.WriteResult.NotAdded ->
                    context.getString(R.string.grocery_error_not_added)
                is cooking.zap.app.repo.GroceryRepository.WriteResult.Ok,
                is cooking.zap.app.repo.GroceryRepository.WriteResult.AccountChanged,
                -> null
            }
            if (message != null) {
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    // Why a photo or video wasn't uploaded, where the screen has no place of its own for it.
    var uploadProblem by rememberSaveable { mutableStateOf<String?>(null) }
    uploadProblem?.let { UploadProblemDialog(it, onDismiss = { uploadProblem = null }) }

    stoppedDeletes.firstOrNull()?.let { why ->
        GroceryDeleteStoppedDialog(why, onDismiss = { stoppedDeletes = stoppedDeletes.drop(1) })
    }

    // Global surface for meal-plan save failures — same discipline as grocery: the
    // debounced save may land after the user has navigated away from the planner section.
    // Kept while the app is open, and bound here: it sends changes that aren't saved yet,
    // also when the planner hasn't been opened since the app was.
    val plannerViewModel: cooking.zap.app.viewmodel.PlannerViewModel =
        viewModel(viewModelStoreOwner = activity)
    val plannerAccount = activeSigner?.pubkeyHex
    LaunchedEffect(plannerViewModel, plannerAccount, signingMode) {
        if (plannerAccount == null || feedViewModel.getUserPubkey() != plannerAccount) return@LaunchedEffect
        plannerViewModel.bind(
            feedViewModel.plannerRepo,
            canWriteProvider = { signingMode != SigningMode.READ_ONLY && feedViewModel.getUserPubkey() != null },
            accountKey = plannerAccount,
        )
    }
    LaunchedEffect(feedViewModel) {
        feedViewModel.plannerRepo.writeResults.collect { result ->
            val message = when (result) {
                is cooking.zap.app.repo.PlannerRepository.WriteResult.SignerMissing ->
                    context.getString(R.string.planner_error_signer_missing)
                is cooking.zap.app.repo.PlannerRepository.WriteResult.SaveStopped ->
                    // When it's open on screen, a notice there already says why.
                    if (plannerViewModel.weekOnScreen == result.weekId) null
                    else context.getString(
                        R.string.planner_error_save_stopped,
                        cooking.zap.app.mealplan.Week.weekDates(result.weekId),
                    )
                is cooking.zap.app.repo.PlannerRepository.WriteResult.Ok,
                is cooking.zap.app.repo.PlannerRepository.WriteResult.AccountChanged,
                -> null
            }
            if (message != null) {
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    // Feed chrome auto-hide: the bottom bar collapses while scrolling the feed
    // down; every other route always shows it.
    val barsVisible by feedViewModel.barsVisible.collectAsState()
    val bottomBarVisible = currentRoute != Routes.FEED || barsVisible

    // Search opens on top of a tab, which stays selected in the bar.
    var lastTab by rememberSaveable { mutableStateOf(Routes.FEED) }
    LaunchedEffect(currentRoute) {
        if (currentRoute != null && BottomTab.bottomBarTabs.any { it.route == currentRoute }) lastTab = currentRoute
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            Column {
                // The cooking screen has its own row for it.
                if (currentRoute != Routes.COOKING) FloatingTimerBar(
                    viewModel = cookingTimerViewModel,
                    isSheetVisible = showCookingUtilitiesSheet,
                    onExpand = { showCookingUtilitiesSheet = true }
                )
                FloatingAudioPlayer()
                if (showBottomBar) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                    WispBottomBar(
                        currentRoute = if (FeatureFlags.BITES_TAB_ENABLED && currentRoute == Routes.SEARCH) lastTab else currentRoute,
                        hasUnreadHome = newNoteCount > 0,
                        hasUnreadMessages = hasUnreadDms,
                        hasUnreadNotifications = hasUnreadNotifications,
                        isDarkTheme = isDarkTheme,
                        isZapAnimating = isZapAnimating,
                        isReplyAnimating = isReplyAnimating,
                        notifSoundEnabled = notifSoundEnabled,
                        isReadOnly = signingMode == SigningMode.READ_ONLY,
                        barVisible = bottomBarVisible,
                        onTabSelected = { tab ->
                            if (currentRoute == tab.route) {
                                scrollToTopTrigger++
                            } else if (!navController.backToTab(tab.route, currentRoute)) {
                                if (tab == BottomTab.WALLET) walletViewModel.navigateHome()
                                navController.navigate(tab.route) {
                                    popUpTo(Routes.FEED) { inclusive = false }
                                    launchSingleTop = true
                                }
                            }
                        }
                    )
                }
            }
        }
    ) { innerPadding ->

    val broadcastState by feedViewModel.relayPool.broadcastState.collectAsState()
    val powStatus by feedViewModel.powManager.status.collectAsState()
    var pipFullScreenVideoUrl by remember { mutableStateOf<String?>(null) }
    var pipFullScreenStartPosition by remember { mutableLongStateOf(0L) }
    var pipFullScreenPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var pipFullScreenAspectRatio by remember { mutableStateOf(16f / 9f) }

    Box(modifier = Modifier.padding(innerPadding)) {
    // Global overlay: orange "Draft saved" pill drops in whenever the composer saves a draft.
    DraftSavedPill(trigger = composeViewModel.draftSaved)
    // Set by the backup PIN help, read by the splash screen: open its key and signer choices.
    val signInChoicesRequested = remember { booleanArrayOf(false) }
    CompositionLocalProvider(
        LocalCanSign provides (signingMode != SigningMode.READ_ONLY),
        cooking.zap.app.ui.component.LocalReporter provides feedViewModel.reporter,
    ) {
    NavHost(
        navController = navController,
        startDestination = startDestination
    ) {
        composable(Routes.SPLASH) {
            // Read once, so the sheet opens only for the tap that asked for it.
            val openSignInChoices = remember {
                signInChoicesRequested[0].also { signInChoicesRequested[0] = false }
            }
            SplashScreen(
                viewModel = splashViewModel,
                authViewModel = authViewModel,
                onAccountCreated = {
                    // New key generated → show the backup step before profile setup.
                    navController.navigate(Routes.backupKey(reprompt = false)) {
                        popUpTo(Routes.SPLASH) { inclusive = true }
                    }
                },
                onLoggedIn = {
                    reloadForNewAccount()
                    relayViewModel.reload()
                    blossomServersViewModel.reload()
                    composeViewModel.reloadBlossomRepo()
                    feedViewModel.initRelays()
                    walletViewModel.refreshState()
                    authViewModel.keyRepo.markOnboardingComplete()
                    val target = if (authViewModel.keyRepo.isReadOnly())
                        Routes.LOADING
                    else
                        Routes.EXISTING_USER_ONBOARDING
                    navController.navigate(target) {
                        popUpTo(Routes.SPLASH) { inclusive = true }
                    }
                },
                onContinueWithGoogle = {
                    navController.navigate(Routes.GOOGLE_AUTH)
                },
                startOnSignIn = authViewModel.isAddingAccount || openSignInChoices,
                onCancel = if (authViewModel.isAddingAccount) {
                    {
                        authViewModel.isAddingAccount = false
                        val prev = authViewModel.previousAccountPubkey
                        authViewModel.previousAccountPubkey = null
                        if (prev != null) {
                            authViewModel.switchAccount(prev)
                        }
                        reloadForNewAccount()
                        relayViewModel.reload()
                        blossomServersViewModel.reload()
                        composeViewModel.reloadBlossomRepo()
                        feedViewModel.initRelays()
                        walletViewModel.refreshState()
                        navController.navigate(Routes.LOADING) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                } else null
            )
        }

        composable(Routes.GOOGLE_AUTH) {
            val googleAuthViewModel: cooking.zap.app.viewmodel.GoogleAuthViewModel = viewModel()
            cooking.zap.app.ui.screen.GoogleAuthScreen(
                viewModel = googleAuthViewModel,
                onCancel = {
                    googleAuthViewModel.reset()
                    navController.popBackStack()
                },
                onSignInAnotherWay = {
                    signInChoicesRequested[0] = true
                    googleAuthViewModel.reset()
                    navController.popBackStack()
                },
                onDone = { isNewAccount ->
                    val wasAddingAccount = authViewModel.isAddingAccount
                    authViewModel.isAddingAccount = false
                    authViewModel.previousAccountPubkey = null
                    authViewModel.refreshAfterExternalLogin()

                    if (isNewAccount) {
                        navController.navigate(Routes.backupKey(reprompt = false)) {
                            popUpTo(Routes.SPLASH) { inclusive = true }
                        }
                    } else if (wasAddingAccount && authViewModel.keyRepo.isOnboardingComplete()) {
                        reloadForNewAccount()
                        relayViewModel.reload()
                        blossomServersViewModel.reload()
                        composeViewModel.reloadBlossomRepo()
                        feedViewModel.initRelays()
                        walletViewModel.refreshState()
                        navController.navigate(Routes.LOADING) {
                            popUpTo(Routes.GOOGLE_AUTH) { inclusive = true }
                        }
                    } else {
                        reloadForNewAccount()
                        relayViewModel.reload()
                        blossomServersViewModel.reload()
                        composeViewModel.reloadBlossomRepo()
                        feedViewModel.initRelays()
                        walletViewModel.refreshState()
                        authViewModel.keyRepo.markOnboardingComplete()
                        navController.navigate(Routes.EXISTING_USER_ONBOARDING) {
                            popUpTo(Routes.GOOGLE_AUTH) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(Routes.AUTH) {
            AuthScreen(
                viewModel = authViewModel,
                showSignUp = false,
                onAuthenticated = { isNewAccount ->
                    val wasAddingAccount = authViewModel.isAddingAccount
                    authViewModel.isAddingAccount = false
                    authViewModel.previousAccountPubkey = null

                    if (isNewAccount) {
                        // New key generation: back up the key, then full onboarding.
                        navController.navigate(Routes.backupKey(reprompt = false))
                    } else if (wasAddingAccount && authViewModel.keyRepo.isOnboardingComplete()) {
                        // Adding an existing account that already completed onboarding — skip straight to loading
                        reloadForNewAccount()
                        relayViewModel.reload()
                        blossomServersViewModel.reload()
                        composeViewModel.reloadBlossomRepo()
                        feedViewModel.initRelays()
                        walletViewModel.refreshState()
                        navController.navigate(Routes.LOADING) {
                            popUpTo(Routes.AUTH) { inclusive = true }
                        }
                    } else if (authViewModel.keyRepo.isReadOnly()) {
                        reloadForNewAccount()
                        relayViewModel.reload()
                        feedViewModel.initRelays()
                        authViewModel.keyRepo.markOnboardingComplete()
                        navController.navigate(Routes.WATCH_ONLY_ONBOARDING) {
                            popUpTo(Routes.AUTH) { inclusive = true }
                        }
                    } else {
                        reloadForNewAccount()
                        relayViewModel.reload()
                        blossomServersViewModel.reload()
                        composeViewModel.reloadBlossomRepo()
                        // Start relay connections immediately so TCP/TLS handshakes
                        // run in parallel with the onboarding welcome animation
                        feedViewModel.initRelays()
                        walletViewModel.refreshState()
                        authViewModel.keyRepo.markOnboardingComplete()
                        navController.navigate(Routes.EXISTING_USER_ONBOARDING) {
                            popUpTo(Routes.AUTH) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(Routes.LOADING) {
            // Ensure relays are initialized whenever the loading screen is shown —
            // covers both initial cold start and account switches (where initRelays()
            // is not called eagerly so old relay connections fully close first).
            LaunchedEffect(Unit) {
                feedViewModel.initRelays()
            }
            LoadingScreen(
                viewModel = feedViewModel,
                onReady = {
                    val target = deepLinkRoute
                    if (target != null) {
                        onDeepLinkConsumed()
                        // Navigate to Feed first (the home anchor), then to the deep link target
                        navController.navigate(Routes.FEED) {
                            popUpTo(Routes.LOADING) { inclusive = true }
                        }
                        navController.navigate(target)
                    } else {
                        // The Open-on Interface setting (Feed by default) decides
                        // where the app lands — read here, so changing it applies
                        // on the next launch or login instead of switching tabs
                        // under the user mid-session.
                        val landing = startupLandingRoute(context)
                        navController.navigate(landing) {
                            popUpTo(Routes.LOADING) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(Routes.EXISTING_USER_ONBOARDING) {
            ExistingUserOnboardingScreen(
                feedViewModel = feedViewModel,
                onReady = {
                    navController.navigate(startupLandingRoute(context)) {
                        popUpTo(Routes.EXISTING_USER_ONBOARDING) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.WATCH_ONLY_ONBOARDING) {
            WatchOnlyOnboardingScreen(
                feedViewModel = feedViewModel,
                onReady = {
                    navController.navigate(startupLandingRoute(context)) {
                        popUpTo(Routes.WATCH_ONLY_ONBOARDING) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.FEED) {
            FeedScreen(
                viewModel = feedViewModel,
                onOpenDrawer = onOpenDrawer,
                // Read-only accounts have no Messages tab, so no DM dot.
                hasUnreadActivity = hasUnreadNotifications ||
                    (signingMode != SigningMode.READ_ONLY && hasUnreadDms),
                scrollToTopTrigger = scrollToTopTrigger,
                onAskCheffy = { noteReviewTarget = it },
                onCompose = if (signingMode == SigningMode.READ_ONLY) null else {
                    {
                        replyTarget = null
                        quoteTarget = null
                        composeViewModel.clear()
                        // From Fresh the composer offers food tags, so people
                        // find the post (iOS parity). Other feeds: plain composer.
                        composeViewModel.setFoodTagSuggestions(
                            feedViewModel.feedType.value == FeedType.FRESH
                        )
                        navController.navigate(Routes.COMPOSE)
                    }
                },
                onReply = if (signingMode == SigningMode.READ_ONLY) { _ -> } else { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onRepost = { event ->
                    feedViewModel.sendRepost(event)
                },
                onQuote = { event ->
                    quoteTarget = event
                    replyTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onProfileClick = { pubkey ->
                    navController.navigate("profile/$pubkey")
                },
                onReact = { event, emoji ->
                    feedViewModel.toggleReaction(event, emoji)
                },
                onNoteClick = { event ->
                    navController.navigate("thread/${event.id}")
                },
                onQuotedNoteClick = { eventId ->
                    navController.navigate("thread/$eventId")
                },
                onWallet = {
                    navController.navigate(Routes.WALLET)
                },
                onSearch = {
                    navController.openSearch(tab = Routes.FEED)
                },
                onGadgets = { showCookingUtilitiesSheet = true },
                gadgetsActive = showCookingUtilitiesSheet,
                onSousChef = { navController.navigate(Routes.SOUS_CHEF) { launchSingleTop = true } },
                onCheffy = { navController.navigate(Routes.CHEFFY) { launchSingleTop = true } },
                onNourish = { navController.navigate(Routes.NOURISH) { launchSingleTop = true } },
                onSocialGraph = {
                    navController.navigate(Routes.SOCIAL_GRAPH)
                },
                onAddToList = { eventId -> addToListEventId = eventId },
                onRelayDetail = { url ->
                    navController.navigate("relay_detail/${java.net.URLEncoder.encode(url, "UTF-8")}")
                },
                onHashtagClick = { tag ->
                    navController.navigate("hashtag/${java.net.URLEncoder.encode(tag, "UTF-8")}")
                },
                onViewSetFeed = { set ->
                    val encodedName = java.net.URLEncoder.encode(set.name, "UTF-8")
                    val encodedTags = java.net.URLEncoder.encode(set.hashtags.joinToString(","), "UTF-8")
                    navController.navigate("hashtag_set/$encodedName/$encodedTags")
                },
                onArticleClick = { kind, author, dTag ->
                    navController.openArticleOrRecipe(feedViewModel.eventRepo, kind, author, dTag)
                },
                onVideoClick = { kind, author, dTag ->
                    navController.navigate(Routes.video(kind, author, dTag))
                },
                onGroupRoom = { relayUrl, groupId ->
                    val encoded = android.util.Base64.encodeToString(
                        relayUrl.toByteArray(Charsets.UTF_8),
                        android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                    )
                    navController.navigate("group_room/$encoded/${android.net.Uri.encode(groupId)}")
                },
                onLiveStreamClick = { hostPubkey, dTag, relayHint ->
                    val route = buildString {
                        append("live_stream/$hostPubkey/${android.net.Uri.encode(dTag)}")
                        if (relayHint != null) append("?relayHint=${android.net.Uri.encode(relayHint)}")
                    }
                    navController.navigate(route)
                },
                onMemories = { navController.navigate(Routes.MEMORIES) },
                fetchGroupPreview = { relayUrl, groupId ->
                    groupListViewModel.fetchGroupPreview(relayUrl, groupId)
                }
            )
        }

        composable(Routes.COMPOSE) { composeEntry ->
            // A new post, which showed a kept answer or quote instead.
            var openedAsNew by remember { mutableStateOf(false) }
            // Initialize PoW toggle from persisted preferences
            LaunchedEffect(Unit) {
                composeViewModel.initPowState(feedViewModel.powPrefs.isNotePowEnabled())
                // Publishing a draft tombstones its coordinate locally, so a failed/raced empty
                // replacement on relays can't bring the published text back as a draft.
                composeViewModel.attachDeletedEventsRepo(feedViewModel.deletedEventsRepo)
                // A post that wasn't published comes first, with what it answers or quotes.
                val kept = composeViewModel.restoreKept(activeSigner, replyTarget, quoteTarget)
                if (kept != null) {
                    openedAsNew = replyTarget == null && quoteTarget == null
                    replyTarget = kept.replyEvent()
                    quoteTarget = kept.quoteEvent()
                    return@LaunchedEffect
                }
                // iOS-parity: a fresh top-level composer restores the most recent draft so the
                // user can continue where they left off. Replies/quotes stay context-specific.
                if (replyTarget == null && quoteTarget == null) {
                    composeViewModel.restoreLatestDraft(feedViewModel.relayPool, activeSigner, feedViewModel.deletedEventsRepo)
                }
            }
            // Auto-save draft when leaving compose screen (back button, navigation, etc.)
            DisposableEffect(Unit) {
                onDispose {
                    // Attachment slots count as content too — a media-only
                    // draft must save, not fall into the discard branch.
                    if (composeViewModel.content.value.text.isNotBlank() ||
                        composeViewModel.uploadedUrls.value.isNotEmpty()
                    ) {
                        composeViewModel.saveDraft(
                            feedViewModel.relayPool,
                            replyTarget,
                            activeSigner,
                            quoteTarget,
                            feedViewModel.outboxRouter
                        )
                    } else {
                        // Emptying a restored top-level draft = discard it: clear the fast-path
                        // cache so it can't resurrect, and best-effort tombstone the relay copy.
                        // No-op for reply/quote composers or when nothing was restored this session.
                        composeViewModel.discardRestoredDraftIfEmptied(feedViewModel.relayPool, replyTarget, activeSigner, quoteTarget)
                    }
                }
            }
            ComposeScreen(
                viewModel = composeViewModel,
                relayPool = feedViewModel.relayPool,
                replyTo = replyTarget,
                quoteTo = quoteTarget,
                // Pop only while THIS composer is on top. onBack is also the publish-success
                // callback, and the undo countdown outlives the screen: fired after a back-out, a
                // bare popBackStack() would close whatever is on top now — and NavController
                // doesn't guard the start destination, so on the feed it empties the back stack.
                onBack = {
                    if (navController.currentBackStackEntry === composeEntry) navController.popBackStack()
                },
                // Same path as the back button: popping triggers the onDispose auto-save above,
                // so the explicit save icon and back gesture persist the draft identically.
                onSaveDraft = { navController.popBackStack() },
                onDiscardRestored = {
                    if (openedAsNew) {
                        replyTarget = null
                        quoteTarget = null
                    }
                },
                outboxRouter = feedViewModel.outboxRouter,
                eventRepo = feedViewModel.eventRepo,
                profileRepo = feedViewModel.profileRepo,
                userPubkey = feedViewModel.getUserPubkey(),
                signer = activeSigner,
                onNotePublished = { feedViewModel.refreshNotifRepliesEtag() },
                powManager = feedViewModel.powManager,
                powPrefs = feedViewModel.powPrefs,
                resolvedEmojis = feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState().value,
                studio = biteStudio?.takeIf { activeSigner != null },
            )
        }

        composable(
            Routes.LAZARUS_ROUTE,
            arguments = listOf(navArgument("kind") { type = NavType.IntType; defaultValue = -1 })
        ) { backStackEntry ->
            val initialKind = backStackEntry.arguments?.getInt("kind")?.takeIf { it >= 0 }
            // Scoped to this destination: the scan engine's own relay sockets
            // are released in onCleared when the screen is popped (not on a
            // configuration change, which would cut a running scan short).
            val lazarusViewModel: LazarusViewModel = viewModel()
            val lazarusPubkey = feedViewModel.getUserPubkey()
            // Re-run on account or signer changes: a scan belongs to the account it ran for
            LaunchedEffect(lazarusPubkey, activeSigner, signingMode) {
                lazarusViewModel.init(
                    stores = LazarusLocalStores(
                        contactRepo = feedViewModel.contactRepo,
                        muteRepo = feedViewModel.muteRepo,
                        bookmarkRepo = feedViewModel.bookmarkRepo,
                        profileRepo = feedViewModel.profileRepo,
                        relayListRepo = feedViewModel.relayListRepo,
                        keyRepo = feedViewModel.keyRepo,
                        eventRepo = feedViewModel.eventRepo,
                        relayPool = feedViewModel.relayPool
                    ),
                    signer = activeSigner,
                    canSign = signingMode != null && signingMode != SigningMode.READ_ONLY,
                    activePubkey = { feedViewModel.getUserPubkey() }
                )
                lazarusViewModel.setAccount(lazarusPubkey)
            }
            LazarusScreen(
                viewModel = lazarusViewModel,
                initialKind = initialKind,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.DRAFTS) {
            LaunchedEffect(Unit) {
                draftsViewModel.loadDrafts(feedViewModel.relayPool, activeSigner, feedViewModel.deletedEventsRepo)
                // Every entry reloads, so a post scheduled a moment ago is in the list.
                draftsViewModel.loadScheduledPosts(feedViewModel.zapCookingApi, activeSigner)
            }
            val profileVersion by feedViewModel.eventRepo.profileVersion.collectAsState()
            val userPubkey = feedViewModel.getUserPubkey()
            val userProfile = remember(userPubkey, profileVersion) {
                userPubkey?.let { feedViewModel.eventRepo.getProfileToShow(it) }
            }
            DraftsScreen(
                viewModel = draftsViewModel,
                onBack = { navController.popBackStack() },
                onDraftClick = onDraftClick@{ draft ->
                    val replyCtx = cooking.zap.app.nostr.Nip37.extractReplyTargetContext(draft)
                    val answered = replyCtx?.let { feedViewModel.eventRepo.getEvent(it.eventId) ?: it.stubEvent }
                    if (!draft.isEditable() || !cooking.zap.app.viewmodel.staysComment(draft, answered)) {
                        Toast.makeText(context, R.string.draft_not_editable, Toast.LENGTH_LONG).show()
                        return@onDraftClick
                    }
                    replyTarget = answered
                    quoteTarget = null
                    composeViewModel.loadDraft(draft)
                    navController.navigate(Routes.COMPOSE)
                },
                onDeleteDraft = { dTag ->
                    draftsViewModel.deleteDraft(dTag, feedViewModel.relayPool, activeSigner, feedViewModel.deletedEventsRepo)
                },
                onCancelScheduled = { eventId ->
                    draftsViewModel.cancelScheduledPost(eventId, feedViewModel.zapCookingApi, activeSigner)
                },
                onRefreshScheduled = {
                    draftsViewModel.loadScheduledPosts(feedViewModel.zapCookingApi, activeSigner, userInitiated = true)
                },
                userProfile = userProfile
            )
        }

        composable(Routes.RELAYS) {
            RelayScreen(
                viewModel = relayViewModel,
                relayPool = feedViewModel.relayPool,
                onBack = {
                    feedViewModel.refreshRelays()
                    navController.popBackStack()
                },
                signer = activeSigner
            )
        }

        composable(Routes.BLOSSOM_SERVERS) {
            LaunchedEffect(Unit) { blossomServersViewModel.refreshServers() }
            BlossomServersScreen(
                viewModel = blossomServersViewModel,
                relayPool = feedViewModel.relayPool,
                onBack = { navController.popBackStack() },
                signer = activeSigner
            )
        }

        composable(Routes.WALLET) {
            WalletScreen(
                viewModel = walletViewModel,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.PROFILE_EDIT) {
            ProfileEditScreen(
                viewModel = profileViewModel,
                eventRepo = feedViewModel.eventRepo,
                onBack = { navController.popBackStack() },
                signer = activeSigner
            )
        }

        composable(
            Routes.USER_PROFILE,
            arguments = listOf(navArgument("pubkey") { type = NavType.StringType })
        ) { backStackEntry ->
            val pubkey = backStackEntry.arguments?.getString("pubkey") ?: return@composable
            val isOwnProfile = pubkey == feedViewModel.getUserPubkey()
            val userProfileViewModel: UserProfileViewModel = viewModel()
            userProfileViewModel.ownLists = feedViewModel.ownLists
            LaunchedEffect(pubkey) {
                userProfileViewModel.loadProfile(
                    pubkey = pubkey,
                    eventRepo = feedViewModel.eventRepo,
                    contactRepo = feedViewModel.contactRepo,
                    relayPool = feedViewModel.relayPool,
                    outboxRouter = feedViewModel.outboxRouter,
                    relayListRepo = feedViewModel.relayListRepo,
                    subManager = feedViewModel.subManager,
                    topRelayUrls = feedViewModel.getScoredRelays().take(5).map { it.url },
                    relayHintStore = feedViewModel.relayHintStore,
                    extendedNetworkRepo = feedViewModel.extendedNetworkRepo,
                    recipeRepo = feedViewModel.recipeRepo
                )
            }
            val isBlockedState by feedViewModel.muteRepo.blockedPubkeys.collectAsState()
            val profileSetListedIds by feedViewModel.bookmarkSetRepo.allListedEventIds.collectAsState()
            val profileBookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
            val profileListedIds = remember(profileSetListedIds, profileBookmarkedIds) { profileSetListedIds + profileBookmarkedIds }
            val profilePinnedIds by if (isOwnProfile) feedViewModel.pinRepo.pinnedIds.collectAsState() else userProfileViewModel.pinnedNoteIds.collectAsState()
            val profileZapInProgress by feedViewModel.zapInProgress.collectAsState()
            val profileResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val profileUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()
            var showProfileEmojiLibrary by remember { mutableStateOf(false) }
            UserProfileScreen(
                viewModel = userProfileViewModel,
                contactRepo = feedViewModel.contactRepo,
                relayPool = feedViewModel.relayPool,
                onBack = { navController.popBackStack() },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                onRepost = { event ->
                    feedViewModel.sendRepost(event)
                },
                onQuote = { event ->
                    quoteTarget = event
                    replyTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                eventRepo = feedViewModel.eventRepo,
                onNavigateToProfile = { pubkey -> navController.navigate("profile/$pubkey") },
                onToggleFollow = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                isOwnProfile = isOwnProfile,
                onEditProfile = {
                    profileViewModel.loadCurrentProfile(feedViewModel.eventRepo, feedViewModel.relayPool)
                    navController.navigate(Routes.PROFILE_EDIT)
                },
                isBlocked = pubkey in isBlockedState,
                onBlockUser = {
                    feedViewModel.blockUser(pubkey)
                    navController.popBackStack()
                },
                onUnblockUser = { feedViewModel.unblockUser(pubkey) },
                onNoteClick = { event -> navController.navigate("thread/${event.id}") },
                onQuotedNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                onZap = { event, amountMsats, message, isAnonymous, isPrivate -> feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate) },
                userPubkey = feedViewModel.getUserPubkey(),
                isWalletConnected = feedViewModel.activeWalletProvider.hasConnection(),
                onWallet = { navController.navigate(Routes.WALLET) },
                zapSuccess = feedViewModel.zapSuccess,
                zapFailures = feedViewModel.zapFailures,
                zapInProgressIds = profileZapInProgress,
                canPrivateZap = feedViewModel.hasLocalKeypair && feedViewModel.relayPool.hasDmRelays() && feedViewModel.relayListRepo.hasDmRelays(pubkey),
                fetchDmRelays = { pk -> feedViewModel.fetchDmRelaysIfMissing(pk) && feedViewModel.relayPool.hasDmRelays() },
                ownLists = feedViewModel.listRepo.ownLists.collectAsState().value,
                onAddToList = { dTag, pk -> feedViewModel.addToList(dTag, pk) },
                onRemoveFromList = { dTag, pk -> feedViewModel.removeFromList(dTag, pk) },
                onCreateList = { name, isPrivate -> feedViewModel.createList(name, isPrivate) },
                profilePubkey = pubkey,
                relayInfoRepo = feedViewModel.relayInfoRepo,
                nip05Repo = feedViewModel.nip05Repo,
                memberBadgeRepo = feedViewModel.memberBadgeRepo,
                listedIds = profileListedIds,
                pinnedIds = profilePinnedIds,
                onTogglePin = { eventId -> feedViewModel.togglePin(eventId) },
                onDeleteEvent = { eventId, kind -> feedViewModel.deleteEvent(eventId, kind) },
                onAddNoteToList = { eventId -> addToListEventId = eventId },
                onSendDm = if (!isOwnProfile) {{ navController.navigate("dm/$pubkey") }} else null,
                onZapProfile = if (!isOwnProfile) { { amountMsats, message, isAnonymous ->
                    feedViewModel.socialActions.sendZapToPubkey(pubkey, amountMsats, message, isAnonymous)
                } } else null,
                signer = activeSigner,
                translationRepo = feedViewModel.translationRepo,
                autoTranslate = feedViewModel.interfacePrefs.isAutoTranslate(),
                onArticleClick = { kind, articleAuthor, articleDTag ->
                    navController.openArticleOrRecipe(feedViewModel.eventRepo, kind, articleAuthor, articleDTag)
                },
                onVideoClick = { kind, author, dTag ->
                    navController.navigate(Routes.video(kind, author, dTag))
                },
                onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                resolvedEmojis = profileResolvedEmojis,
                unicodeEmojis = profileUnicodeEmojis,
                onOpenEmojiLibrary = { showProfileEmojiLibrary = true },
                onSearchAuthor = {
                    val authorProfile = userProfileViewModel.profile.value
                        ?: ProfileData(pubkey = pubkey, name = null, displayName = null, about = null, picture = null, nip05 = null, banner = null, lud16 = null, updatedAt = 0)
                    searchViewModel.prepareAuthorSearch(authorProfile)
                    navController.openSearch(tab = Routes.FEED)
                },
                onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                onZapInstead = feedViewModel.zapInsteadAction,
                onGroupRoom = { relayUrl, groupId ->
                    val encodedRelay = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(relayUrl.toByteArray())
                    navController.navigate("group_room/$encodedRelay/${android.net.Uri.encode(groupId)}")
                },
                onLiveStreamClick = { hostPubkey, dTag, relayHint ->
                    val route = buildString {
                        append("live_stream/$hostPubkey/${android.net.Uri.encode(dTag)}")
                        if (relayHint != null) append("?relayHint=${android.net.Uri.encode(relayHint)}")
                    }
                    navController.navigate(route)
                },
                fetchGroupPreview = { relayUrl, groupId -> groupListViewModel.fetchGroupPreview(relayUrl, groupId) },
                onAddEmojiSet = { pk, dTag -> feedViewModel.addSetToEmojiList(pk, dTag) },
                onRemoveEmojiSet = { pk, dTag -> feedViewModel.removeSetFromEmojiList(pk, dTag) },
                isEmojiSetAdded = { pk, dTag ->
                    val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pk, dTag)
                    feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                },
                onMuteUser = if (!isOwnProfile) { { feedViewModel.blockUser(pubkey) } } else null,
                // Own profile only: Data recovery with the follow list preselected
                onRestoreData = if (isOwnProfile) { { navController.navigate(Routes.lazarus(3)) } } else null,
                onRecipeClick = { recipeAuthor, recipeDTag ->
                    navController.navigate(Routes.recipe(recipeAuthor, recipeDTag))
                }
            )
            if (showProfileEmojiLibrary) {
                cooking.zap.app.ui.component.EmojiLibrarySheet(
                    currentEmojis = profileUnicodeEmojis,
                    customEmojiMap = profileResolvedEmojis,
                    onAddEmojis = { emojis ->
                        emojis.forEach { feedViewModel.customEmojiRepo.addUnicodeEmoji(it) }
                        if (emojis.isNotEmpty()) pendingEmojiReactCallback?.invoke(emojis.first())
                        pendingEmojiReactCallback = null
                    },
                    onCustomEmojiPick = { shortcode ->
                        pendingEmojiReactCallback?.invoke(":$shortcode:")
                        pendingEmojiReactCallback = null
                        showProfileEmojiLibrary = false
                    },
                    onDismiss = { showProfileEmojiLibrary = false; pendingEmojiReactCallback = null }
                )
            }
        }

        composable(Routes.SEARCH) {
            val searchSetListedIds by feedViewModel.bookmarkSetRepo.allListedEventIds.collectAsState()
            val searchBookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
            val searchListedIds = remember(searchSetListedIds, searchBookmarkedIds) { searchSetListedIds + searchBookmarkedIds }
            var searchZapTarget by remember { mutableStateOf<NostrEvent?>(null) }
            val searchZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var searchZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    searchZapAnimatingIds = searchZapAnimatingIds + eventId
                    delay(1500)
                    searchZapAnimatingIds = searchZapAnimatingIds - eventId
                }
            }
            if (searchZapTarget != null) {
                val zapRecipient = searchZapTarget!!.pubkey
                val userHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var recipientHasDmRelays by remember(zapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(zapRecipient))
                }
                if (userHasDmRelays && !recipientHasDmRelays) {
                    LaunchedEffect(zapRecipient) {
                        recipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(zapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = feedViewModel.activeWalletProvider.hasConnection(),
                    onDismiss = { searchZapTarget = null },
                    forcePrivate = searchZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = searchZapTarget ?: return@ZapDialog
                        searchZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && userHasDmRelays && recipientHasDmRelays,
                    recipientPubkey = searchZapTarget?.pubkey,
                    recipientHasLud16 = searchZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }
            SearchScreen(
                viewModel = searchViewModel,
                relayPool = feedViewModel.relayPool,
                eventRepo = feedViewModel.eventRepo,
                muteRepo = feedViewModel.muteRepo,
                contactRepo = feedViewModel.contactRepo,
                recipeRepo = feedViewModel.recipeRepo,
                onProfileClick = { pubkey ->
                    navController.navigate("profile/$pubkey")
                },
                onNoteClick = { event ->
                    navController.navigate("thread/${event.id}")
                },
                onRecipeClick = { author, dTag ->
                    navController.navigate(Routes.recipe(author, dTag))
                },
                onQuotedNoteClick = { eventId ->
                    navController.navigate("thread/$eventId")
                },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onReact = { event, emoji ->
                    feedViewModel.toggleReaction(event, emoji)
                },
                onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                onRepost = { event ->
                    feedViewModel.sendRepost(event)
                },
                onQuote = { event ->
                    quoteTarget = event
                    replyTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onZap = { event ->
                    searchZapTarget = event
                },
                onZapInstant = { event ->
                    if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                        val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                        val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                        feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                    } else {
                        searchZapTarget = event
                    }
                },
                zapInProgress = searchZapInProgress,
                zapAnimatingIds = searchZapAnimatingIds,
                onToggleFollow = { pubkey ->
                    feedViewModel.toggleFollow(pubkey)
                },
                onHashtagClick = { tag ->
                    navController.navigate("hashtag/${java.net.URLEncoder.encode(tag, "UTF-8")}")
                },
                onTagClick = { tag ->
                    navController.navigate(Routes.recipeTag(tag))
                },
                onBlockUser = { pubkey ->
                    feedViewModel.blockUser(pubkey)
                },
                userPubkey = feedViewModel.getUserPubkey(),
                listedIds = searchListedIds,
                onAddToList = { eventId -> addToListEventId = eventId },
                onDeleteEvent = { eventId, kind -> feedViewModel.deleteEvent(eventId, kind) },
                translationRepo = feedViewModel.translationRepo,
                autoTranslate = feedViewModel.interfacePrefs.isAutoTranslate(),
                onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                onAddEmojiSet = { pubkey, dTag -> feedViewModel.addSetToEmojiList(pubkey, dTag) },
                onRemoveEmojiSet = { pubkey, dTag -> feedViewModel.removeSetFromEmojiList(pubkey, dTag) },
                isEmojiSetAdded = { pubkey, dTag ->
                    val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pubkey, dTag)
                    feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                },
                nip05Repo = feedViewModel.nip05Repo,
                onBack = if (FeatureFlags.BITES_TAB_ENABLED) ({ navController.popBackStack() }) else null,
            )
        }

        composable(Routes.DM_LIST) {
            LaunchedEffect(Unit) {
                refreshInboxSubscriptionsIfStale()
                // The member may have changed what the signer app allows
                activeSigner?.let { feedViewModel.openPrivateItems(it) }
                dmListViewModel.markDmsRead()
                // Fetch profile metadata for all DM peers
                val allParticipants = dmListViewModel.conversationList.value.flatMap { it.participants }
                for (pubkey in allParticipants) {
                    feedViewModel.metadataFetcher.queueProfileFetch(pubkey)
                }
            }
            val inboxNotice by feedViewModel.inboxMover.notice.collectAsState()
            val needsApproval by feedViewModel.dmRepo.needsApproval.collectAsState()
            val openingItems by feedViewModel.giftWrapOpener.opening.collectAsState()
            DmListScreen(
                viewModel = dmListViewModel,
                groupListViewModel = groupListViewModel,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = feedViewModel.getUserPubkey(),
                signer = activeSigner,
                onBack = null,
                onConversation = { convo ->
                    if (convo.isGroup) {
                        navController.navigate("dm/group/${convo.conversationKey.replace(",", "~")}")
                    } else {
                        navController.navigate("dm/${convo.peerPubkey}")
                    }
                },
                onNewDm = {
                    navController.navigate(Routes.CONTACT_PICKER)
                },
                inboxNotice = inboxNotice,
                onMoveInbox = feedViewModel::moveInbox,
                onHideInboxNotice = feedViewModel.inboxMover::dismiss,
                waiting = when {
                    pendingDmCount == 0 -> WaitingItems.NONE
                    needsApproval -> WaitingItems.NEED_APPROVAL
                    else -> WaitingItems.OPENING
                },
                canOpenWaiting = !openingItems,
                onOpenWaiting = { activeSigner?.let { feedViewModel.openPrivateItems(it, ask = true) } },
                onGroupRoom = { relayUrl, groupId ->
                    val encoded = android.util.Base64.encodeToString(
                        relayUrl.toByteArray(Charsets.UTF_8),
                        android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                    )
                    navController.navigate("group_room/$encoded/${android.net.Uri.encode(groupId)}")
                }
            )
        }

        composable(Routes.CONTACT_PICKER) {
            // DMs are 1:1 only: picking a contact opens a one-on-one conversation.
            if (feedViewModel.getUserPubkey() == null) return@composable
            ContactPickerScreen(
                eventRepo = feedViewModel.eventRepo,
                contactRepo = feedViewModel.contactRepo,
                onBack = { navController.popBackStack() },
                onConfirm = { pubkey ->
                    navController.popBackStack()
                    navController.navigate("dm/$pubkey")
                }
            )
        }

        composable(
            Routes.DM_CONVERSATION,
            arguments = listOf(navArgument("pubkey") { type = NavType.StringType })
        ) { backStackEntry ->
            val pubkey = backStackEntry.arguments?.getString("pubkey") ?: return@composable
            val dmConvoViewModel: DmConversationViewModel = viewModel()
            val userPubkey = feedViewModel.getUserPubkey()
            LaunchedEffect(pubkey) {
                refreshInboxSubscriptionsIfStale()
                dmConvoViewModel.init(
                    peerPubkeyHex = pubkey,
                    dmRepository = feedViewModel.dmRepo,
                    relayListRepository = feedViewModel.relayListRepo,
                    relayPool = feedViewModel.relayPool,
                    powPreferences = feedViewModel.powPrefs,
                    myPubkeyHex = userPubkey
                )
                activeSigner?.let { feedViewModel.openPrivateItems(it) }
            }
            val peerProfile = feedViewModel.eventRepo.getProfileData(pubkey)
            val userProfile = userPubkey?.let { feedViewModel.eventRepo.getProfileToShow(it) }
            val dmResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val dmUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()
            var showDmEmojiLibrary by remember { mutableStateOf(false) }
            DmConversationScreen(
                viewModel = dmConvoViewModel,
                relayPool = feedViewModel.relayPool,
                peerProfile = peerProfile,
                userProfile = userProfile,
                userPubkey = userPubkey,
                eventRepo = feedViewModel.eventRepo,
                relayInfoRepo = feedViewModel.relayInfoRepo,
                onBack = { navController.popBackStack() },
                onProfileClick = { pk -> navController.navigate("profile/$pk") },
                onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                peerPubkey = pubkey,
                signer = activeSigner,
                socialActionManager = feedViewModel.socialActions,
                isWalletConnected = feedViewModel.activeWalletProvider.hasConnection(),
                onGoToWallet = { navController.navigate(Routes.WALLET) },
                noteActions = remember {
                    cooking.zap.app.ui.component.NoteActions(
                        nip05Repo = feedViewModel.nip05Repo,
                        onAddEmojiSet = { pk, dTag -> feedViewModel.addSetToEmojiList(pk, dTag) },
                        onRemoveEmojiSet = { pk, dTag -> feedViewModel.removeSetFromEmojiList(pk, dTag) },
                        isEmojiSetAdded = { pk, dTag ->
                            val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pk, dTag)
                            feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                        },
                        resolvedEmojisProvider = { feedViewModel.customEmojiRepo.resolvedEmojis.value },
                        unicodeEmojisProvider = { feedViewModel.customEmojiRepo.sortedUnicodeEmojis.value },
                        onOpenEmojiLibrary = { showDmEmojiLibrary = true }
                    )
                },
                resolvedEmojis = dmResolvedEmojis,
                unicodeEmojis = dmUnicodeEmojis,
                onOpenEmojiLibrary = { showDmEmojiLibrary = true },
                onEmojiUsed = { feedViewModel.customEmojiRepo.recordEmojiUsage(it) }
            )
            if (showDmEmojiLibrary) {
                val dmSheetUnicodeEmojis by feedViewModel.customEmojiRepo.unicodeEmojis.collectAsState()
                val dmSheetResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
                cooking.zap.app.ui.component.EmojiLibrarySheet(
                    currentEmojis = dmSheetUnicodeEmojis,
                    customEmojiMap = dmSheetResolvedEmojis,
                    onAddEmojis = { emojis ->
                        emojis.forEach { feedViewModel.customEmojiRepo.addUnicodeEmoji(it) }
                        if (emojis.isNotEmpty()) pendingEmojiReactCallback?.invoke(emojis.first())
                        pendingEmojiReactCallback = null
                    },
                    onCustomEmojiPick = { shortcode ->
                        pendingEmojiReactCallback?.invoke(":$shortcode:")
                        pendingEmojiReactCallback = null
                        showDmEmojiLibrary = false
                    },
                    onDismiss = { showDmEmojiLibrary = false; pendingEmojiReactCallback = null }
                )
            }
        }

        composable(
            Routes.DM_CONVERSATION_GROUP,
            arguments = listOf(navArgument("conversationKey") { type = NavType.StringType })
        ) { backStackEntry ->
            val encodedKey = backStackEntry.arguments?.getString("conversationKey") ?: return@composable
            val convKey = encodedKey.replace("~", ",")
            val participantList = convKey.split(",").filter { it != feedViewModel.getUserPubkey() }
            val dmConvoViewModel: DmConversationViewModel = viewModel()
            val userPubkey = feedViewModel.getUserPubkey()
            LaunchedEffect(convKey) {
                refreshInboxSubscriptionsIfStale()
                dmConvoViewModel.init(
                    peerPubkeyHex = participantList.firstOrNull() ?: "",
                    dmRepository = feedViewModel.dmRepo,
                    relayListRepository = feedViewModel.relayListRepo,
                    relayPool = feedViewModel.relayPool,
                    powPreferences = feedViewModel.powPrefs,
                    myPubkeyHex = userPubkey,
                    participantPubkeys = participantList
                )
                activeSigner?.let { feedViewModel.openPrivateItems(it) }
                for (pubkey in participantList) {
                    feedViewModel.metadataFetcher.queueProfileFetch(pubkey)
                }
            }
            val peerProfile = participantList.firstOrNull()?.let { feedViewModel.eventRepo.getProfileData(it) }
            val userProfile = userPubkey?.let { feedViewModel.eventRepo.getProfileToShow(it) }
            val dmGroupResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val dmGroupUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()
            var showDmGroupEmojiLibrary by remember { mutableStateOf(false) }
            DmConversationScreen(
                viewModel = dmConvoViewModel,
                relayPool = feedViewModel.relayPool,
                peerProfile = peerProfile,
                userProfile = userProfile,
                userPubkey = userPubkey,
                eventRepo = feedViewModel.eventRepo,
                relayInfoRepo = feedViewModel.relayInfoRepo,
                onBack = { navController.popBackStack() },
                onProfileClick = { pk -> navController.navigate("profile/$pk") },
                onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                peerPubkey = participantList.firstOrNull() ?: "",
                participants = participantList,
                signer = activeSigner,
                socialActionManager = feedViewModel.socialActions,
                isWalletConnected = feedViewModel.activeWalletProvider.hasConnection(),
                onGoToWallet = { navController.navigate(Routes.WALLET) },
                noteActions = remember {
                    cooking.zap.app.ui.component.NoteActions(
                        nip05Repo = feedViewModel.nip05Repo,
                        onAddEmojiSet = { pk, dTag -> feedViewModel.addSetToEmojiList(pk, dTag) },
                        onRemoveEmojiSet = { pk, dTag -> feedViewModel.removeSetFromEmojiList(pk, dTag) },
                        isEmojiSetAdded = { pk, dTag ->
                            val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pk, dTag)
                            feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                        },
                        resolvedEmojisProvider = { feedViewModel.customEmojiRepo.resolvedEmojis.value },
                        unicodeEmojisProvider = { feedViewModel.customEmojiRepo.sortedUnicodeEmojis.value },
                        onOpenEmojiLibrary = { showDmGroupEmojiLibrary = true }
                    )
                },
                resolvedEmojis = dmGroupResolvedEmojis,
                unicodeEmojis = dmGroupUnicodeEmojis,
                onOpenEmojiLibrary = { showDmGroupEmojiLibrary = true },
                onEmojiUsed = { feedViewModel.customEmojiRepo.recordEmojiUsage(it) }
            )
            if (showDmGroupEmojiLibrary) {
                val dmGroupSheetUnicodeEmojis by feedViewModel.customEmojiRepo.unicodeEmojis.collectAsState()
                val dmGroupSheetResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
                cooking.zap.app.ui.component.EmojiLibrarySheet(
                    currentEmojis = dmGroupSheetUnicodeEmojis,
                    customEmojiMap = dmGroupSheetResolvedEmojis,
                    onAddEmojis = { emojis ->
                        emojis.forEach { feedViewModel.customEmojiRepo.addUnicodeEmoji(it) }
                        if (emojis.isNotEmpty()) pendingEmojiReactCallback?.invoke(emojis.first())
                        pendingEmojiReactCallback = null
                    },
                    onCustomEmojiPick = { shortcode ->
                        pendingEmojiReactCallback?.invoke(":$shortcode:")
                        pendingEmojiReactCallback = null
                        showDmGroupEmojiLibrary = false
                    },
                    onDismiss = { showDmGroupEmojiLibrary = false; pendingEmojiReactCallback = null }
                )
            }
        }

        composable(
            Routes.GROUP_ROOM,
            arguments = listOf(
                navArgument("encodedRelay") { type = NavType.StringType },
                navArgument("groupId") { type = NavType.StringType },
                navArgument("scrollTo") { type = NavType.StringType; nullable = true; defaultValue = null }
            )
        ) { backStackEntry ->
            val encodedRelay = backStackEntry.arguments?.getString("encodedRelay") ?: return@composable
            val groupId = backStackEntry.arguments?.getString("groupId") ?: return@composable
            val scrollToMessageId = backStackEntry.arguments?.getString("scrollTo")
            val relayUrl = String(
                android.util.Base64.decode(encodedRelay, android.util.Base64.URL_SAFE),
                Charsets.UTF_8
            )
            val groupRoomViewModel: cooking.zap.app.viewmodel.GroupRoomViewModel = viewModel()
            // Pre-compute from current repo state so the first composition doesn't flash
            // the join screen for groups the user has already joined.
            val initialRoom = remember(relayUrl, groupId) {
                feedViewModel.groupRepo.getRoom(relayUrl, groupId)
            }
            LaunchedEffect(relayUrl, groupId) {
                groupRoomViewModel.init(groupId, relayUrl, feedViewModel.groupRepo, feedViewModel.relayPool, feedViewModel.getUserPubkey())
                feedViewModel.metadataFetcher.queueProfileFetch(feedViewModel.getUserPubkey() ?: "")
                groupListViewModel.markGroupRead(relayUrl, groupId)
            }
            // Only subscribe eagerly if the group is already joined locally —
            // otherwise messages arrive before the room exists in the repo and get
            // silently dropped.  joinGroup/silentJoin handle their own subscriptions.
            DisposableEffect(relayUrl, groupId) {
                if (initialRoom != null) {
                    groupListViewModel.subscribeToGroup(relayUrl, groupId)
                    // Re-pull replaceable state (39000/39001/39002) even if already subscribed this
                    // session, so the member list + in-context remove/ban reflect users who joined
                    // since the first subscribe.
                    groupListViewModel.refreshGroupReplaceableState(relayUrl, groupId)
                }
                onDispose {
                    groupListViewModel.markGroupRead(relayUrl, groupId)
                    groupListViewModel.unsubscribeFromGroup(relayUrl, groupId)
                }
            }
            val groupRoomContext = LocalContext.current
            val groupRoomUploadScope = rememberCoroutineScope()
            var groupRoomUploadProgress by remember { mutableStateOf<String?>(null) }
            var groupRoomZapTarget by remember { mutableStateOf<cooking.zap.app.nostr.NostrEvent?>(null) }
            var groupRoomZapInitialSats by remember { mutableStateOf<Int?>(null) }
            var showGroupRoomEmojiLibrary by remember { mutableStateOf(false) }
            val groupRoomResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val groupRoomUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()
            val groupRoomZapVersion by feedViewModel.eventRepo.zapVersion.collectAsState()
            val groupRoomZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var groupRoomZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    groupRoomZapAnimatingIds = groupRoomZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    groupRoomZapAnimatingIds = groupRoomZapAnimatingIds - eventId
                }
            }
            val isNwcConnected = feedViewModel.activeWalletProvider.hasConnection()

            if (groupRoomZapTarget != null) {
                val zapRecipient = groupRoomZapTarget!!.pubkey
                var recipientHasDmRelays by remember(zapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(zapRecipient))
                }
                if (feedViewModel.relayPool.hasDmRelays() && !recipientHasDmRelays) {
                    LaunchedEffect(zapRecipient) {
                        recipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(zapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isNwcConnected,
                    onDismiss = {
                        groupRoomZapTarget = null
                        groupRoomZapInitialSats = null
                    },
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = groupRoomZapTarget ?: return@ZapDialog
                        groupRoomZapTarget = null
                        groupRoomZapInitialSats = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && feedViewModel.relayPool.hasDmRelays() && recipientHasDmRelays,
                    initialSatsHint = groupRoomZapInitialSats,
                    recipientPubkey = groupRoomZapTarget?.pubkey,
                    recipientHasLud16 = groupRoomZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }
            val groupRoomMediaLauncher = rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia()
            ) { uris ->
                if (uris.isNotEmpty()) {
                    groupRoomUploadScope.launch {
                        val total = uris.size
                        for ((index, uri) in uris.withIndex()) {
                            try {
                                groupRoomUploadProgress = if (total > 1) "Uploading ${index + 1}/$total..." else "Uploading..."
                                val bytes = groupRoomContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                                    ?: continue
                                val mimeType = groupRoomContext.contentResolver.getType(uri) ?: "application/octet-stream"
                                val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "bin"
                                val url = feedViewModel.blossomRepo.uploadMedia(bytes, mimeType, ext, activeSigner)
                                groupRoomViewModel.appendToText(url)
                            } catch (e: MediaNotCleanException) {
                                uploadProblem = uploadErrorText(context, e)
                            } catch (_: Exception) { }
                        }
                        groupRoomUploadProgress = null
                    }
                }
            }
            val groupRoomChanges by groupListViewModel.roomChanges.collectAsState()
            val groupRoomJoined by groupListViewModel.groups.collectAsState()
            cooking.zap.app.ui.component.CloseWhenRoomIsGone(
                isHere = groupRoomJoined.any { it.relayUrl == relayUrl && it.groupId == groupId },
                onGone = {
                    // Not while another page is opening, such as after switching accounts.
                    if (navController.currentBackStackEntry == backStackEntry) navController.navigate(Routes.DM_LIST) {
                        popUpTo(Routes.DM_LIST) { inclusive = false }
                    }
                }
            )
            cooking.zap.app.ui.component.RoomChangeProblem(
                groupListViewModel,
                nameOf = { feedViewModel.eventRepo.getProfileData(it)?.displayString ?: (it.take(10) + "…") },
                relayUrl = relayUrl,
                groupId = groupId
            )
            cooking.zap.app.ui.screen.GroupRoomScreen(
                viewModel = groupRoomViewModel,
                initialRoom = initialRoom,
                scrollToMessageId = scrollToMessageId,
                relayPool = feedViewModel.relayPool,
                eventRepo = feedViewModel.eventRepo,
                signer = activeSigner,
                onBack = { navController.popBackStack() },
                onProfileClick = { pk -> navController.navigate("profile/$pk") },
                onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                onGroupDetail = { navController.navigate("group_detail/$encodedRelay/${android.net.Uri.encode(groupId)}") },
                onJoin = { groupListViewModel.joinGroup(relayUrl, groupId, activeSigner) },
                joining = groupRoomChanges.underWay(
                    relayUrl.lowercase().trimEnd('/'), groupId, cooking.zap.app.viewmodel.RoomChange.Action.JOIN,
                ),
                onAlreadyMember = { groupListViewModel.silentJoin(relayUrl, groupId, activeSigner) },
                fetchGroupPreview = { rUrl, gId -> groupListViewModel.fetchGroupPreview(rUrl, gId) },
                onPickMedia = {
                    groupRoomMediaLauncher.launch(
                        androidx.activity.result.PickVisualMediaRequest(
                            androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageAndVideo
                        )
                    )
                },
                onUploadMedia = { uris, onUrl ->
                    groupRoomUploadScope.launch {
                        val total = uris.size
                        for ((index, uri) in uris.withIndex()) {
                            try {
                                groupRoomUploadProgress = if (total > 1) "Uploading ${index + 1}/$total..." else "Uploading..."
                                val bytes = groupRoomContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                                    ?: continue
                                val mimeType = groupRoomContext.contentResolver.getType(uri) ?: "application/octet-stream"
                                val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "bin"
                                val url = feedViewModel.blossomRepo.uploadMedia(bytes, mimeType, ext, activeSigner)
                                onUrl(url)
                            } catch (e: MediaNotCleanException) {
                                uploadProblem = uploadErrorText(context, e)
                            } catch (_: Exception) { }
                        }
                        groupRoomUploadProgress = null
                    }
                },
                uploadProgress = groupRoomUploadProgress,
                myPubkey = feedViewModel.getUserPubkey(),
                onZap = { msgId, senderPubkey ->
                    groupRoomZapInitialSats = null
                    groupRoomZapTarget = cooking.zap.app.nostr.NostrEvent(
                        id = msgId,
                        pubkey = senderPubkey,
                        created_at = 0L,
                        kind = cooking.zap.app.nostr.Nip29.KIND_CHAT_MESSAGE,
                        tags = listOf(listOf("h", groupId)),
                        content = "",
                        sig = ""
                    )
                    feedViewModel.relayPool.sendToRelayOrEphemeral(
                        relayUrl,
                        cooking.zap.app.nostr.ClientMessage.req(
                            subscriptionId = "zap-rcpt-grp-${msgId.take(12)}",
                            filter = cooking.zap.app.nostr.Filter(kinds = listOf(9735), eTags = listOf(msgId))
                        ),
                        skipBadCheck = true
                    )
                },
                onZapPreset = { msgId, senderPubkey, sats ->
                    groupRoomZapInitialSats = sats
                    groupRoomZapTarget = cooking.zap.app.nostr.NostrEvent(
                        id = msgId,
                        pubkey = senderPubkey,
                        created_at = 0L,
                        kind = cooking.zap.app.nostr.Nip29.KIND_CHAT_MESSAGE,
                        tags = listOf(listOf("h", groupId)),
                        content = "",
                        sig = ""
                    )
                    feedViewModel.relayPool.sendToRelayOrEphemeral(
                        relayUrl,
                        cooking.zap.app.nostr.ClientMessage.req(
                            subscriptionId = "zap-rcpt-grp-${msgId.take(12)}",
                            filter = cooking.zap.app.nostr.Filter(kinds = listOf(9735), eTags = listOf(msgId))
                        ),
                        skipBadCheck = true
                    )
                },
                resolvedEmojis = groupRoomResolvedEmojis,
                unicodeEmojis = groupRoomUnicodeEmojis,
                zapVersion = groupRoomZapVersion,
                zapAnimatingIds = groupRoomZapAnimatingIds,
                zapInProgressIds = groupRoomZapInProgress,
                onOpenEmojiLibrary = { showGroupRoomEmojiLibrary = true },
                onFollowAuthor = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                onBlockAuthor = { pubkey -> feedViewModel.blockUser(pubkey) },
                isFollowing = { pubkey -> feedViewModel.contactRepo.isFollowing(pubkey) },
                noteActions = remember {
                    cooking.zap.app.ui.component.NoteActions(
                        nip05Repo = feedViewModel.nip05Repo,
                        onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                        onAddEmojiSet = { pk, dTag -> feedViewModel.addSetToEmojiList(pk, dTag) },
                        onRemoveEmojiSet = { pk, dTag -> feedViewModel.removeSetFromEmojiList(pk, dTag) },
                        isEmojiSetAdded = { pk, dTag ->
                            val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pk, dTag)
                            feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                        },
                        resolvedEmojisProvider = { feedViewModel.customEmojiRepo.resolvedEmojis.value },
                        unicodeEmojisProvider = { feedViewModel.customEmojiRepo.sortedUnicodeEmojis.value },
                        onOpenEmojiLibrary = { showGroupRoomEmojiLibrary = true }
                    )
                },
                onEmojiUsed = { feedViewModel.customEmojiRepo.recordEmojiUsage(it) },
                onRemoveUser = { pubkey ->
                    groupListViewModel.removeUser(relayUrl, groupId, pubkey, activeSigner)
                },
                isRemoving = groupRoomChanges.any {
                    it.relayUrl == relayUrl && it.groupId == groupId &&
                        it.action == cooking.zap.app.viewmodel.RoomChange.Action.REMOVE &&
                        it.state == cooking.zap.app.viewmodel.RoomChange.State.UnderWay
                }
            )
            if (showGroupRoomEmojiLibrary) {
                val groupRoomSheetUnicodeEmojis by feedViewModel.customEmojiRepo.unicodeEmojis.collectAsState()
                val groupRoomSheetResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
                cooking.zap.app.ui.component.EmojiLibrarySheet(
                    currentEmojis = groupRoomSheetUnicodeEmojis,
                    customEmojiMap = groupRoomSheetResolvedEmojis,
                    onAddEmojis = { emojis ->
                        emojis.forEach { feedViewModel.customEmojiRepo.addUnicodeEmoji(it) }
                        if (emojis.isNotEmpty()) pendingEmojiReactCallback?.invoke(emojis.first())
                        pendingEmojiReactCallback = null
                    },
                    onCustomEmojiPick = { shortcode ->
                        pendingEmojiReactCallback?.invoke(":$shortcode:")
                        pendingEmojiReactCallback = null
                        showGroupRoomEmojiLibrary = false
                    },
                    onDismiss = { showGroupRoomEmojiLibrary = false; pendingEmojiReactCallback = null }
                )
            }
        }

        composable(
            Routes.GROUP_DETAIL,
            arguments = listOf(
                navArgument("encodedRelay") { type = NavType.StringType },
                navArgument("groupId") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val encodedRelay = backStackEntry.arguments?.getString("encodedRelay") ?: return@composable
            val groupId = backStackEntry.arguments?.getString("groupId") ?: return@composable
            val relayUrl = String(
                android.util.Base64.decode(encodedRelay, android.util.Base64.URL_SAFE),
                Charsets.UTF_8
            )
            // Admin tools (member list + Remove & ban) gate on room.members; re-pull the latest
            // 39000/39001/39002 on open so a just-joined user appears without re-entering the room.
            val groupAlreadySubscribed = remember(relayUrl, groupId) {
                groupListViewModel.isGroupSubscribed(relayUrl, groupId)
            }
            DisposableEffect(relayUrl, groupId) {
                groupListViewModel.refreshGroupReplaceableState(relayUrl, groupId)
                onDispose {
                    // Only tear down subscriptions this screen opened standalone. When detail sits
                    // on top of an open room, that room owns the subscription and cleans it up on
                    // its own dispose — closing it here would kill the room's live updates after
                    // the user navigates back. (unsubscribeFromGroup no-ops when notifications are on.)
                    if (!groupAlreadySubscribed) {
                        groupListViewModel.unsubscribeFromGroup(relayUrl, groupId)
                    }
                }
            }
            val groupDetailContext = LocalContext.current
            val groupPictureUploadScope = rememberCoroutineScope()
            var pendingPictureCallback by remember { mutableStateOf<((String) -> Unit)?>(null) }
            val groupPictureLauncher = rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
            ) { uri ->
                val callback = pendingPictureCallback ?: return@rememberLauncherForActivityResult
                pendingPictureCallback = null
                uri ?: run { callback(""); return@rememberLauncherForActivityResult }
                groupPictureUploadScope.launch {
                    try {
                        val bytes = groupDetailContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: return@launch
                        val mimeType = groupDetailContext.contentResolver.getType(uri) ?: "image/jpeg"
                        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "jpg"
                        val url = feedViewModel.blossomRepo.uploadMedia(bytes, mimeType, ext, activeSigner)
                        callback(url)
                    } catch (e: MediaNotCleanException) {
                        uploadProblem = uploadErrorText(context, e)
                        callback("")
                    } catch (_: Exception) { callback("") }
                }
            }
            cooking.zap.app.ui.screen.GroupDetailScreen(
                groupId = groupId,
                relayUrl = relayUrl,
                groupListViewModel = groupListViewModel,
                eventRepo = feedViewModel.eventRepo,
                myPubkey = feedViewModel.getUserPubkey(),
                signer = activeSigner,
                relayPool = feedViewModel.relayPool,
                onBack = { navController.popBackStack() },
                onGone = {
                    // Not while another page is opening, such as after switching accounts.
                    if (navController.currentBackStackEntry == backStackEntry) navController.navigate(Routes.DM_LIST) {
                        popUpTo(Routes.DM_LIST) { inclusive = false }
                    }
                },
                onPickPicture = { callback ->
                    pendingPictureCallback = callback
                    groupPictureLauncher.launch(
                        androidx.activity.result.PickVisualMediaRequest(
                            androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                        )
                    )
                },
                onReports = {
                    navController.navigate("reports?groupId=${android.net.Uri.encode(groupId)}")
                }
            )
        }

        composable(
            Routes.REPORTS,
            arguments = listOf(navArgument("groupId") {
                type = NavType.StringType; nullable = true; defaultValue = null
            })
        ) { backStackEntry ->
            val scopedGroupId = backStackEntry.arguments?.getString("groupId")?.takeIf { it.isNotEmpty() }
            val reportsViewModel: cooking.zap.app.viewmodel.ReportsViewModel = viewModel()
            val reportsPubkey = feedViewModel.getUserPubkey()
            LaunchedEffect(scopedGroupId, reportsPubkey) {
                reportsViewModel.init(
                    feedViewModel.relayPool,
                    feedViewModel.metadataFetcher,
                    reportsPubkey,
                    scopedGroupId,
                )
            }
            fun encodeRelay(relay: String) = android.util.Base64.encodeToString(
                relay.toByteArray(Charsets.UTF_8),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
            )
            cooking.zap.app.ui.screen.ReportsScreen(
                viewModel = reportsViewModel,
                eventRepo = feedViewModel.eventRepo,
                onBack = { navController.popBackStack() },
                groupNameFor = { gid ->
                    feedViewModel.groupRepo.getRelayForGroup(gid)
                        ?.let { relay -> feedViewModel.groupRepo.getRoom(relay, gid)?.metadata?.name }
                },
                onOpenReportedUser = { gid, reportedPubkey ->
                    if (gid != null) {
                        // Land on the group's member list, where the existing kick/Remove & ban lives.
                        val relay = feedViewModel.groupRepo.getRelayForGroup(gid)
                            ?: cooking.zap.app.relay.RelayConfig.MEMBERS_RELAY
                        navController.navigate("group_detail/${encodeRelay(relay)}/${android.net.Uri.encode(gid)}")
                    } else {
                        navController.navigate("profile/$reportedPubkey")
                    }
                },
                onOpenReportedMessage = { gid, eventId ->
                    val relay = feedViewModel.groupRepo.getRelayForGroup(gid)
                        ?: cooking.zap.app.relay.RelayConfig.MEMBERS_RELAY
                    navController.navigate(
                        "group_room/${encodeRelay(relay)}/${android.net.Uri.encode(gid)}?scrollTo=${android.net.Uri.encode(eventId)}"
                    )
                },
            )
        }

        composable(
            Routes.THREAD,
            arguments = listOf(
                navArgument("eventId") { type = NavType.StringType },
                navArgument("relays") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            )
        ) { backStackEntry ->
            val eventId = backStackEntry.arguments?.getString("eventId") ?: return@composable
            val linkRelays = backStackEntry.arguments?.getString("relays")?.split(",").orEmpty()
            val threadViewModel: ThreadViewModel = viewModel()
            LaunchedEffect(eventId) {
                feedViewModel.pauseEngagement()
                if (biteDeletion != null) BitesWiring.openedByLink(eventId, linkRelays)
                threadViewModel.loadThread(
                    eventId = eventId,
                    eventRepo = feedViewModel.eventRepo,
                    relayPool = feedViewModel.relayPool,
                    outboxRouter = feedViewModel.outboxRouter,
                    subManager = feedViewModel.subManager,
                    metadataFetcher = feedViewModel.metadataFetcher,
                    muteRepo = feedViewModel.muteRepo,
                    topRelayUrls = feedViewModel.getScoredRelays().take(5).map { it.url },
                    relayListRepo = feedViewModel.relayListRepo,
                    relayHintStore = feedViewModel.relayHintStore,
                    spamClassifier = feedViewModel.nspamClassifier,
                    spamAuthorCache = feedViewModel.spamAuthorCache,
                    safetyPrefs = feedViewModel.safetyPrefs,
                    contactRepo = feedViewModel.contactRepo,
                    findClip = biteDeletion?.let { deletion ->
                        { id -> BitesWiring.findClip(feedViewModel, deletion, id, linkRelays) }
                    },
                )
                // Returning from the reply composer: scroll to the reply we just
                // published, since chronological ordering can put it below the fold.
                composeViewModel.consumeLastPublishedReplyId()?.let { newReplyId ->
                    threadViewModel.requestScrollTo(newReplyId)
                }
            }
            androidx.compose.runtime.DisposableEffect(Unit) {
                onDispose { feedViewModel.resumeEngagement() }
            }
            var threadZapTarget by remember { mutableStateOf<NostrEvent?>(null) }
            val threadZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var threadZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val isNwcConnected = feedViewModel.activeWalletProvider.hasConnection()
            var showThreadEmojiLibrary by remember { mutableStateOf(false) }

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    threadZapAnimatingIds = threadZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    threadZapAnimatingIds = threadZapAnimatingIds - eventId
                }
            }

            if (threadZapTarget != null) {
                val threadZapRecipient = threadZapTarget!!.pubkey
                val threadUserHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var threadRecipientHasDmRelays by remember(threadZapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(threadZapRecipient))
                }
                if (threadUserHasDmRelays && !threadRecipientHasDmRelays) {
                    LaunchedEffect(threadZapRecipient) {
                        threadRecipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(threadZapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isNwcConnected,
                    onDismiss = { threadZapTarget = null },
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = threadZapTarget ?: return@ZapDialog
                        threadZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && threadUserHasDmRelays && threadRecipientHasDmRelays,
                    forcePrivate = threadZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    recipientPubkey = threadZapTarget?.pubkey,
                    recipientHasLud16 = threadZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }
            val threadSetListedIds by feedViewModel.bookmarkSetRepo.allListedEventIds.collectAsState()
            val threadBookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
            val threadListedIds = remember(threadSetListedIds, threadBookmarkedIds) { threadSetListedIds + threadBookmarkedIds }
            val threadPinnedIds by feedViewModel.pinRepo.pinnedIds.collectAsState()
            val threadResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val threadUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()
            // A kind 22 Bite has no page of its own, so its link opens here. It's kept once found,
            // because deleting it takes it out of the thread.
            if (biteDeletion != null) {
                val threadRoot by threadViewModel.rootEvent.collectAsState()
                val clip = remember(eventId) { arrayOfNulls<NostrEvent>(1) }
                threadRoot?.takeIf { it.id == eventId && BiteRules.isClipKind(it.kind) }?.let { clip[0] = it }
                val bitePage = cooking.zap.app.ui.screen.rememberBitePage(
                    clip[0], { BitesWiring.seenOn(feedViewModel, it) }, biteDeletion, BitesWiring.deleted, eventId,
                )
                if (bitePage.page != BitePage.SHOWN) {
                    cooking.zap.app.ui.screen.BitePageScreen(
                        bitePage,
                        onBack = { navController.popBackStack() },
                        onMoreBites = { navController.openBites() },
                    )
                    return@composable
                }
            }
            ThreadScreen(
                viewModel = threadViewModel,
                eventRepo = feedViewModel.eventRepo,
                contactRepo = feedViewModel.contactRepo,
                relayInfoRepo = feedViewModel.relayInfoRepo,
                nip05Repo = feedViewModel.nip05Repo,
                userPubkey = feedViewModel.getUserPubkey(),
                onBack = { navController.popBackStack() },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onProfileClick = { pubkey ->
                    navController.navigate("profile/$pubkey")
                },
                onNoteClick = { event ->
                    navController.navigate("thread/${event.id}")
                },
                onQuotedNoteClick = { eventId ->
                    navController.navigate("thread/$eventId")
                },
                onReact = { event, emoji ->
                    feedViewModel.toggleReaction(event, emoji)
                },
                onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                onRepost = { event ->
                    feedViewModel.sendRepost(event)
                },
                onQuote = { event ->
                    quoteTarget = event
                    replyTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onToggleFollow = { pubkey ->
                    feedViewModel.toggleFollow(pubkey)
                },
                onBlockUser = { pubkey ->
                    feedViewModel.blockUser(pubkey)
                },
                onZap = { event -> threadZapTarget = event },
                onZapInstant = { event ->
                    if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                        val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                        val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                        feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                    } else {
                        threadZapTarget = event
                    }
                },
                zapAnimatingIds = threadZapAnimatingIds,
                zapInProgressIds = threadZapInProgress,
                listedIds = threadListedIds,
                pinnedIds = threadPinnedIds,
                onTogglePin = { eventId -> feedViewModel.togglePin(eventId) },
                onDeleteEvent = { eventId, kind -> feedViewModel.deleteEvent(eventId, kind) },
                onAddToList = { eventId -> addToListEventId = eventId },
                onHashtagClick = { tag ->
                    navController.navigate("hashtag/${java.net.URLEncoder.encode(tag, "UTF-8")}")
                },
                onRelayClick = { url ->
                    feedViewModel.setSelectedRelay(url)
                    feedViewModel.setFeedType(FeedType.RELAY)
                    navController.popBackStack(Routes.FEED, inclusive = false)
                },
                onArticleClick = { kind, author, dTag ->
                    navController.openArticleOrRecipe(feedViewModel.eventRepo, kind, author, dTag)
                },
                onVideoClick = { kind, author, dTag ->
                    navController.navigate(Routes.video(kind, author, dTag))
                },
                translationRepo = feedViewModel.translationRepo,
                autoTranslate = feedViewModel.interfacePrefs.isAutoTranslate(),
                resolvedEmojis = threadResolvedEmojis,
                unicodeEmojis = threadUnicodeEmojis,
                onOpenEmojiLibrary = { showThreadEmojiLibrary = true },
                onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                onZapInstead = feedViewModel.zapInsteadAction,
                onGroupRoom = { relayUrl, groupId ->
                    val encodedRelay = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(relayUrl.toByteArray())
                    navController.navigate("group_room/$encodedRelay/${android.net.Uri.encode(groupId)}")
                },
                onLiveStreamClick = { hostPubkey, dTag, relayHint ->
                    val route = buildString {
                        append("live_stream/$hostPubkey/${android.net.Uri.encode(dTag)}")
                        if (relayHint != null) append("?relayHint=${android.net.Uri.encode(relayHint)}")
                    }
                    navController.navigate(route)
                },
                fetchGroupPreview = { relayUrl, groupId -> groupListViewModel.fetchGroupPreview(relayUrl, groupId) },
                onAddEmojiSet = { pubkey, dTag -> feedViewModel.addSetToEmojiList(pubkey, dTag) },
                onRemoveEmojiSet = { pubkey, dTag -> feedViewModel.removeSetFromEmojiList(pubkey, dTag) },
                isEmojiSetAdded = { pubkey, dTag ->
                    val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pubkey, dTag)
                    feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                },
                canPrivateZapFor = { event ->
                    feedViewModel.hasLocalKeypair &&
                        feedViewModel.relayPool.hasDmRelays() &&
                        feedViewModel.relayListRepo.hasDmRelays(event.pubkey)
                },
                onAskCheffy = { noteReviewTarget = it }
            )

            if (showThreadEmojiLibrary) {
                cooking.zap.app.ui.component.EmojiLibrarySheet(
                    currentEmojis = threadUnicodeEmojis,
                    customEmojiMap = threadResolvedEmojis,
                    onAddEmojis = { emojis ->
                        emojis.forEach { feedViewModel.customEmojiRepo.addUnicodeEmoji(it) }
                        if (emojis.isNotEmpty()) pendingEmojiReactCallback?.invoke(emojis.first())
                        pendingEmojiReactCallback = null
                    },
                    onCustomEmojiPick = { shortcode ->
                        pendingEmojiReactCallback?.invoke(":$shortcode:")
                        pendingEmojiReactCallback = null
                        showThreadEmojiLibrary = false
                    },
                    onDismiss = { showThreadEmojiLibrary = false; pendingEmojiReactCallback = null }
                )
            }
        }

        composable(
            Routes.HASHTAG_FEED,
            arguments = listOf(navArgument("tag") { type = NavType.StringType })
        ) { backStackEntry ->
            val encodedTag = backStackEntry.arguments?.getString("tag") ?: return@composable
            val tag = java.net.URLDecoder.decode(encodedTag, "UTF-8")
            val hashtagFeedViewModel: HashtagFeedViewModel = viewModel()
            LaunchedEffect(tag) {
                hashtagFeedViewModel.loadHashtag(
                    tag = tag,
                    relayPool = feedViewModel.relayPool,
                    eventRepo = feedViewModel.eventRepo,
                    muteRepo = feedViewModel.muteRepo,
                    outboxRouter = feedViewModel.outboxRouter,
                    relayScoreBoard = feedViewModel.relayScoreBoard
                )
            }
            var hashtagZapTarget by remember { mutableStateOf<NostrEvent?>(null) }
            val hashtagZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var hashtagZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val isHashtagNwcConnected = feedViewModel.activeWalletProvider.hasConnection()

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    hashtagZapAnimatingIds = hashtagZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    hashtagZapAnimatingIds = hashtagZapAnimatingIds - eventId
                }
            }

            if (hashtagZapTarget != null) {
                val hashtagZapRecipient = hashtagZapTarget!!.pubkey
                val hashtagUserHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var hashtagRecipientHasDmRelays by remember(hashtagZapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(hashtagZapRecipient))
                }
                if (hashtagUserHasDmRelays && !hashtagRecipientHasDmRelays) {
                    LaunchedEffect(hashtagZapRecipient) {
                        hashtagRecipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(hashtagZapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isHashtagNwcConnected,
                    onDismiss = { hashtagZapTarget = null },
                    forcePrivate = hashtagZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = hashtagZapTarget ?: return@ZapDialog
                        hashtagZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && hashtagUserHasDmRelays && hashtagRecipientHasDmRelays,
                    recipientPubkey = hashtagZapTarget?.pubkey,
                    recipientHasLud16 = hashtagZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            val hashtagNoteActions = remember(feedViewModel.getUserPubkey(), feedViewModel.zapInsteadAction) {
                cooking.zap.app.ui.component.NoteActions(
                    onReply = { event ->
                        replyTarget = event
                        quoteTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                    onRepost = { event -> feedViewModel.sendRepost(event) },
                    onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                    onQuote = { event ->
                        quoteTarget = event
                        replyTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onZap = { event -> hashtagZapTarget = event },
                    onZapInstant = { event ->
                        if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                            val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                            val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                            feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                        } else {
                            hashtagZapTarget = event
                        }
                    },
                    onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                    onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                    onAddToList = { eventId -> addToListEventId = eventId },
                    onFollowAuthor = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                    onBlockAuthor = { pubkey -> feedViewModel.blockUser(pubkey) },
                    onPin = { eventId -> feedViewModel.togglePin(eventId) },
                    isFollowing = { pubkey -> feedViewModel.contactRepo.isFollowing(pubkey) },
                    userPubkey = feedViewModel.getUserPubkey(),
                    nip05Repo = feedViewModel.nip05Repo,
                    onHashtagClick = { clickedTag ->
                        navController.navigate("hashtag/${java.net.URLEncoder.encode(clickedTag, "UTF-8")}")
                    },
                    onRelayClick = { url ->
                        feedViewModel.setSelectedRelay(url)
                        feedViewModel.setFeedType(FeedType.RELAY)
                        navController.popBackStack(Routes.FEED, inclusive = false)
                    },
                    onArticleClick = { kind, author, dTag ->
                        navController.openArticleOrRecipe(feedViewModel.eventRepo, kind, author, dTag)
                    },
                    onVideoClick = { kind, author, dTag ->
                        navController.navigate(Routes.video(kind, author, dTag))
                    },
                    onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                    onZapInstead = feedViewModel.zapInsteadAction,
                    onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                    onGroupRoom = { relayUrl, groupId ->
                        val encoded = android.util.Base64.encodeToString(
                            relayUrl.toByteArray(Charsets.UTF_8),
                            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                        )
                        navController.navigate("group_room/$encoded/${android.net.Uri.encode(groupId)}")
                    },
                    groupMetadataProvider = { relayUrl, groupId -> feedViewModel.groupRepo.getRoom(relayUrl, groupId)?.metadata },
                    fetchGroupPreview = { relayUrl, groupId -> groupListViewModel.fetchGroupPreview(relayUrl, groupId) },
                    onAddEmojiSet = { pubkey, dTag -> feedViewModel.addSetToEmojiList(pubkey, dTag) },
                    onRemoveEmojiSet = { pubkey, dTag -> feedViewModel.removeSetFromEmojiList(pubkey, dTag) },
                    isEmojiSetAdded = { pubkey, dTag ->
                        val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pubkey, dTag)
                        feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                    },
                    resolvedEmojisProvider = { feedViewModel.customEmojiRepo.resolvedEmojis.value },
                    unicodeEmojisProvider = { feedViewModel.customEmojiRepo.sortedUnicodeEmojis.value }
                )
            }
            val interestSets by feedViewModel.interestRepo.sets.collectAsState()
            val interestSetsFetched by feedViewModel.interestSetsFetched.collectAsState()
            LaunchedEffect(Unit) {
                feedViewModel.fetchInterestSetsIfMissing()
            }
            HashtagFeedScreen(
                viewModel = hashtagFeedViewModel,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = feedViewModel.getUserPubkey(),
                noteActions = hashtagNoteActions,
                interestSets = interestSets,
                interestSetsLoaded = interestSetsFetched,
                onFollowHashtag = { dTag -> feedViewModel.followHashtag(tag, dTag) },
                onUnfollowHashtag = { dTag -> feedViewModel.unfollowHashtag(tag, dTag) },
                onCreateDefaultSet = {
                    feedViewModel.createInterestSet("Interests")
                    feedViewModel.followHashtag(tag, "interests")
                },
                nip05Repo = feedViewModel.nip05Repo,
                translationRepo = feedViewModel.translationRepo,
                autoTranslate = feedViewModel.interfacePrefs.isAutoTranslate(),
                onHashtagPicker = {
                    feedViewModel.requestHashtagPicker()
                    navController.popBackStack()
                },
                onBack = { navController.popBackStack() },
                onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                zapAnimatingIds = hashtagZapAnimatingIds,
                zapInProgressIds = hashtagZapInProgress
            )
        }

        composable(
            Routes.HASHTAG_SET_FEED,
            arguments = listOf(
                navArgument("name") { type = NavType.StringType },
                navArgument("tags") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val encodedName = backStackEntry.arguments?.getString("name") ?: return@composable
            val encodedTags = backStackEntry.arguments?.getString("tags") ?: return@composable
            val name = java.net.URLDecoder.decode(encodedName, "UTF-8")
            val tags = java.net.URLDecoder.decode(encodedTags, "UTF-8").split(",").filter { it.isNotBlank() }
            if (tags.isEmpty()) return@composable

            val hashtagFeedViewModel: HashtagFeedViewModel = viewModel()
            LaunchedEffect(tags) {
                hashtagFeedViewModel.loadHashtags(
                    tags = tags,
                    name = name,
                    relayPool = feedViewModel.relayPool,
                    eventRepo = feedViewModel.eventRepo,
                    muteRepo = feedViewModel.muteRepo,
                    outboxRouter = feedViewModel.outboxRouter,
                    relayScoreBoard = feedViewModel.relayScoreBoard
                )
            }
            var setFeedZapTarget by remember { mutableStateOf<NostrEvent?>(null) }
            val setFeedZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var setFeedZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val isSetFeedNwcConnected = feedViewModel.activeWalletProvider.hasConnection()

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    setFeedZapAnimatingIds = setFeedZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    setFeedZapAnimatingIds = setFeedZapAnimatingIds - eventId
                }
            }

            if (setFeedZapTarget != null) {
                val setFeedZapRecipient = setFeedZapTarget!!.pubkey
                val setFeedUserHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var setFeedRecipientHasDmRelays by remember(setFeedZapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(setFeedZapRecipient))
                }
                if (setFeedUserHasDmRelays && !setFeedRecipientHasDmRelays) {
                    LaunchedEffect(setFeedZapRecipient) {
                        setFeedRecipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(setFeedZapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isSetFeedNwcConnected,
                    onDismiss = { setFeedZapTarget = null },
                    forcePrivate = setFeedZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = setFeedZapTarget ?: return@ZapDialog
                        setFeedZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && setFeedUserHasDmRelays && setFeedRecipientHasDmRelays,
                    recipientPubkey = setFeedZapTarget?.pubkey,
                    recipientHasLud16 = setFeedZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            val setFeedNoteActions = remember(feedViewModel.getUserPubkey(), feedViewModel.zapInsteadAction) {
                cooking.zap.app.ui.component.NoteActions(
                    onReply = { event ->
                        replyTarget = event
                        quoteTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                    onRepost = { event -> feedViewModel.sendRepost(event) },
                    onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                    onQuote = { event ->
                        quoteTarget = event
                        replyTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onZap = { event -> setFeedZapTarget = event },
                    onZapInstant = { event ->
                        if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                            val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                            val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                            feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                        } else {
                            setFeedZapTarget = event
                        }
                    },
                    onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                    onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                    onAddToList = { eventId -> addToListEventId = eventId },
                    onFollowAuthor = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                    onBlockAuthor = { pubkey -> feedViewModel.blockUser(pubkey) },
                    onPin = { eventId -> feedViewModel.togglePin(eventId) },
                    isFollowing = { pubkey -> feedViewModel.contactRepo.isFollowing(pubkey) },
                    userPubkey = feedViewModel.getUserPubkey(),
                    nip05Repo = feedViewModel.nip05Repo,
                    onHashtagClick = { clickedTag ->
                        navController.navigate("hashtag/${java.net.URLEncoder.encode(clickedTag, "UTF-8")}")
                    },
                    onRelayClick = { url ->
                        feedViewModel.setSelectedRelay(url)
                        feedViewModel.setFeedType(FeedType.RELAY)
                        navController.popBackStack(Routes.FEED, inclusive = false)
                    },
                    onArticleClick = { kind, author, dTag ->
                        navController.openArticleOrRecipe(feedViewModel.eventRepo, kind, author, dTag)
                    },
                    onVideoClick = { kind, author, dTag ->
                        navController.navigate(Routes.video(kind, author, dTag))
                    },
                    onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                    onZapInstead = feedViewModel.zapInsteadAction,
                    onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                    onGroupRoom = { relayUrl, groupId ->
                        val encoded = android.util.Base64.encodeToString(
                            relayUrl.toByteArray(Charsets.UTF_8),
                            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                        )
                        navController.navigate("group_room/$encoded/${android.net.Uri.encode(groupId)}")
                    },
                    groupMetadataProvider = { relayUrl, groupId -> feedViewModel.groupRepo.getRoom(relayUrl, groupId)?.metadata },
                    fetchGroupPreview = { relayUrl, groupId -> groupListViewModel.fetchGroupPreview(relayUrl, groupId) },
                    onAddEmojiSet = { pubkey, dTag -> feedViewModel.addSetToEmojiList(pubkey, dTag) },
                    onRemoveEmojiSet = { pubkey, dTag -> feedViewModel.removeSetFromEmojiList(pubkey, dTag) },
                    isEmojiSetAdded = { pubkey, dTag ->
                        val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pubkey, dTag)
                        feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                    },
                    resolvedEmojisProvider = { feedViewModel.customEmojiRepo.resolvedEmojis.value },
                    unicodeEmojisProvider = { feedViewModel.customEmojiRepo.sortedUnicodeEmojis.value }
                )
            }
            val interestSets by feedViewModel.interestRepo.sets.collectAsState()
            val interestSetsFetched by feedViewModel.interestSetsFetched.collectAsState()
            LaunchedEffect(Unit) {
                feedViewModel.fetchInterestSetsIfMissing()
            }
            HashtagFeedScreen(
                viewModel = hashtagFeedViewModel,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = feedViewModel.getUserPubkey(),
                noteActions = setFeedNoteActions,
                interestSets = interestSets,
                interestSetsLoaded = interestSetsFetched,
                onFollowHashtag = { dTag -> tags.forEach { feedViewModel.followHashtag(it, dTag) } },
                onUnfollowHashtag = { dTag -> tags.forEach { feedViewModel.unfollowHashtag(it, dTag) } },
                onCreateDefaultSet = {
                    feedViewModel.createInterestSet("Interests")
                    tags.forEach { feedViewModel.followHashtag(it, "interests") }
                },
                nip05Repo = feedViewModel.nip05Repo,
                translationRepo = feedViewModel.translationRepo,
                autoTranslate = feedViewModel.interfacePrefs.isAutoTranslate(),
                onHashtagPicker = {
                    feedViewModel.requestHashtagPicker()
                    navController.popBackStack()
                },
                onBack = { navController.popBackStack() },
                onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                zapAnimatingIds = setFeedZapAnimatingIds,
                zapInProgressIds = setFeedZapInProgress
            )
        }

        composable(
            Routes.ARTICLE,
            arguments = listOf(
                navArgument("kind") { type = NavType.IntType },
                navArgument("author") { type = NavType.StringType },
                navArgument("dTag") { type = NavType.StringType },
                navArgument("relayHint") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            val kind = backStackEntry.arguments?.getInt("kind") ?: return@composable
            val author = backStackEntry.arguments?.getString("author") ?: return@composable
            // Navigation has already decoded it (see Routes.encodePathArg).
            val dTag = backStackEntry.arguments?.getString("dTag") ?: return@composable
            val relayHint = backStackEntry.arguments?.getString("relayHint")
            val articleViewModel: ArticleViewModel = viewModel()
            val isRecipe by articleViewModel.isRecipe.collectAsState()
            if (isRecipe) {
                // Replaces this screen, so Back doesn't return to it. Only while it's
                // on top: a recipe can still arrive while the screen is closing.
                LaunchedEffect(Unit) {
                    if (navController.currentBackStackEntry?.id == backStackEntry.id) {
                        navController.navigate(Routes.recipe(author, dTag)) {
                            popUpTo(Routes.ARTICLE) { inclusive = true }
                        }
                    }
                }
                return@composable
            }
            LaunchedEffect(kind, author, dTag) {
                articleViewModel.loadArticle(
                    kind, author, dTag, feedViewModel.eventRepo, feedViewModel.recipeRepo, feedViewModel.relayPool,
                    listOfNotNull(relayHint)
                )
                val articleEvent = feedViewModel.eventRepo.findAddressableEvent(kind, author, dTag)
                articleViewModel.loadComments(
                    author = author,
                    dTag = dTag,
                    articleEventId = articleEvent?.id,
                    eventRepo = feedViewModel.eventRepo,
                    relayPool = feedViewModel.relayPool,
                    outboxRouter = feedViewModel.outboxRouter,
                    subManager = feedViewModel.subManager,
                    metadataFetcher = feedViewModel.metadataFetcher,
                    topRelayUrls = feedViewModel.getScoredRelays().take(5).map { it.url },
                    relayListRepo = feedViewModel.relayListRepo,
                    relayHintStore = feedViewModel.relayHintStore
                )
            }
            var articleZapTarget by remember { mutableStateOf<cooking.zap.app.nostr.NostrEvent?>(null) }
            val articleZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var articleZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val isNwcConnected = feedViewModel.activeWalletProvider.hasConnection()
            val articleSetListedIds by feedViewModel.bookmarkSetRepo.allListedEventIds.collectAsState()
            val articleBookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
            val articleListedIds = remember(articleSetListedIds, articleBookmarkedIds) { articleSetListedIds + articleBookmarkedIds }
            val articlePinnedIds by feedViewModel.pinRepo.pinnedIds.collectAsState()
            val articleResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val articleUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()
            var showArticleEmojiLibrary by remember { mutableStateOf(false) }

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    articleZapAnimatingIds = articleZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    articleZapAnimatingIds = articleZapAnimatingIds - eventId
                }
            }

            if (articleZapTarget != null) {
                val zapRecipient = articleZapTarget!!.pubkey
                val articleUserHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var articleRecipientHasDmRelays by remember(zapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(zapRecipient))
                }
                if (articleUserHasDmRelays && !articleRecipientHasDmRelays) {
                    LaunchedEffect(zapRecipient) {
                        articleRecipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(zapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isNwcConnected,
                    onDismiss = { articleZapTarget = null },
                    forcePrivate = articleZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = articleZapTarget ?: return@ZapDialog
                        articleZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && articleUserHasDmRelays && articleRecipientHasDmRelays,
                    recipientPubkey = articleZapTarget?.pubkey,
                    recipientHasLud16 = articleZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            val articleNoteActions = remember(feedViewModel.getUserPubkey(), feedViewModel.zapInsteadAction) {
                cooking.zap.app.ui.component.NoteActions(
                    onReply = { event ->
                        replyTarget = event
                        quoteTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                    onRepost = { event -> feedViewModel.sendRepost(event) },
                    onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                    onQuote = { event ->
                        quoteTarget = event
                        replyTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onZap = { event -> articleZapTarget = event },
                    onZapInstant = { event ->
                        if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                            val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                            val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                            feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                        } else {
                            articleZapTarget = event
                        }
                    },
                    onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                    onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                    onAddToList = { eventId -> addToListEventId = eventId },
                    onFollowAuthor = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                    onBlockAuthor = { pubkey -> feedViewModel.blockUser(pubkey) },
                    onPin = { eventId -> feedViewModel.togglePin(eventId) },
                    isFollowing = { pubkey -> feedViewModel.contactRepo.isFollowing(pubkey) },
                    userPubkey = feedViewModel.getUserPubkey(),
                    nip05Repo = feedViewModel.nip05Repo,
                    onHashtagClick = { tag ->
                        navController.navigate("hashtag/${java.net.URLEncoder.encode(tag, "UTF-8")}")
                    },
                    onArticleClick = { k, a, d ->
                        navController.openArticleOrRecipe(feedViewModel.eventRepo, k, a, d)
                    },
                    onVideoClick = { kind, author, dTag ->
                        navController.navigate(Routes.video(kind, author, dTag))
                    },
                    onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                    onZapInstead = feedViewModel.zapInsteadAction,
                    onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                    onGroupRoom = { relayUrl, groupId ->
                        val encoded = android.util.Base64.encodeToString(
                            relayUrl.toByteArray(Charsets.UTF_8),
                            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                        )
                        navController.navigate("group_room/$encoded/${android.net.Uri.encode(groupId)}")
                    },
                    groupMetadataProvider = { relayUrl, groupId -> feedViewModel.groupRepo.getRoom(relayUrl, groupId)?.metadata },
                    fetchGroupPreview = { relayUrl, groupId -> groupListViewModel.fetchGroupPreview(relayUrl, groupId) },
                    onAddEmojiSet = { pubkey, dTag -> feedViewModel.addSetToEmojiList(pubkey, dTag) },
                    onRemoveEmojiSet = { pubkey, dTag -> feedViewModel.removeSetFromEmojiList(pubkey, dTag) },
                    isEmojiSetAdded = { pubkey, dTag ->
                        val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pubkey, dTag)
                        feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                    },
                    resolvedEmojisProvider = { feedViewModel.customEmojiRepo.resolvedEmojis.value },
                    unicodeEmojisProvider = { feedViewModel.customEmojiRepo.sortedUnicodeEmojis.value },
                    onOpenEmojiLibrary = { showArticleEmojiLibrary = true }
                )
            }

            ArticleScreen(
                viewModel = articleViewModel,
                address = cooking.zap.app.repo.DeletedEventsRepository.addressCoord(kind, author, dTag),
                eventRepo = feedViewModel.eventRepo,
                onBack = { navController.popBackStack() },
                onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                onHashtagClick = { tag ->
                    navController.navigate("hashtag/${java.net.URLEncoder.encode(tag, "UTF-8")}")
                },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                onRepost = { event -> feedViewModel.sendRepost(event) },
                onQuote = { event ->
                    quoteTarget = event
                    replyTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onZap = { event -> articleZapTarget = event },
                onZapInstant = { event ->
                    if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                        val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                        val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                        feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                    } else {
                        articleZapTarget = event
                    }
                },
                onAddToList = { eventId -> addToListEventId = eventId },
                noteActions = articleNoteActions,
                zapAnimatingIds = articleZapAnimatingIds,
                zapInProgressIds = articleZapInProgress,
                listedIds = articleListedIds,
                pinnedIds = articlePinnedIds,
                userPubkey = feedViewModel.getUserPubkey(),
                resolvedEmojis = articleResolvedEmojis,
                unicodeEmojis = articleUnicodeEmojis,
                onOpenEmojiLibrary = { showArticleEmojiLibrary = true }
            )

            if (showArticleEmojiLibrary) {
                cooking.zap.app.ui.component.EmojiLibrarySheet(
                    currentEmojis = articleUnicodeEmojis,
                    customEmojiMap = articleResolvedEmojis,
                    onAddEmojis = { emojis ->
                        emojis.forEach { feedViewModel.customEmojiRepo.addUnicodeEmoji(it) }
                        if (emojis.isNotEmpty()) pendingEmojiReactCallback?.invoke(emojis.first())
                        pendingEmojiReactCallback = null
                    },
                    onCustomEmojiPick = { shortcode ->
                        pendingEmojiReactCallback?.invoke(":$shortcode:")
                        pendingEmojiReactCallback = null
                        showArticleEmojiLibrary = false
                    },
                    onDismiss = { showArticleEmojiLibrary = false; pendingEmojiReactCallback = null }
                )
            }
        }

        composable(
            Routes.VIDEO,
            arguments = listOf(
                navArgument("kind") { type = NavType.IntType },
                navArgument("author") { type = NavType.StringType },
                navArgument("dTag") { type = NavType.StringType },
                navArgument("relayHint") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            val kind = backStackEntry.arguments?.getInt("kind") ?: return@composable
            val author = backStackEntry.arguments?.getString("author") ?: return@composable
            val dTag = java.net.URLDecoder.decode(
                backStackEntry.arguments?.getString("dTag") ?: return@composable, "UTF-8"
            )
            val relayHint = backStackEntry.arguments?.getString("relayHint")
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            val videoViewModel: VideoViewModel = viewModel()
            LaunchedEffect(kind, author, dTag) {
                videoViewModel.loadVideo(
                    kind = kind,
                    author = author,
                    dTag = dTag,
                    relayHints = listOfNotNull(relayHint),
                    eventRepo = feedViewModel.eventRepo,
                    relayPool = feedViewModel.relayPool,
                    subManager = feedViewModel.subManager,
                    relayListRepo = feedViewModel.relayListRepo,
                    relayHintStore = feedViewModel.relayHintStore
                )
                val videoEvent = videoViewModel.video.value
                videoViewModel.loadComments(
                    kind = kind,
                    author = author,
                    dTag = dTag,
                    videoEventId = videoEvent?.id,
                    eventRepo = feedViewModel.eventRepo,
                    relayPool = feedViewModel.relayPool,
                    outboxRouter = feedViewModel.outboxRouter,
                    subManager = feedViewModel.subManager,
                    metadataFetcher = feedViewModel.metadataFetcher,
                    topRelayUrls = feedViewModel.getScoredRelays().take(5).map { it.url },
                    relayListRepo = feedViewModel.relayListRepo,
                    relayHintStore = feedViewModel.relayHintStore
                )
            }
            var videoZapTarget by remember { mutableStateOf<cooking.zap.app.nostr.NostrEvent?>(null) }
            val videoZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var videoZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val videoSetListedIds by feedViewModel.bookmarkSetRepo.allListedEventIds.collectAsState()
            val videoBookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
            val videoListedIds = remember(videoSetListedIds, videoBookmarkedIds) { videoSetListedIds + videoBookmarkedIds }
            val videoResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val videoUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()
            var showVideoEmojiLibrary by remember { mutableStateOf(false) }

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    videoZapAnimatingIds = videoZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    videoZapAnimatingIds = videoZapAnimatingIds - eventId
                }
            }

            if (videoZapTarget != null) {
                ZapDialog(
                    isWalletConnected = feedViewModel.activeWalletProvider.hasConnection(),
                    onDismiss = { videoZapTarget = null },
                    forcePrivate = videoZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = videoZapTarget ?: return@ZapDialog
                        videoZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    recipientPubkey = videoZapTarget?.pubkey,
                    recipientHasLud16 = videoZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            val videoNoteActions = remember(feedViewModel.getUserPubkey(), feedViewModel.zapInsteadAction) {
                cooking.zap.app.ui.component.NoteActions(
                    onReply = { event ->
                        replyTarget = event
                        quoteTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                    onRepost = { event -> feedViewModel.sendRepost(event) },
                    onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                    onQuote = { event ->
                        quoteTarget = event
                        replyTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onZap = { event -> videoZapTarget = event },
                    onZapInstant = { event ->
                        if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                            val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                            val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                            feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                        } else {
                            videoZapTarget = event
                        }
                    },
                    onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                    onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                    onAddToList = { eventId -> addToListEventId = eventId },
                    onFollowAuthor = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                    onBlockAuthor = { pubkey -> feedViewModel.blockUser(pubkey) },
                    onPin = { eventId -> feedViewModel.togglePin(eventId) },
                    isFollowing = { pubkey -> feedViewModel.contactRepo.isFollowing(pubkey) },
                    userPubkey = feedViewModel.getUserPubkey(),
                    nip05Repo = feedViewModel.nip05Repo,
                    onHashtagClick = { tag ->
                        navController.navigate("hashtag/${java.net.URLEncoder.encode(tag, "UTF-8")}")
                    },
                    onArticleClick = { k, a, d ->
                        navController.openArticleOrRecipe(feedViewModel.eventRepo, k, a, d)
                    },
                    onVideoClick = { k, a, d ->
                        navController.navigate(Routes.video(k, a, d))
                    },
                    onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                    onZapInstead = feedViewModel.zapInsteadAction,
                    onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                    onGroupRoom = { relayUrl, groupId ->
                        val encoded = android.util.Base64.encodeToString(
                            relayUrl.toByteArray(Charsets.UTF_8),
                            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
                        )
                        navController.navigate("group_room/$encoded/${android.net.Uri.encode(groupId)}")
                    },
                    groupMetadataProvider = { relayUrl, groupId -> feedViewModel.groupRepo.getRoom(relayUrl, groupId)?.metadata },
                    fetchGroupPreview = { relayUrl, groupId -> groupListViewModel.fetchGroupPreview(relayUrl, groupId) },
                    onAddEmojiSet = { pubkey, dTag -> feedViewModel.addSetToEmojiList(pubkey, dTag) },
                    onRemoveEmojiSet = { pubkey, dTag -> feedViewModel.removeSetFromEmojiList(pubkey, dTag) },
                    isEmojiSetAdded = { pubkey, dTag ->
                        val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pubkey, dTag)
                        feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                    },
                    resolvedEmojisProvider = { feedViewModel.customEmojiRepo.resolvedEmojis.value },
                    unicodeEmojisProvider = { feedViewModel.customEmojiRepo.sortedUnicodeEmojis.value },
                    onOpenEmojiLibrary = { showVideoEmojiLibrary = true }
                )
            }

            val linkedBite by videoViewModel.video.collectAsState()
            val isBite = FeatureFlags.BITES_ENABLED && BiteRules.isClipKind(linkedBite?.kind)
            if (biteDeletion != null) {
                val bitePage = cooking.zap.app.ui.screen.rememberBitePage(
                    linkedBite?.takeIf { isBite }, { BitesWiring.seenOn(feedViewModel, it, relayHint) },
                    biteDeletion, BitesWiring.deleted, link = "$kind:$author:$dTag",
                )
                if (bitePage.page != BitePage.SHOWN) {
                    cooking.zap.app.ui.screen.BitePageScreen(
                        bitePage,
                        onBack = { navController.popBackStack() },
                        onMoreBites = { navController.openBites() },
                    )
                    return@composable
                }
            }
            val biteRecipe by produceState<Nip71.Coordinate?>(null, linkedBite?.id) {
                value = if (isBite) linkedBite?.let(cooking.zap.app.bites.BiteRules::linkedRecipe)
                    ?.takeIf { cooking.zap.app.bites.BitesWiring.hasRecipe(feedViewModel.recipeRepo, it) } else null
            }
            VideoScreen(
                viewModel = videoViewModel,
                onViewRecipe = biteRecipe?.let { { navController.navigate(Routes.recipe(it.pubkey, it.dTag)) } },
                onMoreBites = if (isBite) ({ navController.openBites() }) else null,
                onDelete = deleteBite?.let { delete ->
                    linkedBite?.takeIf { isBite && canDeleteBites && it.pubkey == feedViewModel.getUserPubkey() }
                        ?.let { clip -> { delete(clip, BitesWiring.seenOn(feedViewModel, clip, relayHint)) } }
                },
                eventRepo = feedViewModel.eventRepo,
                onBack = { navController.popBackStack() },
                onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                onHashtagClick = { tag ->
                    navController.navigate("hashtag/${java.net.URLEncoder.encode(tag, "UTF-8")}")
                },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                onRepost = { event -> feedViewModel.sendRepost(event) },
                onQuote = { event ->
                    quoteTarget = event
                    replyTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onZap = { event -> videoZapTarget = event },
                onZapInstant = { event ->
                    if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                        val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                        val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                        feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                    } else {
                        videoZapTarget = event
                    }
                },
                onAddToList = { eventId -> addToListEventId = eventId },
                noteActions = videoNoteActions,
                zapAnimatingIds = videoZapAnimatingIds,
                zapInProgressIds = videoZapInProgress,
                listedIds = videoListedIds,
                userPubkey = feedViewModel.getUserPubkey(),
                resolvedEmojis = videoResolvedEmojis,
                unicodeEmojis = videoUnicodeEmojis,
                onOpenEmojiLibrary = { showVideoEmojiLibrary = true }
            )

            if (showVideoEmojiLibrary) {
                cooking.zap.app.ui.component.EmojiLibrarySheet(
                    currentEmojis = videoUnicodeEmojis,
                    customEmojiMap = videoResolvedEmojis,
                    onAddEmojis = { emojis ->
                        emojis.forEach { feedViewModel.customEmojiRepo.addUnicodeEmoji(it) }
                        if (emojis.isNotEmpty()) pendingEmojiReactCallback?.invoke(emojis.first())
                        pendingEmojiReactCallback = null
                    },
                    onCustomEmojiPick = { shortcode ->
                        pendingEmojiReactCallback?.invoke(":$shortcode:")
                        pendingEmojiReactCallback = null
                        showVideoEmojiLibrary = false
                    },
                    onDismiss = { showVideoEmojiLibrary = false; pendingEmojiReactCallback = null }
                )
            }
        }

        composable(Routes.COOKING) { entry ->
            // The recipe page underneath holds the session, so it outlives this
            // screen and a rebuilt activity. Looked up once: it can be gone
            // from the stack while this screen animates out.
            val recipeEntry = remember(entry) {
                runCatching { navController.getBackStackEntry(Routes.RECIPE_DETAIL) }.getOrNull()
            }
            val cookingViewModel: CookingViewModel? = recipeEntry?.let { viewModel(viewModelStoreOwner = it) }
            val session = cookingViewModel?.session?.collectAsState()?.value
            // By name, so a second tap can't also close the recipe page.
            val leave: () -> Unit = { navController.popBackStack(Routes.COOKING, inclusive = true) }
            if (cookingViewModel == null || session == null) {
                LaunchedEffect(Unit) { leave() }
                return@composable
            }
            CookingScreen(
                session = session,
                onExit = leave,
                onBack = { cookingViewModel.back() },
                onNext = { cookingViewModel.next() },
                onDone = {
                    cookingViewModel.finish()
                    leave()
                },
                onToggleIngredients = { cookingViewModel.toggleIngredients() },
                onAddTimer = {
                    utilitiesOpenOnTimers = true
                    showCookingUtilitiesSheet = true
                },
                timerBar = {
                    FloatingTimerBar(
                        viewModel = cookingTimerViewModel,
                        isSheetVisible = showCookingUtilitiesSheet,
                        onExpand = { showCookingUtilitiesSheet = true },
                    )
                },
            )
        }

        composable(
            Routes.RECIPE_DETAIL,
            arguments = listOf(
                navArgument("author") { type = NavType.StringType },
                navArgument("dTag") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val author = backStackEntry.arguments?.getString("author") ?: return@composable
            // Navigation has already decoded it (see Routes.encodePathArg).
            val dTag = backStackEntry.arguments?.getString("dTag") ?: return@composable
            val recipeDetailViewModel: RecipeDetailViewModel = viewModel()
            val cookingViewModel: CookingViewModel = viewModel()
            val recipeMultiplier by cookingViewModel.multiplier.collectAsState()
            LaunchedEffect(author, dTag) {
                recipeDetailViewModel.load(
                    author, dTag, feedViewModel.recipeRepo,
                    feedViewModel.nourishRepo, hasSigningKey = feedViewModel.signer != null,
                )
                // Hydrate the canonical recipe-bookmark list so the save state is fresh.
                feedViewModel.loadRecipeBookmarks()
            }

            var recipeZapTarget by remember { mutableStateOf<cooking.zap.app.nostr.NostrEvent?>(null) }
            val recipeZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var recipeZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val isNwcConnected = feedViewModel.activeWalletProvider.hasConnection()
            val recipeSetListedIds by feedViewModel.bookmarkSetRepo.allListedEventIds.collectAsState()
            val recipeBookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
            // A14: canonical kind-30001 recipe bookmarks (a-coordinates), unioned with
            // legacy 10003 e-ids so old Android bookmarks still render filled.
            val recipeCanonicalBookmarks by feedViewModel.recipeBookmarkRepo.bookmarkedCoordinates.collectAsState()
            val recipeDetailEvent by recipeDetailViewModel.event.collectAsState()
            val recipeListedIds = remember(
                recipeSetListedIds, recipeBookmarkedIds, recipeCanonicalBookmarks, recipeDetailEvent
            ) {
                val base = recipeSetListedIds + recipeBookmarkedIds
                val ev = recipeDetailEvent
                val coord = ev?.let { feedViewModel.recipeBookmarkRepo.coordinateForEvent(it) }
                if (ev != null && coord != null && recipeCanonicalBookmarks.contains(coord)) base + ev.id else base
            }
            val recipeResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val recipeUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()

            // A14 PR 3a: long-press the bookmark → list chooser (multi-membership).
            val recipeCollections by feedViewModel.recipeBookmarkRepo.lists.collectAsState()
            var showRecipeListChooser by remember { mutableStateOf(false) }
            var recipeChooserEventId by remember { mutableStateOf<String?>(null) }

            // Arc PR 10: add-to-grocery from the recipe toolbar. Own VM instance
            // (route-scoped, like GROCERY_LIST's) over the single shared repo.
            val addToGroceryViewModel: cooking.zap.app.viewmodel.GroceryListViewModel = viewModel()
            remember(addToGroceryViewModel) {
                addToGroceryViewModel.bind(feedViewModel.groceryRepo) { feedViewModel.signer != null }
            }
            var showAddToGrocery by remember { mutableStateOf(false) }
            LaunchedEffect(showAddToGrocery) {
                // Web parity (AddToListModal): hydrate the lists when the sheet
                // opens and the store hasn't loaded yet. Changes put back from the
                // phone can be there before that.
                if (showAddToGrocery && !feedViewModel.groceryRepo.status.value.initialized) {
                    addToGroceryViewModel.load()
                }
            }

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    recipeZapAnimatingIds = recipeZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    recipeZapAnimatingIds = recipeZapAnimatingIds - eventId
                }
            }

            if (recipeZapTarget != null) {
                val zapRecipient = recipeZapTarget!!.pubkey
                val recipeUserHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var recipeRecipientHasDmRelays by remember(zapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(zapRecipient))
                }
                if (recipeUserHasDmRelays && !recipeRecipientHasDmRelays) {
                    LaunchedEffect(zapRecipient) {
                        recipeRecipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(zapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isNwcConnected,
                    onDismiss = { recipeZapTarget = null },
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = recipeZapTarget ?: return@ZapDialog
                        recipeZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && recipeUserHasDmRelays && recipeRecipientHasDmRelays,
                    recipientPubkey = recipeZapTarget?.pubkey,
                    recipientHasLud16 = recipeZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            val recipeCommentsSection = if (cooking.zap.app.FeatureFlags.RECIPE_COMMENTS_ENABLED) {
                cooking.zap.app.ui.component.rememberRecipeCommentsSection(
                    feedViewModel = feedViewModel,
                    author = author,
                    dTag = dTag,
                    zapAnimatingIds = recipeZapAnimatingIds,
                    onReply = { event ->
                        replyTarget = event
                        quoteTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onQuote = { event ->
                        quoteTarget = event
                        replyTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onZap = { event -> recipeZapTarget = event },
                    onAddToList = { eventId -> addToListEventId = eventId },
                    onArticleClick = { k, a, d -> navController.openArticleOrRecipe(feedViewModel.eventRepo, k, a, d) },
                    navigate = { route -> navController.navigate(route) },
                )
            } else null

            val recipeShareContext = LocalContext.current

            RecipeDetailScreen(
                viewModel = recipeDetailViewModel,
                address = cooking.zap.app.repo.DeletedEventsRepository.addressCoord(
                    cooking.zap.app.nostr.RecipeParser.RECIPE_KIND, author, dTag,
                ),
                eventRepo = feedViewModel.eventRepo,
                onComputeNourish = {
                    recipeDetailViewModel.computeNourish(feedViewModel.zapCookingApi, feedViewModel.signer)
                },
                onBack = { navController.popBackStack() },
                onShare = {
                    val event = recipeDetailEvent ?: return@RecipeDetailScreen
                    // Mirror PostCard's note share: never let a malformed event or a
                    // missing chooser target crash the screen.
                    try {
                        val text = cooking.zap.app.nostr.RecipeShare.shareText(event)
                            ?: return@RecipeDetailScreen
                        val title = cooking.zap.app.nostr.RecipeShare.titleFor(event)
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, title)
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        recipeShareContext.startActivity(
                            Intent.createChooser(intent, recipeShareContext.getString(R.string.btn_share))
                        )
                    } catch (_: Exception) {}
                },
                onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                onHashtagClick = { tag ->
                    navController.navigate("hashtag/${java.net.URLEncoder.encode(tag, "UTF-8")}")
                },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                onRepost = { event -> feedViewModel.sendRepost(event) },
                onQuote = { event ->
                    quoteTarget = event
                    replyTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onZap = { event -> recipeZapTarget = event },
                onZapInstant = { event ->
                    if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                        val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                        val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                        feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                    } else {
                        recipeZapTarget = event
                    }
                },
                // A14: recipe bookmarks go to the canonical kind-30001 list by
                // coordinate (web-interop), not the generic note-bookmark dialog.
                onAddToList = { eventId -> feedViewModel.toggleRecipeBookmark(eventId) },
                onAddToListLongPress = { eventId ->
                    recipeChooserEventId = eventId
                    showRecipeListChooser = true
                },
                zapAnimatingIds = recipeZapAnimatingIds,
                zapInProgressIds = recipeZapInProgress,
                listedIds = recipeListedIds,
                userPubkey = feedViewModel.getUserPubkey(),
                resolvedEmojis = recipeResolvedEmojis,
                unicodeEmojis = recipeUnicodeEmojis,
                multiplier = recipeMultiplier,
                onMultiplierChange = cookingViewModel::setMultiplier,
                onStartCooking = if (FeatureFlags.STEP_BY_STEP_COOKING_ENABLED) {
                    { recipe ->
                        cookingViewModel.start(recipe)
                        navController.navigate(Routes.COOKING) { launchSingleTop = true }
                    }
                } else null,
                // PR 10: hidden for signed-out / READ_ONLY (no signer — the
                // requiresAccount posture, same gate as grocery canWrite) and
                // until the recipe event resolves.
                onAddToGrocery = if (feedViewModel.signer != null && recipeDetailEvent != null) {
                    { showAddToGrocery = true }
                } else null,
                // Delete is the author's own affordance: a signing key whose
                // pubkey is the recipe's. Anyone else gets no overflow menu at
                // all (RecipeDetailScreen hides it when this is null). The
                // publisher re-checks authorship before signing anything.
                onDelete = if (
                    feedViewModel.signer != null &&
                    recipeDetailEvent != null &&
                    recipeDetailEvent?.pubkey == feedViewModel.getUserPubkey()
                ) {
                    {
                        recipeDetailViewModel.delete(
                            feedViewModel.recipePublisher,
                            feedViewModel.recipeRepo,
                            feedViewModel.signer,
                        )
                    }
                } else null,
                onDeleted = { navController.popBackStack() },
                // Same predicate as onDelete, deliberately not a new one: both
                // are the author acting on their own address, and an edit that
                // is not signed by the author replaces nothing. The publisher
                // re-checks authorship before signing, exactly as delete does.
                //
                // Routed by the event's id, so the editor starts from the version this
                // screen is showing. It opens a newer one if the relays have it.
                onEdit = if (
                    feedViewModel.signer != null &&
                    recipeDetailEvent != null &&
                    recipeDetailEvent?.pubkey == feedViewModel.getUserPubkey()
                ) {
                    {
                        recipeDetailEvent?.let { navController.navigate(Routes.recipeEdit(it.id)) }
                    }
                } else null,
                comments = recipeCommentsSection,
            )

            if (showAddToGrocery) {
                val groceryLists by addToGroceryViewModel.lists.collectAsState()
                val groceryListsLoading by addToGroceryViewModel.isLoading.collectAsState()
                val groceryStatus by addToGroceryViewModel.status.collectAsState()
                val groceryRecipe by recipeDetailViewModel.recipe.collectAsState()
                val groceryRecipeEvent = recipeDetailEvent
                // Web parity: parse the raw markdown body (the fixture-governed
                // pipeline), not the screen's structured Recipe.
                val parsedIngredients = remember(groceryRecipeEvent?.id) {
                    groceryRecipeEvent
                        ?.let { cooking.zap.app.mealplan.IngredientParser.parseIngredientsFromRecipe(it.content) }
                        ?: emptyList()
                }
                val recipeCoordinate = remember(groceryRecipeEvent?.id) {
                    groceryRecipeEvent?.let { feedViewModel.recipeBookmarkRepo.coordinateForEvent(it) }
                }
                cooking.zap.app.ui.component.AddToGroceryListSheet(
                    recipeTitle = groceryRecipe?.title ?: dTag,
                    ingredients = parsedIngredients,
                    lists = groceryLists,
                    listsLoading = groceryListsLoading,
                    listsProblem = groceryProblemText(groceryStatus, groceryLists.size),
                    onRetry = { addToGroceryViewModel.retry() },
                    onCreateList = { name -> addToGroceryViewModel.createListReturningId(name) },
                    onConfirm = { listId, selected ->
                        showAddToGrocery = false
                        // Web AddToListModal order: link the recipe, then add each
                        // selected item stamped with the recipe coordinate, in one save.
                        val addedAt = System.currentTimeMillis() / 1000
                        addToGroceryViewModel.addFromRecipes(
                            listId,
                            listOfNotNull(recipeCoordinate),
                            selected.map { ingredient ->
                                cooking.zap.app.nostr.GroceryEvents.GroceryItem(
                                    id = java.util.UUID.randomUUID().toString(),
                                    name = ingredient.name,
                                    quantity = ingredient.quantity,
                                    category = ingredient.category,
                                    recipeId = recipeCoordinate,
                                    addedAt = addedAt,
                                )
                            },
                        )
                        // "Open list": land on the target list so the add is
                        // immediately visible (the planner/grocery nav idiom).
                        navController.navigate(Routes.groceryList(listId))
                    },
                    onDismiss = { showAddToGrocery = false },
                )
            }

            if (showRecipeListChooser) {
                val chooserEvent = recipeChooserEventId?.let { feedViewModel.eventRepo.getEvent(it) }
                val chooserCoord = chooserEvent?.let {
                    feedViewModel.recipeBookmarkRepo.coordinateForEvent(it)
                }
                cooking.zap.app.ui.component.RecipeListChooserSheet(
                    lists = recipeCollections,
                    recipeCoordinate = chooserCoord,
                    onToggleList = { dTag ->
                        recipeChooserEventId?.let { feedViewModel.toggleRecipeInList(dTag, it) }
                    },
                    onCreateList = { name ->
                        recipeChooserEventId?.let { feedViewModel.createRecipeListAndSave(name, it) }
                    },
                    onDismiss = { showRecipeListChooser = false },
                )
            }
        }

        composable(Routes.RECIPES) { visit ->
            val recipeFeedViewModel: RecipeFeedViewModel = viewModel()
            val recipePacksViewModel: RecipePacksViewModel = viewModel()
            val cookbookViewModel: CookbookViewModel = viewModel()
            val plannerPubkey = feedViewModel.getUserPubkey()
            // DEBUG-only: plant / clean up an undecryptable meal-plan event so
            // the PR 8 DecryptFailed week state can be exercised on-device.
            val plannerDebugScope = rememberCoroutineScope()
            // Null (→ button disabled) unless there's a signer, so the debug
            // buttons reflect availability instead of no-op'ing on click. (In
            // practice the planner tab gates on having an account, so a signer
            // is present whenever these are reachable — this is belt-and-suspenders.)
            val debugSignerForPlant = if (cooking.zap.app.BuildConfig.DEBUG) feedViewModel.signer else null
            val debugPlantPlan: (() -> Unit)? = debugSignerForPlant?.let { s ->
                {
                    cooking.zap.app.debug.PlannerStopGateHarness.plantUndecryptable(
                        s, feedViewModel.relayPool, feedViewModel.eventRepo, plannerViewModel, plannerDebugScope,
                    )
                }
            }
            val debugPlantReadOnlyPlan: (() -> Unit)? = debugSignerForPlant?.let { s ->
                {
                    cooking.zap.app.debug.PlannerStopGateHarness.plantReadOnly(
                        s, feedViewModel.relayPool, feedViewModel.eventRepo, plannerViewModel, plannerDebugScope,
                    )
                }
            }
            val debugCleanupPlan: (() -> Unit)? = debugSignerForPlant?.let { s ->
                {
                    cooking.zap.app.debug.PlannerStopGateHarness.cleanupPlanted(
                        s, feedViewModel.relayPool, feedViewModel.eventRepo, plannerViewModel, plannerDebugScope,
                    )
                }
            }
            LaunchedEffect(Unit) { recipeFeedViewModel.load(feedViewModel.recipeRepo) }
            // Header trend stats — a separate entry point from load() so a
            // stats fetch can never be tangled with the feed's lifecycle. The
            // cache behind it is process-scoped, so this is cheap to re-enter
            // when back-nav recreates the ViewModel.
            LaunchedEffect(Unit) { recipeFeedViewModel.loadTrend(feedViewModel.zapCookingApi) }
            LaunchedEffect(Unit) {
                recipePacksViewModel.load(feedViewModel.recipePackRepo) { feedViewModel.getUserPubkey() }
            }
            LaunchedEffect(Unit) {
                cookbookViewModel.bind(
                    feedViewModel.recipeBookmarkRepo,
                    feedViewModel.recipeRepo,
                ) { feedViewModel.getUserPubkey() }
            }
            // Bound in composition, so the last account's weeks are gone before anything is drawn.
            remember(signingMode, plannerPubkey, visit.id) {
                plannerViewModel.bind(
                    feedViewModel.plannerRepo,
                    canWriteProvider = { signingMode != SigningMode.READ_ONLY && feedViewModel.getUserPubkey() != null },
                    accountKey = plannerPubkey,
                    visit = visit.id,
                )
            }
            val groceryListViewModel: cooking.zap.app.viewmodel.GroceryListViewModel = viewModel()
            // Bound in composition (remember, not LaunchedEffect) so the VM is
            // wired before GrocerySection first collects from it.
            remember(groceryListViewModel) {
                groceryListViewModel.bind(feedViewModel.groceryRepo) { feedViewModel.signer != null }
            }
            // Avatar for the nav icon — mirrors the Feed tab's avatar→drawer button.
            val recipesProfileVersion by feedViewModel.eventRepo.profileVersion.collectAsState()
            val recipesAvatarUrl = recipesProfileVersion.let {
                feedViewModel.getUserPubkey()?.let { pk -> feedViewModel.eventRepo.getProfileToShow(pk)?.picture }
            }
            val openMyKitchen by feedViewModel.openMyKitchenRequest.collectAsState()
            RecipeFeedScreen(
                viewModel = recipeFeedViewModel,
                packsViewModel = recipePacksViewModel,
                cookbookViewModel = cookbookViewModel,
                groceryViewModel = groceryListViewModel,
                plannerViewModel = plannerViewModel,
                recipeRepo = feedViewModel.recipeRepo,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = plannerPubkey,
                onRecipeClick = { author, dTag -> navController.navigate(Routes.recipe(author, dTag)) },
                onPackClick = { author, dTag -> navController.navigate(Routes.recipePack(author, dTag)) },
                onCollectionClick = { dTag -> navController.navigate(Routes.recipeCollection(dTag)) },
                onGroceryListClick = { listId -> navController.navigate(Routes.groceryList(listId)) },
                onTagClick = { tag -> navController.navigate(Routes.recipeTag(tag)) },
                onOpenDrawer = onOpenDrawer,
                onSearch = {
                    navController.openSearch(tab = Routes.RECIPES)
                },
                onGadgets = { showCookingUtilitiesSheet = true },
                gadgetsActive = showCookingUtilitiesSheet,
                onSousChef = { navController.navigate(Routes.SOUS_CHEF) { launchSingleTop = true } },
                onCheffy = { navController.navigate(Routes.CHEFFY) { launchSingleTop = true } },
                onNourish = { navController.navigate(Routes.NOURISH) { launchSingleTop = true } },
                userAvatarUrl = recipesAvatarUrl,
                // READ_ONLY can't sign → no compose entry point.
                onCreateRecipe = if (signingMode == SigningMode.READ_ONLY) null else {
                    { navController.navigate(Routes.RECIPE_COMPOSE) }
                },
                openMyKitchenRequest = openMyKitchen,
                onOpenMyKitchenConsumed = { feedViewModel.consumeOpenMyKitchen() },
                debugSigner = if (cooking.zap.app.BuildConfig.DEBUG) activeSigner else null,
                debugPlannerVm = if (cooking.zap.app.BuildConfig.DEBUG) plannerViewModel else null,
                debugPlantPlan = debugPlantPlan,
                debugPlantReadOnlyPlan = debugPlantReadOnlyPlan,
                debugCleanupPlan = debugCleanupPlan,
                candidateSource = feedViewModel.mealPlanCandidateSource,
                zapCookingApi = feedViewModel.zapCookingApi,
                signer = feedViewModel.signer,
                onViewMembership = if (BuildConfig.MEMBERSHIP_LINKOUT_ENABLED) {
                    {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://zap.cooking/membership"))
                        )
                    }
                } else null,
            )
        }

        composable(
            Routes.RECIPE_PACK_DETAIL,
            arguments = listOf(
                navArgument("author") { type = NavType.StringType },
                navArgument("dTag") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val author = backStackEntry.arguments?.getString("author") ?: return@composable
            val encodedDTag = backStackEntry.arguments?.getString("dTag") ?: return@composable
            val dTag = java.net.URLDecoder.decode(encodedDTag, "UTF-8")
            val recipePackDetailViewModel: RecipePackDetailViewModel = viewModel()
            LaunchedEffect(author, dTag) {
                recipePackDetailViewModel.load(
                    author = author,
                    dTag = dTag,
                    packRepo = feedViewModel.recipePackRepo,
                    recipeRepo = feedViewModel.recipeRepo,
                )
            }
            RecipePackDetailScreen(
                viewModel = recipePackDetailViewModel,
                eventRepo = feedViewModel.eventRepo,
                onBack = { navController.popBackStack() },
                onRecipeClick = { recipeAuthor, recipeDTag ->
                    navController.navigate(Routes.recipe(recipeAuthor, recipeDTag))
                }
            )
        }

        // Cookbook-collection detail (A14 PR 3b-i). Reuses the pack-detail screen +
        // VM: the user's kind-30001 list (PR 3a) feeds the same coordinate resolution
        // and poster grid via RecipePackDetailViewModel.loadCollection().
        composable(
            Routes.RECIPE_COLLECTION,
            arguments = listOf(navArgument("dTag") { type = NavType.StringType })
        ) { backStackEntry ->
            val encodedDTag = backStackEntry.arguments?.getString("dTag") ?: return@composable
            val dTag = java.net.URLDecoder.decode(encodedDTag, "UTF-8")
            val collectionDetailViewModel: RecipePackDetailViewModel = viewModel()
            val cookbookLists by feedViewModel.recipeBookmarkRepo.lists.collectAsState()
            val listsLoading by feedViewModel.recipeBookmarkRepo.isLoading.collectAsState()
            val list = remember(cookbookLists, dTag) { cookbookLists.firstOrNull { it.dTag == dTag } }
            val currentList = list
            LaunchedEffect(currentList?.event?.id, listsLoading) {
                when {
                    currentList != null -> collectionDetailViewModel.loadCollection(currentList, feedViewModel.recipeRepo)
                    // Lists finished loading and the d-tag isn't among them (stale
                    // deep link / deleted list) — show not-found instead of spinning.
                    !listsLoading -> collectionDetailViewModel.markNotFound()
                }
            }
            RecipePackDetailScreen(
                viewModel = collectionDetailViewModel,
                eventRepo = feedViewModel.eventRepo,
                onBack = { navController.popBackStack() },
                onRecipeClick = { recipeAuthor, recipeDTag ->
                    navController.navigate(Routes.recipe(recipeAuthor, recipeDTag))
                }
            )
        }

        composable(
            Routes.GROCERY_LIST,
            arguments = listOf(navArgument("listId") { type = NavType.StringType })
        ) { backStackEntry ->
            val encodedListId = backStackEntry.arguments?.getString("listId") ?: return@composable
            val listId = java.net.URLDecoder.decode(encodedListId, "UTF-8")
            val groceryDetailViewModel: cooking.zap.app.viewmodel.GroceryListViewModel = viewModel()
            remember(groceryDetailViewModel) {
                groceryDetailViewModel.bind(feedViewModel.groceryRepo) { feedViewModel.signer != null }
                groceryDetailViewModel.openList(listId)
            }
            LaunchedEffect(listId) {
                // Cold entry (process-death restore straight into this route):
                // the repo hasn't loaded yet — cache-paint + relay fill. Warm
                // entry from the section skips this; reloading would be wasted.
                if (!feedViewModel.groceryRepo.status.value.initialized) groceryDetailViewModel.load()
            }
            GroceryListDetailScreen(
                viewModel = groceryDetailViewModel,
                recipeRepo = feedViewModel.recipeRepo,
                onBack = { navController.popBackStack() },
                onRecipeClick = { recipeAuthor, recipeDTag ->
                    navController.navigate(Routes.recipe(recipeAuthor, recipeDTag))
                },
            )
        }

        composable(
            Routes.RECIPE_TAG_FEED,
            arguments = listOf(navArgument("tag") { type = NavType.StringType })
        ) { backStackEntry ->
            val encodedTag = backStackEntry.arguments?.getString("tag") ?: return@composable
            val tag = java.net.URLDecoder.decode(encodedTag, "UTF-8").trim().lowercase()
            val tagFeedViewModel: RecipeTagFeedViewModel = viewModel()
            LaunchedEffect(tag) {
                tagFeedViewModel.load(tag, feedViewModel.recipeRepo)
            }
            RecipeTagFeedScreen(
                viewModel = tagFeedViewModel,
                tagInfo = RecipeTagCatalog.byTag(tag),
                onRecipeClick = { author, dTag -> navController.navigate(Routes.recipe(author, dTag)) },
                onBack = { navController.popBackStack() },
            )
        }

        composable(
            Routes.RECIPE_COMPOSE_ROUTE,
            arguments = listOf(
                navArgument(Routes.ARG_EDIT_EVENT_ID) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val recipeComposeViewModel: RecipeComposeViewModel = viewModel()
            val context = androidx.compose.ui.platform.LocalContext.current
            val editEventId = backStackEntry.arguments?.getString(Routes.ARG_EDIT_EVENT_ID)
            // Consume a pending Cheffy "Save" hand-off ONCE (read-then-null), so
            // recomposition/back-nav can't re-prefill and an abandoned hand-off
            // can't leak into a later FAB-launched empty compose (concern 2.3c).
            //
            // Edit takes precedence and consumes the hand-off without using it:
            // an abandoned Cheffy draft must never seed an edit form, or the
            // member would replace their published recipe with somebody's
            // imported one.
            LaunchedEffect(Unit) {
                if (editEventId != null) {
                    feedViewModel.pendingComposeMarkdown = null
                    recipeComposeViewModel.openForEdit(
                        feedViewModel.eventRepo.getEvent(editEventId),
                        feedViewModel.recipeVersions,
                    )
                } else {
                    feedViewModel.pendingComposeMarkdown?.let { md ->
                        feedViewModel.pendingComposeMarkdown = null
                        recipeComposeViewModel.prefillFromMarkdown(md)
                    }
                }
            }
            RecipeComposeScreen(
                viewModel = recipeComposeViewModel,
                canSign = feedViewModel.signer != null,
                signer = feedViewModel.signer,
                onPickImages = { uris ->
                    recipeComposeViewModel.addImages(
                        uris = uris,
                        contentResolver = context.contentResolver,
                        blossomRepo = feedViewModel.blossomRepo,
                        signer = feedViewModel.signer,
                    )
                },
                onPublish = {
                    recipeComposeViewModel.publish(
                        publisher = feedViewModel.recipePublisher,
                        signer = feedViewModel.signer,
                        clientTagEnabled = feedViewModel.interfacePrefs.isClientTagEnabled(),
                    )
                },
                onPublishAfterStop = {
                    recipeComposeViewModel.publishAfterStop(
                        publisher = feedViewModel.recipePublisher,
                        signer = feedViewModel.signer,
                        clientTagEnabled = feedViewModel.interfacePrefs.isClientTagEnabled(),
                    )
                },
                onPublished = { author, dTag ->
                    navController.navigate(Routes.recipe(author, dTag)) {
                        // Replace the composer in the back stack — back returns to
                        // the feed. Pops the DECLARED route pattern, which is what
                        // the destination is identified by; the bare
                        // Routes.RECIPE_COMPOSE would not match it.
                        popUpTo(Routes.RECIPE_COMPOSE_ROUTE) { inclusive = true }
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable(Routes.SOUS_CHEF) {
            val sousChefViewModel: SousChefViewModel = viewModel()
            SousChefScreen(
                viewModel = sousChefViewModel,
                onImport = { url -> sousChefViewModel.import(url, feedViewModel.zapCookingApi) },
                onImportImage = { uri ->
                    sousChefViewModel.importImage(
                        resolver = context.contentResolver,
                        uri = uri,
                        api = feedViewModel.zapCookingApi,
                        signer = feedViewModel.signer,
                    )
                },
                onImportText = { text ->
                    sousChefViewModel.importText(text, feedViewModel.zapCookingApi, feedViewModel.signer)
                },
                onRefreshMembership = {
                    // Public read only — no signer interaction before the CTA tap.
                    sousChefViewModel.fetchMembership(
                        api = feedViewModel.zapCookingApi,
                        pubkeyHex = feedViewModel.getUserPubkey(),
                    )
                },
                // Same flow as the drawer's "add account" — sign in with a
                // signing-capable account.
                onSignIn = onAddAccount,
                membershipLinkoutEnabled = BuildConfig.MEMBERSHIP_LINKOUT_ENABLED,
                onPublish = {
                    sousChefViewModel.publish(
                        publisher = feedViewModel.recipePublisher,
                        signer = feedViewModel.signer,
                        clientTagEnabled = feedViewModel.interfacePrefs.isClientTagEnabled(),
                    )
                },
                onSaveToCookbook = {
                    sousChefViewModel.saveToCookbook(
                        publisher = feedViewModel.recipePublisher,
                        bookmarkRepo = feedViewModel.recipeBookmarkRepo,
                        signer = feedViewModel.signer,
                        clientTagEnabled = feedViewModel.interfacePrefs.isClientTagEnabled(),
                    )
                },
                onPublished = { author, dTag, savedToCookbook ->
                    if (savedToCookbook) {
                        android.widget.Toast.makeText(
                            context,
                            cooking.zap.app.souschef.SousChefPublishConfirm.SAVED_TOAST,
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                    navController.navigate(Routes.recipe(author, dTag)) {
                        // Replace the importer in the back stack — back returns to the feed.
                        popUpTo(Routes.SOUS_CHEF) { inclusive = true }
                    }
                },
                onEdit = { markdown ->
                    // Same transient hand-off Cheffy uses (2.3c): set once, compose
                    // route consumes via prefillFromMarkdown.
                    feedViewModel.pendingComposeMarkdown = markdown
                    navController.navigate(Routes.RECIPE_COMPOSE)
                },
                onDiscard = { sousChefViewModel.reset() },
                canSign = feedViewModel.signer != null,
                onBack = { navController.popBackStack() },
            )
        }

        composable(Routes.CHEFFY) {
            val cheffyViewModel: CheffyViewModel = viewModel()
            CheffyScreen(
                viewModel = cheffyViewModel,
                canSign = feedViewModel.signer != null,
                onSend = { text, mode ->
                    cheffyViewModel.send(
                        content = text,
                        mode = mode,
                        api = feedViewModel.zapCookingApi,
                        signer = feedViewModel.signer,
                    )
                },
                onRetry = {
                    cheffyViewModel.retry(feedViewModel.zapCookingApi, feedViewModel.signer)
                },
                onSaveRecipe = { content ->
                    // Transient hand-off: pre-fill the compose editor with Cheffy's
                    // recipe markdown (consumed once by the compose route). 2.3c.
                    feedViewModel.pendingComposeMarkdown = content
                    navController.navigate(Routes.RECIPE_COMPOSE)
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable(Routes.NOURISH) {
            val exploreViewModel: NourishExploreViewModel = viewModel()
            LaunchedEffect(Unit) {
                exploreViewModel.init(feedViewModel.nourishRepo)
            }
            NourishExploreScreen(
                viewModel = exploreViewModel,
                onBack = { navController.popBackStack() },
                onRecipeClick = { authorHex, recipeDTag ->
                    navController.navigate(Routes.recipe(authorHex, recipeDTag))
                },
            )
        }

        if (FeatureFlags.ONLY_FOOD_ENABLED) composable(Routes.ONLY_FOOD) {
            val onlyFoodViewModel: OnlyFoodFeedViewModel = viewModel()
            LaunchedEffect(Unit) {
                onlyFoodViewModel.init(
                    relayPool = feedViewModel.relayPool,
                    eventRepo = feedViewModel.eventRepo,
                    muteRepo = feedViewModel.muteRepo,
                    contactRepo = feedViewModel.contactRepo,
                )
            }

            var onlyFoodZapTarget by remember { mutableStateOf<NostrEvent?>(null) }
            val onlyFoodZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var onlyFoodZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val isOnlyFoodNwcConnected = feedViewModel.activeWalletProvider.hasConnection()

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    onlyFoodZapAnimatingIds = onlyFoodZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    onlyFoodZapAnimatingIds = onlyFoodZapAnimatingIds - eventId
                }
            }

            if (onlyFoodZapTarget != null) {
                val onlyFoodZapRecipient = onlyFoodZapTarget!!.pubkey
                val onlyFoodUserHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var onlyFoodRecipientHasDmRelays by remember(onlyFoodZapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(onlyFoodZapRecipient))
                }
                if (onlyFoodUserHasDmRelays && !onlyFoodRecipientHasDmRelays) {
                    LaunchedEffect(onlyFoodZapRecipient) {
                        onlyFoodRecipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(onlyFoodZapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isOnlyFoodNwcConnected,
                    onDismiss = { onlyFoodZapTarget = null },
                    forcePrivate = onlyFoodZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = onlyFoodZapTarget ?: return@ZapDialog
                        onlyFoodZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && onlyFoodUserHasDmRelays && onlyFoodRecipientHasDmRelays,
                    recipientPubkey = onlyFoodZapTarget?.pubkey,
                    recipientHasLud16 = onlyFoodZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            val onlyFoodNoteActions = remember(feedViewModel.getUserPubkey(), feedViewModel.zapInsteadAction) {
                cooking.zap.app.ui.component.NoteActions(
                    onReply = { event ->
                        replyTarget = event
                        quoteTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                    onRepost = { event -> feedViewModel.sendRepost(event) },
                    onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                    onQuote = { event ->
                        quoteTarget = event
                        replyTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onZap = { event -> onlyFoodZapTarget = event },
                    onZapInstant = { event ->
                        if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                            val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                            val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                            feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                        } else {
                            onlyFoodZapTarget = event
                        }
                    },
                    onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                    onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                    onAddToList = { eventId -> addToListEventId = eventId },
                    onFollowAuthor = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                    onBlockAuthor = { pubkey -> feedViewModel.blockUser(pubkey) },
                    onPin = { eventId -> feedViewModel.togglePin(eventId) },
                    isFollowing = { pubkey -> feedViewModel.contactRepo.isFollowing(pubkey) },
                    userPubkey = feedViewModel.getUserPubkey(),
                    nip05Repo = feedViewModel.nip05Repo,
                    onHashtagClick = { clickedTag ->
                        navController.navigate("hashtag/${java.net.URLEncoder.encode(clickedTag, "UTF-8")}")
                    },
                    onArticleClick = { kind, author, dTag ->
                        navController.openArticleOrRecipe(feedViewModel.eventRepo, kind, author, dTag)
                    },
                    onVideoClick = { kind, author, dTag ->
                        navController.navigate(Routes.video(kind, author, dTag))
                    },
                    onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                    onZapInstead = feedViewModel.zapInsteadAction,
                    onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                    onAskCheffy = { noteReviewTarget = it }
                )
            }

            OnlyFoodFeedScreen(
                viewModel = onlyFoodViewModel,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = feedViewModel.getUserPubkey(),
                noteActions = onlyFoodNoteActions,
                onBack = { navController.popBackStack() },
                zapAnimatingIds = onlyFoodZapAnimatingIds,
                zapInProgressIds = onlyFoodZapInProgress
            )
        }

        if (FeatureFlags.BITES_ENABLED) composable(Routes.BITES) {
            val asTab = FeatureFlags.BITES_TAB_ENABLED
            // As a tab it's kept while the cook is on another one, to come back to the same clip.
            val bitesViewModel: cooking.zap.app.viewmodel.BitesViewModel =
                if (asTab) viewModel(viewModelStoreOwner = activity) else viewModel()
            if (asTab) {
                val bitesAccount = feedViewModel.getUserPubkey()
                val visit = { bitesViewModel.visit(BitesWiring.sources(context, feedViewModel)) }
                val newest = remember { intArrayOf(0) }
                // In composition too, so clips from hours ago or another account are never drawn.
                remember(bitesAccount) { visit().also { newest[0] = it } }
                LifecycleResumeEffect(bitesAccount) {
                    val resumed = visit().also { newest[0] = it }
                    onPauseOrDispose { bitesViewModel.leave(resumed) }
                }
                DisposableEffect(Unit) { onDispose { bitesViewModel.leave(newest[0]) } }
            } else {
                LaunchedEffect(Unit) {
                    bitesViewModel.open(cooking.zap.app.bites.BitesWiring.sources(context, feedViewModel))
                }
            }
            cooking.zap.app.ui.screen.BitesScreen(
                viewModel = bitesViewModel,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = feedViewModel.getUserPubkey(),
                onBack = { navController.popBackStack() },
                onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                onRecipeClick = { navController.navigate(Routes.recipe(it.pubkey, it.dTag)) },
                onBlock = { pubkey -> feedViewModel.blockUser(pubkey) },
                onDelete = deleteBite?.takeIf { canDeleteBites }?.let { delete ->
                    { bite: cooking.zap.app.bites.Bite -> delete(bite.event, bite.relays) }
                },
                studio = biteStudio?.takeIf { activeSigner != null },
                tab = if (asTab) cooking.zap.app.ui.screen.BitesTab(
                    picture = drawerProfile?.picture,
                    onOpenDrawer = onOpenDrawer,
                    covered = drawerOpening || showCookingUtilitiesSheet,
                    tapped = scrollToTopTrigger,
                    // "Ask to join Fresh" isn't built yet. It has to open here before the tab goes on.
                    onAskToJoin = null,
                ) else null,
            )
        }

        composable(Routes.MEMORIES) {
            val memoriesViewModel: cooking.zap.app.viewmodel.MemoriesViewModel = viewModel()
            // Key by the active pubkey so init re-runs on an account switch while this
            // destination stays alive (the VM's init resets + reloads for the new account).
            val memoriesPubkey = feedViewModel.getUserPubkey()
            LaunchedEffect(memoriesPubkey) {
                memoriesViewModel.init(feedViewModel.memoriesRepo, memoriesPubkey)
            }

            var memoriesZapTarget by remember { mutableStateOf<NostrEvent?>(null) }
            val memoriesZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var memoriesZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val isMemoriesNwcConnected = feedViewModel.activeWalletProvider.hasConnection()

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    memoriesZapAnimatingIds = memoriesZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    memoriesZapAnimatingIds = memoriesZapAnimatingIds - eventId
                }
            }

            if (memoriesZapTarget != null) {
                val memoriesZapRecipient = memoriesZapTarget!!.pubkey
                val memoriesUserHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var memoriesRecipientHasDmRelays by remember(memoriesZapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(memoriesZapRecipient))
                }
                if (memoriesUserHasDmRelays && !memoriesRecipientHasDmRelays) {
                    LaunchedEffect(memoriesZapRecipient) {
                        memoriesRecipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(memoriesZapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isMemoriesNwcConnected,
                    onDismiss = { memoriesZapTarget = null },
                    forcePrivate = memoriesZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = memoriesZapTarget ?: return@ZapDialog
                        memoriesZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && memoriesUserHasDmRelays && memoriesRecipientHasDmRelays,
                    recipientPubkey = memoriesZapTarget?.pubkey,
                    recipientHasLud16 = memoriesZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            val memoriesNoteActions = remember(feedViewModel.getUserPubkey(), feedViewModel.zapInsteadAction) {
                cooking.zap.app.ui.component.NoteActions(
                    onReply = { event ->
                        replyTarget = event
                        quoteTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                    onRepost = { event -> feedViewModel.sendRepost(event) },
                    onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                    onQuote = { event ->
                        quoteTarget = event
                        replyTarget = null
                        composeViewModel.clear()
                        navController.navigate(Routes.COMPOSE)
                    },
                    onZap = { event -> memoriesZapTarget = event },
                    onZapInstant = { event ->
                        if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                            val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                            val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                            feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                        } else {
                            memoriesZapTarget = event
                        }
                    },
                    onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                    onNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                    onAddToList = { eventId -> addToListEventId = eventId },
                    onFollowAuthor = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                    onBlockAuthor = { pubkey -> feedViewModel.blockUser(pubkey) },
                    onPin = { eventId -> feedViewModel.togglePin(eventId) },
                    isFollowing = { pubkey -> feedViewModel.contactRepo.isFollowing(pubkey) },
                    userPubkey = feedViewModel.getUserPubkey(),
                    nip05Repo = feedViewModel.nip05Repo,
                    onHashtagClick = { clickedTag ->
                        navController.navigate("hashtag/${java.net.URLEncoder.encode(clickedTag, "UTF-8")}")
                    },
                    onArticleClick = { kind, author, dTag ->
                        navController.openArticleOrRecipe(feedViewModel.eventRepo, kind, author, dTag)
                    },
                    onVideoClick = { kind, author, dTag ->
                        navController.navigate(Routes.video(kind, author, dTag))
                    },
                    onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                    onZapInstead = feedViewModel.zapInsteadAction,
                    onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) }
                )
            }

            cooking.zap.app.ui.screen.MemoriesScreen(
                viewModel = memoriesViewModel,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = memoriesPubkey,
                noteActions = memoriesNoteActions,
                onBack = { navController.popBackStack() },
                zapAnimatingIds = memoriesZapAnimatingIds,
                zapInProgressIds = memoriesZapInProgress
            )
        }

        composable(
            Routes.LIVE_STREAM,
            arguments = listOf(
                navArgument("hostPubkey") { type = NavType.StringType },
                navArgument("dTag") { type = NavType.StringType },
                navArgument("relayHint") { type = NavType.StringType; nullable = true; defaultValue = null }
            )
        ) { backStackEntry ->
            val hostPubkey = backStackEntry.arguments?.getString("hostPubkey") ?: return@composable
            val dTag = java.net.URLDecoder.decode(
                backStackEntry.arguments?.getString("dTag") ?: return@composable, "UTF-8"
            )
            val relayHint = backStackEntry.arguments?.getString("relayHint")?.let {
                java.net.URLDecoder.decode(it, "UTF-8")
            }
            val naddrHints = listOfNotNull(relayHint)
            val liveStreamViewModel: LiveStreamViewModel = viewModel()
            LaunchedEffect(hostPubkey, dTag) {
                liveStreamViewModel.init(
                    hostPubkey, dTag, feedViewModel.liveStreamRepo,
                    feedViewModel.relayPool, feedViewModel.relayListRepo,
                    feedViewModel.outboxRouter, feedViewModel.subManager,
                    feedViewModel.contactRepo, feedViewModel.profileRepo, naddrHints
                )
            }
            DisposableEffect(hostPubkey, dTag) {
                onDispose { liveStreamViewModel.cleanup(feedViewModel.relayPool) }
            }
            val liveResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val liveUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()
            val liveZapVersion by feedViewModel.eventRepo.zapVersion.collectAsState()
            val liveZapInProgress by feedViewModel.zapInProgress.collectAsState()
            val liveStreamZapTotal by liveStreamViewModel.streamZapTotal.collectAsState()
            val liveStreamZapTotalUncertain by liveStreamViewModel.streamZapTotalUncertain.collectAsState()
            var liveZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            var liveZapTarget by remember { mutableStateOf<NostrEvent?>(null) }
            var liveZapRecipientOverride by remember { mutableStateOf<String?>(null) }
            var liveZapATag by remember { mutableStateOf<String?>(null) }
            val isNwcConnected = feedViewModel.activeWalletProvider.hasConnection()
            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    liveZapAnimatingIds = liveZapAnimatingIds + eventId
                    kotlinx.coroutines.delay(1500)
                    liveZapAnimatingIds = liveZapAnimatingIds - eventId
                }
            }
            if (liveZapTarget != null) {
                val zapRecipient = liveZapRecipientOverride ?: liveZapTarget!!.pubkey
                var recipientHasDmRelays by remember(zapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(zapRecipient))
                }
                if (feedViewModel.relayPool.hasDmRelays() && !recipientHasDmRelays) {
                    LaunchedEffect(zapRecipient) {
                        recipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(zapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isNwcConnected,
                    onDismiss = { liveZapTarget = null; liveZapRecipientOverride = null; liveZapATag = null },
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = liveZapTarget ?: return@ZapDialog
                        val recipientPubkey = liveZapRecipientOverride
                        val aTag = liveZapATag
                        liveZapTarget = null
                        liveZapRecipientOverride = null
                        liveZapATag = null
                        // Include stream chat relays so the receipt arrives on relays
                        // the streamer and chat room are subscribed to
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate,
                            extraRelayHints = liveStreamViewModel.chatRelays,
                            recipientOverride = recipientPubkey,
                            eventATag = aTag)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    // DIP-03 needs a concrete note id for the ephemeral key
                    // derivation; live-stream zaps target an addressable event
                    // (a-tag) instead, so private zaps don't apply here.
                    canPrivateZap = false,
                    recipientPubkey = liveZapRecipientOverride ?: liveZapTarget?.pubkey,
                    recipientHasLud16 = (liveZapRecipientOverride ?: liveZapTarget?.pubkey)?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }
            val streamActivityEventId = remember(hostPubkey, dTag) {
                feedViewModel.eventRepo.findAddressableEvent(
                    cooking.zap.app.nostr.Nip53.KIND_LIVE_ACTIVITY, hostPubkey, dTag
                )?.id
            }
            LiveStreamScreen(
                viewModel = liveStreamViewModel,
                eventRepo = feedViewModel.eventRepo,
                signer = activeSigner,
                myPubkey = feedViewModel.getUserPubkey(),
                onBack = { navController.popBackStack() },
                onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                onFullScreenVideo = { url, positionMs ->
                    pipFullScreenVideoUrl = url
                    pipFullScreenStartPosition = positionMs
                    pipFullScreenPlayer = null
                    pipFullScreenAspectRatio = 16f / 9f
                },
                resolvedEmojis = liveResolvedEmojis,
                unicodeEmojis = liveUnicodeEmojis,
                onFollowAuthor = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                onBlockAuthor = { pubkey -> feedViewModel.blockUser(pubkey) },
                isFollowing = { pubkey -> feedViewModel.contactRepo.isFollowing(pubkey) },
                onEmojiUsed = { feedViewModel.customEmojiRepo.recordEmojiUsage(it) },
                onZap = { messageId, senderPubkey ->
                    // Create a minimal event for the zap sender to target
                    val chatEvent = feedViewModel.eventRepo.getEvent(messageId)
                    if (chatEvent != null) liveZapTarget = chatEvent
                },
                onZapStream = {
                    // Target the 30311 activity event for stream-level zaps.
                    // The event pubkey is the stream provider — the actual streamer
                    // is in the p-tag with role "Host", so override the recipient.
                    // Per NIP-57, use "a" tag (not "e") for parameterized replaceable events.
                    val activityEvent = feedViewModel.eventRepo.findAddressableEvent(
                        cooking.zap.app.nostr.Nip53.KIND_LIVE_ACTIVITY, hostPubkey, dTag
                    )
                    if (activityEvent != null) {
                        liveZapTarget = activityEvent
                        val activity = liveStreamViewModel.activity.value
                        liveZapRecipientOverride = activity?.streamerPubkey ?: activity?.hostPubkey
                        liveZapATag = cooking.zap.app.nostr.Nip53.aTagValue(hostPubkey, dTag)
                    }
                },
                streamZapTotal = liveStreamZapTotal,
                streamZapTotalUncertain = liveStreamZapTotalUncertain,
                streamActivityEventId = streamActivityEventId,
                zapVersion = liveZapVersion,
                zapAnimatingIds = liveZapAnimatingIds,
                zapInProgressIds = liveZapInProgress
            )
        }

        composable(Routes.SAFETY) {
            SafetyScreen(
                muteRepo = feedViewModel.muteRepo,
                profileRepo = feedViewModel.profileRepo,
                profileVersion = feedViewModel.eventRepo.profileVersion,
                fetchProfile = { feedViewModel.forceProfileFetch(it) },
                onBack = { navController.popBackStack() },
                onChanged = { feedViewModel.updateMutedWords() },
                safetyPrefs = feedViewModel.safetyPrefs,
                cachedNetwork = feedViewModel.extendedNetworkRepo.cachedNetwork,
                isNetworkReady = { feedViewModel.extendedNetworkRepo.isNetworkReady() },
                onNavigateToSocialGraph = { navController.navigate(Routes.SOCIAL_GRAPH) },
                onWotToggled = { feedViewModel.eventRepo.rebuildFeedFromCache() }
            )
        }

        composable(Routes.ABOUT) {
            val aboutViewModel: AboutViewModel = viewModel()
            AboutScreen(
                viewModel = aboutViewModel,
                onRefreshMembership = {
                    // The NIP-98 owner read is the only source that carries
                    // `subscription_end`. A null signer (READ_ONLY) makes the
                    // call impossible, and the ViewModel renders nothing rather
                    // than falling back to the public read — see AboutViewModel.
                    aboutViewModel.fetch(feedViewModel.zapCookingApi, feedViewModel.signer)
                },
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.POW_SETTINGS) {
            PowSettingsScreen(
                powPrefs = feedViewModel.powPrefs,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.INTERFACE_SETTINGS) {
            val context = LocalContext.current
            val app = context.applicationContext as android.app.Application
            val interfacePrefs = remember { cooking.zap.app.repo.InterfacePreferences(context) }
            InterfaceScreen(
                application = app,
                interfacePrefs = interfacePrefs,
                onBack = { navController.popBackStack() },
                onChanged = onInterfaceChanged
            )
        }

        composable(Routes.CUSTOM_EMOJIS) {
            val emojiUploadScope = androidx.compose.runtime.rememberCoroutineScope()
            CustomEmojiScreen(
                customEmojiRepo = feedViewModel.customEmojiRepo,
                onBack = { navController.popBackStack() },
                onCreateSet = { name, emojis -> feedViewModel.createEmojiSet(name, emojis) },
                onUpdateSet = { dTag, title, emojis -> feedViewModel.updateEmojiSet(dTag, title, emojis) },
                onDeleteSet = { dTag -> feedViewModel.deleteEmojiSet(dTag) },
                onPublishEmojiList = { emojis, refs -> feedViewModel.publishUserEmojiList(emojis, refs) },
                onAddSet = { pubkey, dTag -> feedViewModel.addSetToEmojiList(pubkey, dTag) },
                onRemoveSet = { pubkey, dTag -> feedViewModel.removeSetFromEmojiList(pubkey, dTag) },
                onUploadEmoji = { contentResolver, uri, onResult ->
                    emojiUploadScope.launch {
                        try {
                            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                                ?: throw Exception("Cannot read file")
                            val mimeType = contentResolver.getType(uri) ?: "image/png"
                            val ext = mimeType.substringAfter("/", "png")
                            val url = feedViewModel.blossomRepo.uploadMedia(bytes, mimeType, ext, feedViewModel.signer)
                            onResult(url)
                        } catch (e: MediaNotCleanException) {
                            uploadProblem = uploadErrorText(context, e)
                            onResult("")
                        } catch (e: Exception) {
                            android.util.Log.e("CustomEmoji", "Upload failed: ${e.message}")
                            onResult("")
                        }
                    }
                }
            )
        }

        composable(Routes.CONSOLE) {
            consoleViewModel.init(feedViewModel.relayPool)
            ConsoleScreen(
                viewModel = consoleViewModel,
                onBack = { navController.popBackStack() }
            )
        }

        composable(Routes.RELAY_HEALTH) {
            relayHealthViewModel.init(
                feedViewModel.relayPool,
                feedViewModel.healthTracker,
                feedViewModel.relayInfoRepo,
                feedViewModel.eventRepo,
                feedViewModel.relayScoreBoard
            )
            RelayHealthScreen(
                viewModel = relayHealthViewModel,
                onBack = { navController.popBackStack() },
                onRelayDetail = { url ->
                    navController.navigate("relay_detail/${java.net.URLEncoder.encode(url, "UTF-8")}")
                }
            )
        }

        composable(Routes.SOCIAL_GRAPH) {
            SocialGraphScreen(
                extendedNetworkRepo = feedViewModel.extendedNetworkRepo,
                profileRepo = feedViewModel.profileRepo,
                socialGraphDb = feedViewModel.socialGraphDb,
                userPubkey = feedViewModel.getUserPubkey(),
                onBack = { navController.popBackStack() },
                onNavigateToProfile = { pubkey ->
                    navController.navigate("profile/$pubkey")
                },
                onNetworkDiscovered = {
                    feedViewModel.integrateExtendedNetwork()
                }
            )
        }

        composable(
            Routes.RELAY_DETAIL,
            arguments = listOf(navArgument("relayUrl") { type = NavType.StringType })
        ) { backStackEntry ->
            val encodedUrl = backStackEntry.arguments?.getString("relayUrl") ?: return@composable
            val relayUrl = java.net.URLDecoder.decode(encodedUrl, "UTF-8")
            val consoleLog by feedViewModel.relayPool.consoleLog.collectAsState()
            val profileVersion by feedViewModel.eventRepo.profileVersion.collectAsState()
            val operatorPubkey = feedViewModel.relayInfoRepo.getInfo(relayUrl)?.pubkey
            val operatorProfile = remember(operatorPubkey, profileVersion) {
                operatorPubkey?.let { feedViewModel.eventRepo.getProfileData(it) }
            }
            // Queue profile fetch for operator if needed
            LaunchedEffect(operatorPubkey) {
                if (operatorPubkey != null && feedViewModel.eventRepo.getProfileData(operatorPubkey) == null) {
                    feedViewModel.forceProfileFetch(operatorPubkey)
                }
            }
            val favoriteRelays by feedViewModel.relaySetRepo.favoriteRelays.collectAsState()
            val relaySets by feedViewModel.relaySetRepo.ownRelaySets.collectAsState()
            RelayDetailScreen(
                relayUrl = relayUrl,
                relayInfoRepo = feedViewModel.relayInfoRepo,
                healthTracker = feedViewModel.healthTracker,
                consoleEntries = consoleLog,
                operatorProfile = operatorProfile,
                isFavorite = relayUrl in favoriteRelays,
                relaySets = relaySets,
                onBack = { navController.popBackStack() },
                onOperatorClick = if (operatorPubkey != null) {{ navController.navigate("profile/$operatorPubkey") }} else null,
                onToggleFavorite = { feedViewModel.toggleFavoriteRelay(relayUrl) },
                onAddToRelaySet = { dTag -> feedViewModel.addRelayToSet(relayUrl, dTag) },
                onCreateRelaySet = { name ->
                    feedViewModel.createRelaySet(name, setOf(relayUrl))
                }
            )
        }

        composable(Routes.KEYS) {
            val pubkeyHex = authViewModel.keyRepo.getPubkeyHex()
            val avatarUrl = pubkeyHex?.let { feedViewModel.eventRepo.getProfileToShow(it)?.picture }
            KeysScreen(
                keyRepository = authViewModel.keyRepo,
                onBack = { navController.popBackStack() },
                avatarUrl = avatarUrl
            )
        }

        composable(
            Routes.LIST_DETAIL,
            arguments = listOf(
                navArgument("pubkey") { type = NavType.StringType },
                navArgument("dTag") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val listPubkey = backStackEntry.arguments?.getString("pubkey") ?: return@composable
            val dTag = backStackEntry.arguments?.getString("dTag") ?: return@composable
            val isOwnList = listPubkey == feedViewModel.getUserPubkey()

            LaunchedEffect(listPubkey) {
                feedViewModel.fetchUserLists(listPubkey)
            }

            val ownLists by feedViewModel.listRepo.ownLists.collectAsState()
            val followSet = remember(ownLists, listPubkey, dTag) {
                feedViewModel.listRepo.getList(listPubkey, dTag)
            }

            ListScreen(
                followSet = followSet,
                eventRepo = feedViewModel.eventRepo,
                isOwnList = isOwnList,
                onBack = { navController.popBackStack() },
                onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                onRemoveMember = if (isOwnList) { pubkey ->
                    feedViewModel.removeFromList(dTag, pubkey)
                } else null,
                onAddMember = if (isOwnList) { pubkey ->
                    feedViewModel.addToList(dTag, pubkey)
                } else null,
                onUseAsFeed = {
                    followSet?.let {
                        feedViewModel.setSelectedList(it)
                        feedViewModel.setFeedType(FeedType.LIST)
                        navController.navigate(Routes.FEED) {
                            popUpTo(Routes.FEED) { inclusive = true }
                        }
                    }
                },
                onDeleteList = if (isOwnList) {{
                    feedViewModel.deleteList(dTag)
                    navController.popBackStack()
                }} else null,
                onFollowAll = if (!isOwnList) { members ->
                    feedViewModel.followAll(members)
                } else null,
                contactRepo = feedViewModel.contactRepo
            )
        }

        composable(Routes.LISTS_HUB) {
            ListsHubScreen(
                listRepo = feedViewModel.listRepo,
                bookmarkSetRepo = feedViewModel.bookmarkSetRepo,
                bookmarkRepo = feedViewModel.bookmarkRepo,
                eventRepo = feedViewModel.eventRepo,
                onBack = { navController.popBackStack() },
                onListDetail = { list ->
                    navController.navigate("list/${list.pubkey}/${list.dTag}")
                },
                onBookmarkSetDetail = { set ->
                    navController.navigate("bookmark_set/${set.pubkey}/${set.dTag}")
                },
                onBookmarksClick = { navController.navigate(Routes.BOOKMARKS) },
                onCreateList = { name, isPrivate -> feedViewModel.createList(name, isPrivate) },
                onCreateBookmarkSet = { name, isPrivate -> feedViewModel.createBookmarkSet(name, isPrivate) },
                onDeleteList = { dTag -> feedViewModel.deleteList(dTag) },
                onDeleteBookmarkSet = { dTag -> feedViewModel.deleteBookmarkSet(dTag) }
            )
        }

        composable(Routes.BOOKMARKS) {
            val bookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()

            LaunchedEffect(Unit) {
                feedViewModel.fetchBookmarkEvents()
            }

            BookmarksScreen(
                bookmarkedIds = bookmarkedIds,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = feedViewModel.getUserPubkey(),
                onBack = { navController.popBackStack() },
                onNoteClick = { event -> navController.navigate("thread/${event.id}") },
                onQuotedNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                onRemoveBookmark = { eventId -> feedViewModel.removeBookmark(eventId) },
                onToggleFollow = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                onBlockUser = { pubkey -> feedViewModel.blockUser(pubkey) },
                translationRepo = feedViewModel.translationRepo,
                autoTranslate = feedViewModel.interfacePrefs.isAutoTranslate(),
                onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) }
            )
        }

        composable(
            Routes.BOOKMARK_SET_DETAIL,
            arguments = listOf(
                navArgument("pubkey") { type = NavType.StringType },
                navArgument("dTag") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            val setPubkey = backStackEntry.arguments?.getString("pubkey") ?: return@composable
            val dTag = backStackEntry.arguments?.getString("dTag") ?: return@composable
            val isOwnList = setPubkey == feedViewModel.getUserPubkey()

            LaunchedEffect(dTag) {
                feedViewModel.fetchBookmarkSetEvents(dTag)
            }

            val ownSets by feedViewModel.bookmarkSetRepo.ownSets.collectAsState()
            val bookmarkSet = remember(ownSets, setPubkey, dTag) {
                feedViewModel.bookmarkSetRepo.getSet(setPubkey, dTag)
            }

            BookmarkSetScreen(
                bookmarkSet = bookmarkSet,
                eventRepo = feedViewModel.eventRepo,
                userPubkey = feedViewModel.getUserPubkey(),
                isOwnList = isOwnList,
                onBack = { navController.popBackStack() },
                onDeleteList = if (isOwnList) {{
                    feedViewModel.deleteBookmarkSet(dTag)
                    navController.popBackStack()
                }} else null,
                onNoteClick = { event -> navController.navigate("thread/${event.id}") },
                onQuotedNoteClick = { eventId -> navController.navigate("thread/$eventId") },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onReact = { event, emoji -> feedViewModel.toggleReaction(event, emoji) },
                onProfileClick = { pubkey -> navController.navigate("profile/$pubkey") },
                onRemoveFromSet = if (isOwnList) { eventId ->
                    feedViewModel.removeNoteFromBookmarkSet(dTag, eventId)
                } else null,
                onToggleFollow = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                onBlockUser = { pubkey -> feedViewModel.blockUser(pubkey) },
                translationRepo = feedViewModel.translationRepo,
                autoTranslate = feedViewModel.interfacePrefs.isAutoTranslate()
            )
        }

        composable(
            Routes.BACKUP_KEY,
            arguments = listOf(
                navArgument("reprompt") { type = NavType.BoolType; defaultValue = false }
            )
        ) { backStackEntry ->
            val reprompt = backStackEntry.arguments?.getBoolean("reprompt") ?: false
            val backupPubkey = authViewModel.keyRepo.getPubkeyHex()
            val backupAvatar = backupPubkey?.let { feedViewModel.eventRepo.getProfileToShow(it)?.picture }
            // Creation flow → advance into onboarding. Re-prompt (banner / cold launch)
            // sits on top of the feed → pop back to it.
            val proceed: () -> Unit = {
                if (reprompt) {
                    navController.popBackStack()
                } else {
                    navController.navigate(Routes.ONBOARDING_PROFILE) {
                        popUpTo(Routes.BACKUP_KEY) { inclusive = true }
                    }
                }
            }
            BackHandler {
                // System back behaves like "Skip for now": keep the need alive, back off.
                authViewModel.recordKeyBackupSkip()
                proceed()
            }
            BackupKeyScreen(
                keyRepository = authViewModel.keyRepo,
                avatarUrl = backupAvatar,
                onSaved = {
                    authViewModel.markKeyBackedUp()
                    proceed()
                },
                onSkip = {
                    authViewModel.recordKeyBackupSkip()
                    proceed()
                },
                onBackupExported = { authViewModel.markKeyBackedUp() }
            )
        }

        composable(Routes.ONBOARDING_PROFILE) {
            // This screen stays composed while the next one slides in: without the flag a second
            // Back would leave the account the first one just returned to.
            var leaving by remember { mutableStateOf(false) }
            var finishJob by remember { mutableStateOf<Job?>(null) }
            val onBack: () -> Unit = {
                if (!leaving) {
                    leaving = true
                    finishJob?.cancel()
                    onboardingViewModel.cancelDiscovery()
                    beforeAccountChange()
                    // Sign-up connects the wallet without WalletViewModel, so stop it here.
                    feedViewModel.sparkRepo.disconnect()
                    when (authViewModel.leaveSignUp()) {
                        SignUpExit.OTHER_ACCOUNT -> {
                            authViewModel.isAddingAccount = false
                            authViewModel.previousAccountPubkey = null
                            afterAccountChange()
                        }
                        SignUpExit.SIGNED_OUT -> {
                            authViewModel.isAddingAccount = false
                            authViewModel.previousAccountPubkey = null
                            groupListInitKey++
                            navController.navigate(Routes.SPLASH) {
                                popUpTo(0) { inclusive = true }
                            }
                        }
                        // The key stays, so offer sign-in over it: Cancel there returns to it.
                        SignUpExit.KEPT -> {
                            activeSigner?.let { feedViewModel.setSigner(it) }
                            onAddAccount()
                        }
                    }
                }
            }
            val scope = rememberCoroutineScope()
            BackHandler(onBack = onBack)
            LaunchedEffect(Unit) {
                // First: with another account on the phone, its lists and dates are still open here,
                // and Continue would compare this account's with those. Also stops the wallet, which
                // startDiscovery starts again.
                reloadForNewAccount()
                onboardingViewModel.startDiscovery(feedViewModel.sparkRepo, feedViewModel.walletModeRepo)
            }
            OnboardingScreen(
                viewModel = onboardingViewModel,
                onContinue = {
                    finishJob = scope.launch {
                        if (onboardingViewModel.finishProfile(
                                feedViewModel.relayPool,
                                sparkRepo = feedViewModel.sparkRepo,
                                walletModeRepo = feedViewModel.walletModeRepo,
                                signer = activeSigner,
                                ownLists = feedViewModel.ownLists,
                                eventRepo = feedViewModel.eventRepo
                            ) && !leaving) {
                            // Re-key all per-account state to the new pubkey now, BEFORE
                            // the Topics step publishes its interest set. reloadForNewAccount()
                            // runs clearAll() + switches contactRepo/interestRepo to the
                            // pubkey-scoped prefs; if it ran later, the topic/follow writes
                            // would land in the null-keyed prefs and be wiped on reload.
                            reloadForNewAccount()
                            relayViewModel.reload()
                            blossomServersViewModel.reload()
                            composeViewModel.reloadBlossomRepo()
                            walletViewModel.refreshState()
                            navController.navigate(Routes.ONBOARDING_TOPICS) {
                                popUpTo(Routes.ONBOARDING_PROFILE) { inclusive = true }
                            }
                        }
                    }
                },
                onBack = onBack,
                signer = activeSigner
            )
        }

        composable(Routes.ONBOARDING_SUGGESTIONS) {
            LaunchedEffect(Unit) {
                onboardingViewModel.loadSuggestions(feedViewModel.relayPool, feedViewModel.extendedNetworkRepo)
            }
            val activeNow by onboardingViewModel.activeNow.collectAsState()
            val creators by onboardingViewModel.creators.collectAsState()
            val selectedPubkeys by onboardingViewModel.selectedPubkeys.collectAsState()
            val scope = rememberCoroutineScope()

            OnboardingSuggestionsScreen(
                activeNow = activeNow,
                creators = creators,
                selectedPubkeys = selectedPubkeys,
                onToggleFollowAll = { section -> onboardingViewModel.toggleFollowAll(section) },
                onTogglePubkey = { pubkey -> onboardingViewModel.togglePubkey(pubkey) },
                totalSelected = selectedPubkeys.size,
                onContinue = {
                    scope.launch {
                        // The account was already re-keyed at the Profile step, so
                        // contactRepo points at the correct pubkey-scoped prefs here.
                        // finishOnboarding publishes the kind-3 follow list and marks
                        // onboarding complete — keeping markOnboardingComplete() at the
                        // Creators step means a drop-off after this still completes.
                        onboardingViewModel.finishOnboarding(
                            ownLists = feedViewModel.ownLists,
                            contactRepo = feedViewModel.contactRepo,
                            selectedPubkeys = selectedPubkeys,
                            signer = activeSigner
                        )
                        navController.navigate(Routes.ONBOARDING_SAVE_RECIPES)
                    }
                },
                onSkip = {
                    scope.launch {
                        // Publish a kind 3 that at least follows the user themselves so
                        // their own posts land in their feed — finishOnboarding also
                        // marks onboarding complete.
                        onboardingViewModel.finishOnboarding(
                            ownLists = feedViewModel.ownLists,
                            contactRepo = feedViewModel.contactRepo,
                            selectedPubkeys = emptySet(),
                            signer = activeSigner
                        )
                        navController.navigate(Routes.ONBOARDING_SAVE_RECIPES)
                    }
                }
            )
        }

        composable(Routes.ONBOARDING_TOPICS) {
            OnboardingTopicsScreen(
                viewModel = topicOnboardingViewModel,
                onContinue = {
                    val selected = topicOnboardingViewModel.selectedTopics.value
                    if (selected.isNotEmpty()) {
                        // Publish a single kind 30015 with all selected tags. Per-tag
                        // followHashtag calls race on the same d-tag, so use the bulk
                        // API to produce one atomic event with a nice title.
                        feedViewModel.followHashtags(selected, dTag = "interests", setTitle = "Interests")
                    }
                    navController.navigate(Routes.ONBOARDING_SUGGESTIONS)
                },
                onSkip = {
                    navController.navigate(Routes.ONBOARDING_SUGGESTIONS)
                }
            )
        }

        composable(Routes.ONBOARDING_SAVE_RECIPES) {
            // Gate behind signing capability: RecipeBookmarkRepository.toggle needs a
            // signer, so a READ_ONLY account can't save. The new-key flow always has a
            // signer; watch-only never reaches here (separate path), but gate anyway so
            // the bookmark action can't render in a broken state — skip straight on.
            if (activeSigner == null) {
                LaunchedEffect(Unit) {
                    navController.navigate(Routes.ONBOARDING_FIRST_POST) {
                        popUpTo(Routes.ONBOARDING_SAVE_RECIPES) { inclusive = true }
                    }
                }
            } else {
                LaunchedEffect(Unit) {
                    // Browse happens AFTER the Profile-step reloadForNewAccount()/clearAll(),
                    // so this fresh load isn't wiped. loadRecipeBookmarks() keys the
                    // bookmark repo to the new pubkey for correct saved-state + carry-forward.
                    // Toggles render before this load completes — that's safe: a save on a
                    // still-cold cache queues behind the repo's write mutex and runs its own
                    // relay-confirmed base check before any publish (mutateList's guard).
                    recipeOnboardingViewModel.load(feedViewModel.recipeRepo)
                    feedViewModel.loadRecipeBookmarks()
                }
                val featured by recipeOnboardingViewModel.featured.collectAsState()
                val recipesLoading by recipeOnboardingViewModel.loading.collectAsState()
                val bookmarked by feedViewModel.recipeBookmarkRepo.bookmarkedCoordinates.collectAsState()

                OnboardingSaveRecipesScreen(
                    recipes = featured,
                    loading = recipesLoading,
                    bookmarkedCoordinates = bookmarked,
                    onToggleBookmark = { recipeId -> feedViewModel.toggleRecipeBookmark(recipeId) },
                    onContinue = {
                        recipeOnboardingViewModel.reset()
                        navController.navigate(Routes.ONBOARDING_FIRST_POST)
                    },
                    onSkip = {
                        recipeOnboardingViewModel.reset()
                        navController.navigate(Routes.ONBOARDING_FIRST_POST)
                    }
                )
            }
        }

        composable(Routes.ONBOARDING_FIRST_POST) {
            LaunchedEffect(Unit) {
                // An answer left open earlier has nothing to do with a new account's first post.
                if (!composeViewModel.answered.isEmpty) {
                    replyTarget = null
                    quoteTarget = null
                    composeViewModel.clear()
                }
                // Kick off the feed subscription while the user composes their intro.
                feedViewModel.initRelays()
            }
            OnboardingFirstPostScreen(
                viewModel = composeViewModel,
                relayPool = feedViewModel.relayPool,
                outboxRouter = feedViewModel.outboxRouter,
                signer = activeSigner,
                onPosted = {
                    topicOnboardingViewModel.reset()
                    navController.navigate(Routes.FEED) {
                        popUpTo(0) { inclusive = true }
                    }
                },
                onSkip = {
                    topicOnboardingViewModel.reset()
                    navController.navigate(Routes.FEED) {
                        popUpTo(0) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.NOTIFICATIONS) {
            DisposableEffect(Unit) {
                feedViewModel.notifRepo.isViewing = true
                onDispose { feedViewModel.notifRepo.isViewing = false }
            }
            LaunchedEffect(Unit) {
                refreshInboxSubscriptionsIfStale()
                notificationsViewModel.markRead()
            }

            val notifReplyScope = rememberCoroutineScope()
            var notifZapTarget by remember { mutableStateOf<NostrEvent?>(null) }
            data class NotifDmZapInfo(val peerPubkey: String, val rumorId: String, val senderPubkey: String)
            var notifDmZapTarget by remember { mutableStateOf<NotifDmZapInfo?>(null) }
            var notifDmZapPendingSats by remember { mutableStateOf(0L) }
            var lastNotifDmZapSenderPubkey by remember { mutableStateOf<String?>(null) }
            var notifDmZapSatsMap by remember { mutableStateOf(mapOf<String, Long>()) }
            val notifZapInProgress by feedViewModel.zapInProgress.collectAsState()
            var notifZapAnimatingIds by remember { mutableStateOf(emptySet<String>()) }
            val notifSetListedIds by feedViewModel.bookmarkSetRepo.allListedEventIds.collectAsState()
            val notifBookmarkedIds by feedViewModel.bookmarkRepo.bookmarkedIds.collectAsState()
            val notifListedIds = remember(notifSetListedIds, notifBookmarkedIds) { notifSetListedIds + notifBookmarkedIds }
            val isNwcConnected = feedViewModel.activeWalletProvider.hasConnection()
            var showNotifEmojiLibrary by remember { mutableStateOf(false) }

            LaunchedEffect(Unit) {
                feedViewModel.zapSuccess.collect { eventId ->
                    notifZapAnimatingIds = notifZapAnimatingIds + eventId
                    if (eventId == lastNotifDmZapSenderPubkey && notifDmZapPendingSats > 0) {
                        notifDmZapSatsMap = notifDmZapSatsMap +
                            (eventId to (notifDmZapSatsMap.getOrDefault(eventId, 0L) + notifDmZapPendingSats))
                        lastNotifDmZapSenderPubkey = null
                        notifDmZapPendingSats = 0L
                    }
                    kotlinx.coroutines.delay(1500)
                    notifZapAnimatingIds = notifZapAnimatingIds - eventId
                }
            }

            if (notifZapTarget != null) {
                val notifZapRecipient = notifZapTarget!!.pubkey
                val notifUserHasDmRelays = feedViewModel.relayPool.hasDmRelays()
                var notifRecipientHasDmRelays by remember(notifZapRecipient) {
                    mutableStateOf(feedViewModel.relayListRepo.hasDmRelays(notifZapRecipient))
                }
                if (notifUserHasDmRelays && !notifRecipientHasDmRelays) {
                    LaunchedEffect(notifZapRecipient) {
                        notifRecipientHasDmRelays = feedViewModel.fetchDmRelaysIfMissing(notifZapRecipient)
                    }
                }
                ZapDialog(
                    isWalletConnected = isNwcConnected,
                    onDismiss = { notifZapTarget = null },
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val event = notifZapTarget ?: return@ZapDialog
                        notifZapTarget = null
                        feedViewModel.sendZap(event, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = feedViewModel.hasLocalKeypair && notifUserHasDmRelays && notifRecipientHasDmRelays,
                    forcePrivate = notifZapTarget?.let { feedViewModel.eventRepo.isPrivate(it) } == true,
                    recipientPubkey = notifZapTarget?.pubkey,
                    recipientHasLud16 = notifZapTarget?.pubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            notifDmZapTarget?.let { dmZapTarget ->
                val dmZapsPrivately = cooking.zap.app.ui.screen.rememberCanZapPrivately(feedViewModel.socialActions, dmZapTarget.senderPubkey, dmZapTarget.rumorId)
                ZapDialog(
                    isWalletConnected = isNwcConnected,
                    onDismiss = { notifDmZapTarget = null },
                    onZap = { amountMsats, message, isAnonymous, isPrivate ->
                        val target = notifDmZapTarget ?: return@ZapDialog
                        notifDmZapTarget = null
                        notifDmZapPendingSats = amountMsats / 1000
                        lastNotifDmZapSenderPubkey = target.senderPubkey
                        feedViewModel.socialActions.sendDmZap(target.senderPubkey, target.rumorId, amountMsats, message, isAnonymous, isPrivate)
                    },
                    onGoToWallet = { navController.navigate(Routes.WALLET) },
                    zapPrefsRepo = feedViewModel.zapPrefs,
                    canPrivateZap = dmZapsPrivately,
                    preferPrivate = dmZapsPrivately,
                    recipientPubkey = notifDmZapTarget?.senderPubkey,
                    recipientHasLud16 = notifDmZapTarget?.senderPubkey?.let { zapRecipientHasLud16(feedViewModel, it) } ?: true,
                    profileLookup = { feedViewModel.profileRepo.get(it) }
                )
            }

            val notifResolvedEmojis by feedViewModel.customEmojiRepo.resolvedEmojis.collectAsState()
            val notifUnicodeEmojis by feedViewModel.customEmojiRepo.sortedUnicodeEmojis.collectAsState()

            NotificationsScreen(
                viewModel = notificationsViewModel,
                scrollToTopTrigger = scrollToTopTrigger,
                userPubkey = feedViewModel.getUserPubkey(),
                notifSoundEnabled = notifSoundEnabled,
                onToggleNotifSound = {
                    notifSoundPrefs.setSoundsEnabled(!notifSoundEnabled)
                },
                // Notifications is a root tab reached only from the bottom bar, so
                // "back" means "return to the home feed." Pop up to FEED (mirroring
                // the app-level BackHandler), falling back to a fresh FEED nav when
                // the stack has no FEED beneath — e.g. after process-death restore
                // onto this tab — so the arrow never becomes a dead button.
                onBack = {
                    if (!navController.popBackStack(Routes.FEED, inclusive = false)) {
                        navController.navigate(Routes.FEED) {
                            popUpTo(0) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                },
                onNoteClick = { eventId ->
                    navController.navigate("thread/$eventId")
                },
                onProfileClick = { pubkey ->
                    navController.navigate("profile/$pubkey")
                },
                onRefresh = { feedViewModel.refreshDmsAndNotifications() },
                onReply = { event ->
                    replyTarget = event
                    quoteTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onReact = { event, emoji ->
                    feedViewModel.toggleReaction(event, emoji)
                },
                onBroadcast = { event -> feedViewModel.broadcastEvent(event) },
                onRepost = { event ->
                    feedViewModel.sendRepost(event)
                },
                onQuote = { event ->
                    quoteTarget = event
                    replyTarget = null
                    composeViewModel.clear()
                    navController.navigate(Routes.COMPOSE)
                },
                onZap = { event -> notifZapTarget = event },
                onZapInstant = { event ->
                    if (feedViewModel.interfacePrefs.isQuickZapEnabled()) {
                        val sats = feedViewModel.interfacePrefs.getQuickZapAmountSats()
                        val msg = feedViewModel.interfacePrefs.getQuickZapMessage()
                        feedViewModel.sendZap(event, sats * 1000L, msg, false, false)
                    } else {
                        notifZapTarget = event
                    }
                },
                onFollowToggle = { pubkey -> feedViewModel.toggleFollow(pubkey) },
                onBlockUser = { pubkey -> feedViewModel.blockUser(pubkey) },
                onMuteThread = { rootEventId -> feedViewModel.muteThread(rootEventId) },
                onAddToList = { eventId -> addToListEventId = eventId },
                nip05Repo = feedViewModel.nip05Repo,
                isZapAnimating = { it in notifZapAnimatingIds },
                isZapInProgress = { it in notifZapInProgress },
                isInList = { it in notifListedIds },
                resolvedEmojis = notifResolvedEmojis,
                unicodeEmojis = notifUnicodeEmojis,
                onOpenEmojiLibrary = { showNotifEmojiLibrary = true },
                translationRepo = feedViewModel.translationRepo,
                autoTranslate = feedViewModel.interfacePrefs.isAutoTranslate(),
                onPollVote = { pollId, optionIds -> feedViewModel.publishPollVote(pollId, optionIds) },
                onUploadMedia = { uris, onUrl ->
                    notifReplyScope.launch {
                        for (uri in uris) {
                            try {
                                val inputStream = context.contentResolver.openInputStream(uri)
                                val bytes = inputStream?.use { it.readBytes() } ?: continue
                                val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"
                                val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "bin"
                                val url = feedViewModel.blossomRepo.uploadMedia(bytes, mimeType, ext, activeSigner)
                                onUrl(url)
                            } catch (e: MediaNotCleanException) {
                                uploadProblem = uploadErrorText(context, e)
                            } catch (_: Exception) {}
                        }
                    }
                },
                onSendDm = { peerPubkey, content ->
                    notificationsViewModel.sendDm(peerPubkey, content, activeSigner)
                },
                onDmReact = { peerPubkey, rumorId, senderPubkey, emoji ->
                    notificationsViewModel.sendDmReaction(peerPubkey, rumorId, senderPubkey, emoji, activeSigner)
                },
                onDmZap = { peerPubkey, rumorId, senderPubkey ->
                    notifDmZapTarget = NotifDmZapInfo(peerPubkey, rumorId, senderPubkey)
                },
                dmZapSats = { senderPubkey -> notifDmZapSatsMap[senderPubkey] ?: 0L },
                onDmConversationClick = { conversationKey ->
                    if (conversationKey.contains(",")) {
                        navController.navigate("dm/group/${conversationKey.replace(",", "~")}")
                    } else {
                        navController.navigate("dm/$conversationKey")
                    }
                },
                onPayInvoice = { bolt11 -> feedViewModel.payInvoice(bolt11) },
                onZapInstead = feedViewModel.zapInsteadAction,
                onVideoClick = { kind, author, dTag ->
                    navController.navigate(Routes.video(kind, author, dTag))
                },
                onGroupRoom = { relayUrl, groupId ->
                    val encodedRelay = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(relayUrl.toByteArray())
                    navController.navigate("group_room/$encodedRelay/${android.net.Uri.encode(groupId)}")
                },
                onGroupNotificationClick = { groupChatId, messageId ->
                    val relayUrl = feedViewModel.groupRepo.getRelayForGroup(groupChatId)
                    if (relayUrl != null) {
                        val encodedRelay = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(relayUrl.toByteArray())
                        navController.navigate("group_room/$encodedRelay/${android.net.Uri.encode(groupChatId)}?scrollTo=${android.net.Uri.encode(messageId)}")
                    }
                },
                resolveGroupMessage = { groupChatId, messageId ->
                    val result = feedViewModel.groupRepo.findGroupMessage(groupChatId, messageId)
                    Triple(result?.content, result?.groupName, result?.emojiTags ?: emptyMap())
                },
                fetchGroupPreview = { relayUrl, groupId -> groupListViewModel.fetchGroupPreview(relayUrl, groupId) },
                onAddEmojiSet = { pk, dTag -> feedViewModel.addSetToEmojiList(pk, dTag) },
                onRemoveEmojiSet = { pk, dTag -> feedViewModel.removeSetFromEmojiList(pk, dTag) },
                isEmojiSetAdded = { pk, dTag ->
                    val ref = cooking.zap.app.nostr.Nip30.buildSetReference(pk, dTag)
                    feedViewModel.customEmojiRepo.userEmojiList.value?.setReferences?.contains(ref) ?: false
                }
            )

            if (showNotifEmojiLibrary) {
                cooking.zap.app.ui.component.EmojiLibrarySheet(
                    currentEmojis = notifUnicodeEmojis,
                    customEmojiMap = notifResolvedEmojis,
                    onAddEmojis = { emojis ->
                        emojis.forEach { feedViewModel.customEmojiRepo.addUnicodeEmoji(it) }
                        if (emojis.isNotEmpty()) pendingEmojiReactCallback?.invoke(emojis.first())
                        pendingEmojiReactCallback = null
                    },
                    onCustomEmojiPick = { shortcode ->
                        pendingEmojiReactCallback?.invoke(":$shortcode:")
                        pendingEmojiReactCallback = null
                        showNotifEmojiLibrary = false
                    },
                    onDismiss = { showNotifEmojiLibrary = false; pendingEmojiReactCallback = null }
                )
            }
        }
    }

    // The composer has its own, under what's being written.
    if (biteStudio != null && currentRoute != Routes.COMPOSE) {
        cooking.zap.app.ui.component.BitePostingStrip(
            posting = biteStudio.posting,
            onView = { clip ->
                navController.navigate(
                    Routes.video(clip.kind, clip.pubkey, Nip71.dTagOf(clip), cooking.zap.app.bites.BiteDeletion.CONFIRM.first()),
                )
            },
            // Under the buttons at the top of Bites.
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 68.dp),
        )
    }

    FloatingVideoPlayer(
        onReturnToStream = { hostPubkey, dTag, relayHint ->
            val route = buildString {
                append("live_stream/$hostPubkey/${android.net.Uri.encode(dTag)}")
                if (relayHint != null) append("?relayHint=${android.net.Uri.encode(relayHint)}")
            }
            navController.navigate(route)
        },
        onExpandToFullScreen = { url, positionMs, player, aspectRatio ->
            pipFullScreenPlayer = player
            pipFullScreenAspectRatio = aspectRatio
            pipFullScreenVideoUrl = url
            pipFullScreenStartPosition = positionMs
        },
        modifier = Modifier.fillMaxSize(),
        bottomClear = if (currentRoute == Routes.COOKING) {
            COOKING_CONTROLS_HEIGHT + WindowInsets.systemBars.asPaddingValues().calculateBottomPadding()
        } else 76.dp,
    )

    if (pipFullScreenVideoUrl != null) {
        FullScreenVideoPlayer(
            videoUrl = pipFullScreenVideoUrl!!,
            startPositionMs = pipFullScreenStartPosition,
            existingPlayer = pipFullScreenPlayer,
            onMinimizeToPip = { player, _ ->
                PipController.enterPip(pipFullScreenVideoUrl!!, player, pipFullScreenAspectRatio)
            },
            onDismiss = {
                pipFullScreenVideoUrl = null
                pipFullScreenPlayer = null
            }
        )
    }

    val inlineFullScreenRequest by FullScreenVideoState.request.collectAsState()
    if (inlineFullScreenRequest != null) {
        FullScreenVideoPlayer(
            videoUrl = inlineFullScreenRequest!!.url,
            startPositionMs = inlineFullScreenRequest!!.startPositionMs,
            onDismiss = { FullScreenVideoState.dismiss() }
        )
    }

    BroadcastStatusBar(
        broadcastState = broadcastState,
        powStatus = powStatus,
        onCancelMining = { feedViewModel.powManager.cancel() },
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(bottom = 16.dp)
    )
    // Persistent key-backup nudge — only on the feed, only while the active account
    // has an unconfirmed key backup. Collapse is per-session; it returns next launch.
    var keyBackupBannerCollapsed by remember { mutableStateOf(false) }
    KeyBackupBanner(
        visible = keyBackupNudge && currentRoute == Routes.FEED && !keyBackupBannerCollapsed,
        onBackup = { navController.navigate(Routes.backupKey(reprompt = true)) },
        onDismiss = { keyBackupBannerCollapsed = true },
        modifier = Modifier.align(Alignment.BottomCenter)
    )

    NsecPasteWarningOverlay()

    val completionEvent by cookingTimerViewModel.completionEvent.collectAsState()
    TimerCompletionOverlay(
        timer = completionEvent,
        onDismiss = { cookingTimerViewModel.dismissCompletion() }
    )

    // Cheffy Note Photo Review sheet (CHEFFY_NOTE_REVIEW_PLAN.md, Phase 2).
    // One host for every wired trigger surface; the ViewModel outlives the
    // sheet (activity-scoped) and open() resets it per target note.
    noteReviewTarget?.let { target ->
        val noteReviewState by noteReviewViewModel.state.collectAsState()
        val noteReviewContext = LocalContext.current
        // Per-account prefs file (audit B1) — keyed on the active pubkey
        // so a switch can never surface another account's pending invoice
        // or disclosure choices.
        val noteReviewOwner = feedViewModel.getUserPubkey()
        val noteReviewPrefs = remember(noteReviewContext, noteReviewOwner) {
            cooking.zap.app.repo.NoteReviewPreferences(noteReviewContext, noteReviewOwner)
        }
        LaunchedEffect(target.id) {
            noteReviewViewModel.open(
                parent = target,
                // All detected images, in note order — the picker strip
                // selects among them; requests use the selected one.
                imageUrls = cooking.zap.app.cheffy.ImageUrls.extractImageUrls(target.content),
                // Arms the one-shot pending-invoice resume check (5b) —
                // runs concurrently, never delays the sheet.
                api = feedViewModel.zapCookingApi,
                signer = feedViewModel.signer,
                prefs = noteReviewPrefs,
            )
        }
        cooking.zap.app.ui.component.NoteReviewSheet(
            state = noteReviewState,
            onDismiss = {
                // Stop the credit-status poll and any in-flight work — the
                // ViewModel is activity-scoped and would otherwise keep it.
                noteReviewViewModel.onSheetClosed()
                noteReviewTarget = null
            },
            onChoose = { mode ->
                noteReviewViewModel.choose(
                    mode,
                    feedViewModel.zapCookingApi,
                    feedViewModel.signer,
                    noteReviewPrefs,
                )
            },
            onRegenerate = {
                noteReviewViewModel.regenerate(feedViewModel.zapCookingApi, feedViewModel.signer)
            },
            onDraftChange = { noteReviewViewModel.updateDraft(it) },
            onStartOver = { noteReviewViewModel.startOver() },
            onPost = {
                noteReviewViewModel.post(
                    publisher = feedViewModel.noteReviewPublisher,
                    signer = feedViewModel.signer,
                    clientTagEnabled = feedViewModel.interfacePrefs.isClientTagEnabled(),
                )
            },
            onRetryPost = { noteReviewViewModel.retryPost(feedViewModel.noteReviewPublisher) },
            onToggleDisclosure = { noteReviewViewModel.toggleDisclosure(noteReviewPrefs) },
            onSelectImage = { noteReviewViewModel.selectImage(it) },
            onStartPayment = {
                // In-app wallet routing per finding 0.6: the mode check is
                // mandatory (NONE also maps to the NWC repo, so a stale
                // nwc_uri could otherwise read as "has wallet"). Null →
                // straight to the external affordances.
                val inAppWallet = feedViewModel.activeWalletProvider.takeIf {
                    cooking.zap.app.repo.hasInAppWallet(
                        feedViewModel.walletModeRepo.getMode(),
                        feedViewModel.activeWalletProvider,
                    )
                }
                noteReviewViewModel.startPayment(
                    api = feedViewModel.zapCookingApi,
                    signer = feedViewModel.signer,
                    prefs = noteReviewPrefs,
                    wallet = inAppWallet,
                )
            },
            onBackFromPaying = { noteReviewViewModel.backFromPaying() },
            onViewReply = {
                noteReviewState.postedEvent?.let { posted ->
                    noteReviewViewModel.onSheetClosed()
                    noteReviewTarget = null
                    navController.navigate("thread/${posted.id}")
                }
            },
            // Same linkout posture as Sous Chef's membership entry: the
            // flavor flag decides whether the external purchase page may
            // open; when it can't, the card stays informational.
            onViewMembership = if (BuildConfig.MEMBERSHIP_LINKOUT_ENABLED) {
                {
                    noteReviewContext.startActivity(
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://zap.cooking/membership"))
                    )
                }
            } else null,
        )
    }
    cooking.zap.app.ui.component.ReportDialogHost()
    } // CompositionLocalProvider
    } // Box

    } // Scaffold
    } // ModalNavigationDrawer
}
