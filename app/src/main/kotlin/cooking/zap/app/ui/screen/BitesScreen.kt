package cooking.zap.app.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import cooking.zap.app.FeatureFlags
import cooking.zap.app.R
import cooking.zap.app.bites.Bite
import cooking.zap.app.bites.BiteRules
import cooking.zap.app.bites.BiteVideo
import cooking.zap.app.bites.BitesList
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.toNpub
import cooking.zap.app.relay.ConnectivityFlow
import cooking.zap.app.relay.ConnectivityStatus
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.report.ReportTarget
import cooking.zap.app.ui.component.BiteButton
import cooking.zap.app.ui.component.BiteLoading
import cooking.zap.app.ui.component.BitePlayer
import cooking.zap.app.ui.component.BiteStudio
import cooking.zap.app.ui.component.LocalReporter
import cooking.zap.app.ui.component.PipController
import cooking.zap.app.ui.component.ProfilePicture
import cooking.zap.app.ui.component.ReportMenuItem
import cooking.zap.app.ui.component.findHostActivity
import cooking.zap.app.ui.component.rememberScreenReader
import cooking.zap.app.ui.component.shareBite
import cooking.zap.app.viewmodel.BitesViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map

/** A screen reader picks its own place first when the clip changes. */
private const val READER_WAIT_MS = 300L

/** What's different when Bites is a tab: the cook's picture instead of the back arrow, and more ways to leave. */
class BitesTab(
    val picture: String?,
    val onOpenDrawer: () -> Unit,
    /** Something is in front of the clips, such as the side menu. */
    val covered: Boolean,
    /** Goes up each time the tab is tapped while it's on screen. */
    val tapped: Int,
    /** For a cook who isn't in Fresh. Null until asking to join exists: then there's no button. */
    val onAskToJoin: (() -> Unit)?,
)

/** Short cooking clips, newest first, one to a screen. */
@Composable
fun BitesScreen(
    viewModel: BitesViewModel,
    eventRepo: EventRepository,
    userPubkey: String?,
    onBack: () -> Unit,
    onProfileClick: (String) -> Unit,
    onRecipeClick: (Nip71.Coordinate) -> Unit,
    onBlock: (String) -> Unit,
    /** Null for an account that can only read. */
    onDelete: ((Bite) -> Unit)?,
    /** Null for an account that can only read. */
    studio: BiteStudio? = null,
    /** Set when Bites is a tab. */
    tab: BitesTab? = null,
) {
    val context = LocalContext.current
    val ui by viewModel.ui.collectAsState()
    val online by remember { ConnectivityFlow.observe(context).map { it !is ConnectivityStatus.Off } }.collectAsState(true)
    val muted by PipController.globalMuted.collectAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val making = studio?.isOpen == true
    val onScreen = lifecycle.isAtLeast(Lifecycle.State.RESUMED) && !making && tab?.covered != true
    val profileVersion by eventRepo.profileVersion.collectAsState()

    val keys = ui.bites.map { it.key }
    // Back on the tab: the page that was on screen, also when clips came or went meanwhile.
    val lastPage = remember { if (tab == null) null else viewModel.lastPage() }
    val pager = rememberPagerState(initialPage = lastPage ?: 0) { ui.bites.size + 1 }
    val page = pager.currentPage

    // The pager stays on the clip in view when others come or go. When that clip itself
    // left, or it showed the message after the last one, it has to be told where to go.
    val shown = remember { arrayOf(keys) }
    SideEffect {
        val before = shown[0]
        if (before == keys) return@SideEffect
        shown[0] = keys
        if (before.getOrNull(page) !in keys) {
            pager.requestScrollToPage(BitesList.pageAfter(before, keys, page))
        }
    }
    DisposableEffect(Unit) {
        if (lastPage != null && lastPage != pager.currentPage) pager.requestScrollToPage(lastPage)
        onDispose {}
    }
    val current = keys.getOrNull(page)
    LaunchedEffect(page, current) { viewModel.showing(page, keys) }
    LaunchedEffect(online) { if (online && viewModel.ui.value.failed) viewModel.tryAgain() }
    if (tab != null) {
        val handled = remember { intArrayOf(tab.tapped) }
        LaunchedEffect(tab.tapped) {
            if (tab.tapped == handled[0]) return@LaunchedEffect
            handled[0] = tab.tapped
            // Offline there's nothing new to look for, and the clips that are here would be gone.
            if (pager.currentPage > 0) pager.scrollToPage(0) else if (online) viewModel.load()
        }
    }
    LightStatusBarIcons()

    // With a screen reader on, the next clip starts at the clip itself. Otherwise the reader
    // lands on its last button, and the cook and the text are easy to miss.
    val reader = rememberScreenReader()
    val start = remember { FocusRequester() }
    val inView = if (keys.isEmpty()) null else keys.getOrNull(pager.settledPage) ?: "end"
    val before = remember { arrayOf(inView) }
    LaunchedEffect(inView, reader, onScreen) {
        if (inView == before[0]) return@LaunchedEffect
        val turned = before[0] != null && inView != null
        if (turned && reader && onScreen) {
            delay(READER_WAIT_MS)
            // Fails when that page is gone already.
            runCatching { start.requestFocus() }
        }
        before[0] = inView
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        VerticalPager(
            state = pager,
            beyondViewportPageCount = 1,
            key = { ui.bites.getOrNull(it)?.key ?: "end" },
            modifier = Modifier.fillMaxSize(),
        ) { index ->
            val bite = ui.bites.getOrNull(index)
            val first = if (reader && index == pager.settledPage) Modifier.focusRequester(start).focusable() else Modifier
            if (bite == null) {
                EndMessage(
                    text = when {
                        !ui.ended -> null
                        ui.failed -> R.string.bites_load_failed
                        ui.found -> R.string.bites_end
                        else -> R.string.bites_empty
                    },
                    spinner = online || ui.bites.isNotEmpty(),
                    onRetry = viewModel::tryAgain.takeIf { ui.failed },
                    first = first,
                )
            } else {
                val profile = remember(profileVersion, bite.event.pubkey) { eventRepo.getProfileData(bite.event.pubkey) }
                LaunchedEffect(bite.event.pubkey) {
                    if (eventRepo.getProfileData(bite.event.pubkey) == null) {
                        eventRepo.requestProfileIfMissing(bite.event.pubkey, bite.relays)
                    }
                }
                val active = index == page && onScreen
                var recipe by remember(bite.event.id) { mutableStateOf<Nip71.Coordinate?>(null) }
                LaunchedEffect(bite.event.id, active) {
                    if (active && recipe == null) recipe = viewModel.recipeOf(bite.event)
                }
                BiteCard(
                    bite = bite,
                    name = profile?.displayString ?: bite.event.pubkey.toNpub().let { "${it.take(12)}...${it.takeLast(4)}" },
                    picture = profile?.picture,
                    load = index == page || index == page + 1,
                    active = active,
                    muted = muted,
                    online = online,
                    onSkip = { viewModel.skip(bite.key) },
                    onSound = { PipController.globalMuted.value = !muted },
                    onProfile = { onProfileClick(bite.event.pubkey) },
                    onRecipe = recipe?.let { { onRecipeClick(it) } },
                    onBlock = { onBlock(bite.event.pubkey) }.takeIf { bite.event.pubkey != userPubkey },
                    onDelete = onDelete?.takeIf { bite.event.pubkey == userPubkey }?.let { { it(bite) } },
                    onlyInMine = tab != null && ui.notInFresh && bite.event.pubkey == userPubkey,
                    onAskToJoin = tab?.onAskToJoin,
                    modifier = first,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(12.dp),
        ) {
            if (tab == null) BiteButton(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cd_back), onBack)
            else {
                IconButton(onClick = tab.onOpenDrawer, modifier = Modifier.size(48.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape)) {
                    ProfilePicture(url = tab.picture, size = 40)
                }
            }
            Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                if (!online) {
                    Text(
                        text = stringResource(R.string.bites_offline),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White,
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                } else if (tab != null) {
                    Text(
                        text = stringResource(R.string.drawer_bites),
                        style = MaterialTheme.typography.titleMedium.copy(shadow = Shadow(Color.Black, blurRadius = 8f)),
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                }
            }
            if (studio != null) MakeButton(studio, making)
        }
    }
}

/** The camera, with a dot when a Bite wasn't posted yet. */
@Composable
private fun MakeButton(studio: BiteStudio, making: Boolean) {
    val phase by studio.posting.phase.collectAsState()
    var waiting by remember { mutableStateOf(false) }
    // One that's being posted isn't waiting for anything.
    LaunchedEffect(studio, making, phase::class) { waiting = !making && studio.isWaiting() }
    Box {
        BiteButton(Icons.Filled.PhotoCamera, stringResource(if (waiting) R.string.bites_finish else R.string.bites_make), studio::make)
        if (waiting) {
            Box(
                Modifier.align(Alignment.TopEnd).size(14.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape),
            )
        }
    }
}

@Composable
private fun BiteCard(
    bite: Bite,
    name: String,
    picture: String?,
    load: Boolean,
    active: Boolean,
    muted: Boolean,
    online: Boolean,
    onSkip: () -> Unit,
    onSound: () -> Unit,
    onProfile: () -> Unit,
    onRecipe: (() -> Unit)?,
    onBlock: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onlyInMine: Boolean,
    onAskToJoin: (() -> Unit)?,
    modifier: Modifier,
) {
    val event = bite.event
    val video = remember(event.id) { BiteVideo.of(event) } ?: return
    val title = remember(event.id) { Nip71.getTitle(event)?.trim().orEmpty() }
    val caption = remember(event.id) { event.content.trim() }
    val heading = remember(event.id) { BiteRules.titleToShow(title, caption) }
    val label = title.ifEmpty { stringResource(R.string.bites_video_by, name) }

    BoxWithConstraints(modifier.fillMaxSize().semantics { contentDescription = label }) {
        // A phone on its side has little height left for words.
        val low = maxHeight < 480.dp
        if (load) {
            BitePlayer(video, active, muted, online, onSkip, Modifier.fillMaxSize())
        }
        Row(
            verticalAlignment = Alignment.Bottom,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(0f to Color.Transparent, 0.3f to Color.Black.copy(alpha = 0.6f), 1f to Color.Black.copy(alpha = 0.8f)))
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .padding(start = 14.dp, end = 14.dp, top = if (low) 24.dp else 64.dp, bottom = 16.dp),
        ) {
            // A screen reader goes through all of the text, then all of the buttons.
            Column(Modifier.weight(1f).semantics { isTraversalGroup = true }) {
                if (onlyInMine) NotInFreshLabel(onAskToJoin)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.heightIn(min = 48.dp).clickable(onClick = onProfile),
                ) {
                    ProfilePicture(url = picture, size = 36)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        name,
                        style = MaterialTheme.typography.titleSmall,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (heading.isNotEmpty()) {
                    Text(
                        heading,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = if (low) 1 else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (caption.isNotEmpty()) Caption(caption, active, lines = if (low) 1 else 2, openHeight = if (low) 120.dp else 260.dp)
                if (onRecipe != null) {
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = onRecipe, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Outlined.Restaurant, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.bites_view_recipe))
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            val buttons: @Composable () -> Unit = { BiteButtons(bite, title, muted, onSound, onBlock, onDelete) }
            val together = Modifier.semantics { isTraversalGroup = true }
            if (low) Row(together, horizontalArrangement = Arrangement.spacedBy(12.dp)) { buttons() }
            else Column(together, verticalArrangement = Arrangement.spacedBy(12.dp)) { buttons() }
        }
    }
}

/** On the cook's own clip, when others don't see it in the Bites tab. Never says why. */
@Composable
private fun NotInFreshLabel(onAskToJoin: (() -> Unit)?) {
    var open by remember { mutableStateOf(false) }
    TextButton(
        onClick = { open = true },
        colors = ButtonDefaults.textButtonColors(containerColor = Color.Black.copy(alpha = 0.75f), contentColor = Color.White),
        modifier = Modifier.heightIn(min = 48.dp),
    ) {
        Text(stringResource(R.string.bites_not_in_fresh))
    }
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.bites_not_in_fresh)) },
        text = { Text(stringResource(notInFreshText(FeatureFlags.BITES_LIMITED_ON_WEBSITE))) },
        confirmButton = {
            // "Ask to join Fresh" goes here. It has to exist before the tab is switched on.
            if (onAskToJoin != null) {
                Button(onClick = {
                    open = false
                    onAskToJoin()
                }) { Text(stringResource(R.string.bites_ask_to_join)) }
            }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.btn_ok)) } },
    )
}

/** Where others can still see the clip depends on the website. */
internal fun notInFreshText(limitedOnWebsite: Boolean): Int =
    if (limitedOnWebsite) R.string.bites_not_in_fresh_link else R.string.bites_not_in_fresh_website

@Composable
private fun Caption(text: String, active: Boolean, lines: Int, openHeight: Dp) {
    var open by remember(active) { mutableStateOf(false) }
    var cut by remember { mutableStateOf(false) }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = Color.White,
        maxLines = if (open) Int.MAX_VALUE else lines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { if (!open) cut = it.hasVisualOverflow },
        modifier = if (open) Modifier.heightIn(max = openHeight).verticalScroll(rememberScrollState()) else Modifier,
    )
    if (cut) {
        TextButton(onClick = { open = !open }) {
            Text(stringResource(if (open) R.string.bites_less else R.string.bites_more), color = Color.White)
        }
    }
}

@Composable
private fun BiteButtons(
    bite: Bite,
    title: String,
    muted: Boolean,
    onSound: () -> Unit,
    onBlock: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    val context = LocalContext.current
    BiteButton(
        if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
        stringResource(if (muted) R.string.bites_sound_on else R.string.bites_sound_off),
        onSound,
    )
    BiteButton(Icons.Outlined.IosShare, stringResource(R.string.btn_share)) {
        shareBite(context, bite, title)
    }
    if (LocalReporter.current.canReport(bite.event.pubkey) || onBlock != null || onDelete != null) {
        var open by remember { mutableStateOf(false) }
        Box {
            BiteButton(Icons.Filled.MoreVert, stringResource(R.string.bites_menu)) { open = true }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                ReportMenuItem(ReportTarget.of(bite.event)) { open = false }
                if (onBlock != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.btn_block)) },
                        trailingIcon = { Icon(Icons.Outlined.Block, contentDescription = null) },
                        onClick = {
                            open = false
                            onBlock()
                        },
                    )
                }
                if (onDelete != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.btn_delete)) },
                        trailingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
                        onClick = {
                            open = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

/** After the last clip. No [text] while more is being read. [first] goes on what a screen reader says first. */
@Composable
private fun EndMessage(text: Int?, spinner: Boolean, onRetry: (() -> Unit)?, first: Modifier) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        modifier = Modifier.fillMaxSize().padding(24.dp),
    ) {
        if (text != null) Text(stringResource(text), color = Color.White, textAlign = TextAlign.Center, modifier = first)
        else if (spinner) BiteLoading(true, first)
        if (onRetry != null) Button(onClick = onRetry) { Text(stringResource(R.string.bites_try_again)) }
    }
}

/** The screen is black in both themes, so the clock and battery have to be white. */
@Composable
private fun LightStatusBarIcons() {
    val view = LocalView.current
    val bars = remember(view) { view.context.findHostActivity()?.window?.let { WindowCompat.getInsetsController(it, view) } } ?: return
    // Asked from the theme, not from the window: Android may rebuild the app while Bites is open,
    // and then the window doesn't have the theme's icons yet.
    val lightTheme by rememberUpdatedState(MaterialTheme.colorScheme.background.luminance() > 0.5f)
    // An effect like the app's own, so it runs after that one, also when the theme changes here.
    LaunchedEffect(bars, lightTheme) { bars.isAppearanceLightStatusBars = false }
    DisposableEffect(bars) { onDispose { bars.isAppearanceLightStatusBars = lightTheme } }
}
