package cooking.zap.app.ui.screen

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Tag
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clipToBounds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.toNpub
import cooking.zap.app.nostr.Nip88
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.SendChoices
import cooking.zap.app.nostr.PollEnds
import cooking.zap.app.nostr.OnlyFoodCompose
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MentionCandidate
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.R
import cooking.zap.app.ui.component.AltTextEditorSheet
import cooking.zap.app.ui.component.FoodTagPickerSheet
import cooking.zap.app.ui.component.ComposerMoreSheet
import cooking.zap.app.ui.component.EmojiShortcodePopup
import cooking.zap.app.ui.component.EmojiVisualTransformation
import cooking.zap.app.ui.component.MentionOutputTransformation
import cooking.zap.app.ui.component.ProfilePicture
import cooking.zap.app.ui.component.RetryingAsyncImage
import cooking.zap.app.ui.component.RichContent
import cooking.zap.app.ui.component.composeNoteContent
import cooking.zap.app.ui.component.isVideoSlot
import cooking.zap.app.ui.component.parseImetaTags
import cooking.zap.app.ui.component.detectEmojiAutocomplete
import cooking.zap.app.ui.component.insertEmojiShortcode
import cooking.zap.app.ui.theme.WispThemeColors
import cooking.zap.app.viewmodel.ComposeViewModel
import cooking.zap.app.viewmodel.PowManager
import cooking.zap.app.viewmodel.PowStatus
import cooking.zap.app.viewmodel.ScheduleTime
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.time.ZoneId

private val QUOTED_URL_REGEX = Regex("""https?://\S+""")
private val QUOTED_IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
private val QUOTED_VIDEO_EXTS = setOf("mp4", "mov", "webm", "m4v", "avi", "mkv")

private fun mediaExt(url: String): String =
    url.trimEnd('.', ',', ')', ']', '!', '"')
        .substringBefore('?').substringBefore('#')
        .substringAfterLast('/').substringAfterLast('.')
        .lowercase()

/**
 * Splits a quoted note into a lead image URL (if any) and its text with media
 * URLs removed, so the composer preview can render tidy text plus one cropped
 * thumbnail instead of a full-height image gallery that overflows the card.
 */
private fun quotedPreviewParts(event: NostrEvent): Pair<String?, String> {
    val urls = QUOTED_URL_REGEX.findAll(event.content).map { it.value }.toList()
    val imageUrls = urls.filter { mediaExt(it) in QUOTED_IMAGE_EXTS }
    val videoUrls = urls.filter { mediaExt(it) in QUOTED_VIDEO_EXTS }
    // Pick a still image to show as the thumbnail without accidentally handing a
    // video (or other non-image) URL to AsyncImage: prefer image-mime imeta URLs,
    // then a video's poster ("image"), then a bare URL whose extension looks like
    // an image. Entries with mime == null are only used when they look like images.
    val imetaThumb = parseImetaTags(event.tags).values.firstNotNullOfOrNull { meta ->
        when {
            meta.mime?.startsWith("image") == true -> meta.url
            meta.mime?.startsWith("video") == true -> meta.image
            meta.image != null -> meta.image
            meta.mime == null && mediaExt(meta.url) in QUOTED_IMAGE_EXTS -> meta.url
            else -> null
        }
    }
    val firstImage = imageUrls.firstOrNull() ?: imetaThumb
    var text = event.content
    (imageUrls + videoUrls).forEach { text = text.replace(it, "") }
    return firstImage to text.trim()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ComposeScreen(
    viewModel: ComposeViewModel,
    relayPool: RelayPool,
    replyTo: NostrEvent?,
    quoteTo: NostrEvent? = null,
    onBack: () -> Unit,
    onSaveDraft: () -> Unit = {},
    outboxRouter: cooking.zap.app.relay.OutboxRouter? = null,
    eventRepo: EventRepository? = null,
    profileRepo: ProfileRepository? = null,
    userPubkey: String? = null,
    signer: cooking.zap.app.nostr.NostrSigner? = null,
    onNotePublished: (() -> Unit)? = null,
    powManager: PowManager? = null,
    powPrefs: PowPreferences? = null,
    resolvedEmojis: Map<String, String> = emptyMap()
) {
    val content by viewModel.content.collectAsState()
    val publishing by viewModel.publishing.collectAsState()
    val foodTagSuggestions by viewModel.foodTagSuggestions.collectAsState()
    var showFoodTagPicker by remember { mutableStateOf(false) }
    var showFoodTagConfirm by remember { mutableStateOf(false) }
    val restoredDraft by viewModel.restoredDraft.collectAsState()
    val error by viewModel.error.collectAsState()
    val uploadedUrls by viewModel.uploadedUrls.collectAsState()
    // Attachment slots (ordered, authoritative — the editor text never carries
    // an attachment URL). Preview renders composeNoteContent(text, media).
    val composerMedia by viewModel.composerMedia.collectAsState()
    // Bare pasted URLs offered — never auto-converted — as attachment slots.
    val urlCandidates by viewModel.attachableUrlCandidates.collectAsState()
    val uploadProgress by viewModel.uploadProgress.collectAsState()
    val countdownSeconds by viewModel.countdownSeconds.collectAsState()
    val countdownTotalSeconds by viewModel.countdownTotalSeconds.collectAsState()
    val countdownStartedAt by viewModel.countdownStartedAt.collectAsState()
    val mentionCandidates by viewModel.mentionCandidates.collectAsState()
    val mentionQuery by viewModel.mentionQuery.collectAsState()
    val explicit by viewModel.explicit.collectAsState()
    val sendChoices by viewModel.sendChoices.collectAsState()
    val pollEnds by viewModel.pollEnds.collectAsState()
    val hashtags by viewModel.hashtags.collectAsState()
    val powEnabled by viewModel.powEnabled.collectAsState()
    val galleryMode by viewModel.galleryMode.collectAsState()
    val pollEnabled by viewModel.pollEnabled.collectAsState()
    val pollOptions by viewModel.pollOptions.collectAsState()
    val pollType by viewModel.pollType.collectAsState()
    val isZapPoll by viewModel.isZapPoll.collectAsState()
    val zapPollMinSats by viewModel.zapPollMinSats.collectAsState()
    val zapPollMaxSats by viewModel.zapPollMaxSats.collectAsState()
    val zapPollConsensus by viewModel.zapPollConsensus.collectAsState()
    val scheduleEnabled by viewModel.scheduleEnabled.collectAsState()
    val scheduleTimestamp by viewModel.scheduleTimestamp.collectAsState()
    val privateReply by viewModel.privateReply.collectAsState()
    val privateReplyLocked by viewModel.privateReplyLocked.collectAsState()
    // Alt text (NIP-92 imeta) — per-image editor state (alt-text handoff §3)
    val altTexts by viewModel.altTexts.collectAsState()
    val altGeneration by viewModel.altGeneration.collectAsState()
    var altEditorUrl by remember { mutableStateOf<String?>(null) }

    altEditorUrl?.let { url ->
        AltTextEditorSheet(
            url = url,
            initialAlt = altTexts[url] ?: "",
            generation = altGeneration,
            onGenerate = { viewModel.generateAltText(url, signer) },
            onConsumeGeneration = { viewModel.consumeAltGeneration() },
            onSave = { value ->
                viewModel.setAltText(url, value)
                altEditorUrl = null
                viewModel.consumeAltGeneration()
            },
            onDismiss = {
                altEditorUrl = null
                viewModel.consumeAltGeneration()
            }
        )
    }

    if (showFoodTagPicker) {
        FoodTagPickerSheet(
            tagCount = viewModel.foodTagCount,
            overCap = viewModel.foodTagsOverCap,
            isSelected = viewModel::isFoodTagSelected,
            atCap = viewModel.foodTagsAtCap,
            onToggle = { viewModel.toggleFoodTag(it) },
            onDismiss = { showFoodTagPicker = false }
        )
    }

    // OnlyFood publish confirm: "Add #foodstr" is a tap, so nothing is
    // added on its own. At the cap the tag can't be added (the toggle is a
    // no-op), so the one-tap fix is not offered; the user has to free a slot.
    if (showFoodTagConfirm) {
        AlertDialog(
            onDismissRequest = { showFoodTagConfirm = false },
            title = { Text(stringResource(R.string.tag_confirm_title)) },
            text = { Text(OnlyFoodCompose.noFoodTagMessage(content.text, hashtags)) },
            dismissButton = {
                if (!viewModel.foodTagsAtCap) {
                    TextButton(onClick = {
                        showFoodTagConfirm = false
                        if (viewModel.toggleFoodTag(OnlyFoodCompose.DEFAULT_TAG)) {
                            viewModel.publish(
                                relayPool = relayPool,
                                replyTo = replyTo,
                                quoteTo = quoteTo,
                                onSuccess = { onBack() },
                                outboxRouter = outboxRouter,
                                signer = signer,
                                onNotePublished = onNotePublished,
                                powManager = powManager,
                                powPrefs = powPrefs,
                                resolvedEmojis = resolvedEmojis
                            )
                        }
                    }) {
                        Text(stringResource(R.string.tag_confirm_add_default))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showFoodTagConfirm = false
                    viewModel.publish(
                        relayPool = relayPool,
                        replyTo = replyTo,
                        quoteTo = quoteTo,
                        onSuccess = { onBack() },
                        outboxRouter = outboxRouter,
                        signer = signer,
                        onNotePublished = onNotePublished,
                        powManager = powManager,
                        powPrefs = powPrefs,
                        resolvedEmojis = resolvedEmojis
                    )
                }) {
                    Text(stringResource(R.string.tag_confirm_post_anyway))
                }
            }
        )
    }

    LaunchedEffect(replyTo) {
        viewModel.configureForReply(replyTo)
    }
    val powStatus = powManager?.status?.collectAsState()?.value ?: PowStatus.Idle
    val isMiningBusy = powStatus is PowStatus.Mining
    val context = LocalContext.current

    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var pendingDateMillis by remember { mutableStateOf<Long?>(null) }
    var showGifPicker by remember { mutableStateOf(false) }
    // Secondary panel: NSFW / PoW / schedule / private reply / draft live here
    // instead of crowding the attach row (composer redesign, Oct 2026).
    var showMoreSheet by remember { mutableStateOf(false) }

    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    // Countdown progress (smooth, ~60fps)
    var countdownProgress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(countdownStartedAt) {
        if (countdownStartedAt == null) { countdownProgress = 0f; return@LaunchedEffect }
        val totalMs = countdownTotalSeconds * 1000L
        val startTime = countdownStartedAt!!
        while (true) {
            val elapsed = System.currentTimeMillis() - startTime
            countdownProgress = (elapsed.toFloat() / totalMs).coerceIn(0f, 1f)
            if (countdownProgress >= 1f) break
            delay(16)
        }
    }

    // Scroll preview to top of viewport when countdown active and keyboard gone
    val scrollState = rememberScrollState()
    var previewTopOffsetPx by remember { mutableIntStateOf(0) }
    LaunchedEffect(imeVisible, countdownSeconds) {
        if (!imeVisible && countdownSeconds != null) {
            val showPreview = content.text.isNotBlank() || uploadedUrls.isNotEmpty() ||
                (pollEnabled && pollOptions.any { it.isNotBlank() })
            if (showPreview) scrollState.animateScrollTo(previewTopOffsetPx)
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.uploadMedia(uris, context.contentResolver, signer)
    }

    val outputTransformation = remember(profileRepo, resolvedEmojis) {
        MentionOutputTransformation(
            resolveDisplayName = { bech32 ->
                if (profileRepo == null) return@MentionOutputTransformation null
                try {
                    val data = Nip19.decodeNostrUri("nostr:$bech32")
                    if (data is cooking.zap.app.nostr.NostrUriData.ProfileRef) {
                        profileRepo.get(data.pubkey)?.displayString
                    } else null
                } catch (_: Exception) { null }
            },
            resolvedEmojis = resolvedEmojis
        )
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                topBar = {
            TopAppBar(
                title = {
                    Text(
                        when {
                            galleryMode -> stringResource(R.string.compose_gallery_mode)
                            quoteTo != null -> stringResource(R.string.compose_quote)
                            replyTo != null -> stringResource(R.string.compose_reply)
                            else -> stringResource(R.string.compose_new_post)
                        }
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                actions = {
                    if (replyTo != null || quoteTo != null) {
                        // No gallery toggle when replying or quoting
                    } else if (galleryMode) {
                        OutlinedButton(
                            onClick = { viewModel.toggleGalleryMode() },
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, WispThemeColors.zapColor),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = WispThemeColors.zapColor),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(
                                Icons.AutoMirrored.Outlined.Article,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.compose_switch_to_text))
                        }
                    } else {
                        OutlinedButton(
                            onClick = { viewModel.toggleGalleryMode() },
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, WispThemeColors.zapColor),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = WispThemeColors.zapColor),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(
                                Icons.Outlined.PhotoLibrary,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.compose_switch_to_gallery))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                // Lift the whole column above the keyboard. The app bottom nav is hidden
                // while the composer keyboard is open (see Navigation.kt), so there's no
                // reserved nav height to double-count here — imePadding alone is correct.
                // Consuming the nav-bar inset would subtract it from imePadding and leave
                // the Publish button partially under the keyboard on 3-button-nav devices.
                .imePadding()
        ) {
            if (galleryMode) {
                // ---- Gallery mode: completely separate layout ----
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 16.dp)
                        .padding(top = 16.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    // Upload area
                    GalleryComposeSection(
                        uploadedUrls = uploadedUrls,
                        uploadProgress = uploadProgress,
                        countdownSeconds = countdownSeconds,
                        savedAltUrls = altTexts.keys,
                        isImageUpload = { viewModel.isImageUpload(it) },
                        isVideoUpload = { isVideoSlot(it, composerMedia) },
                        onEditAlt = { altEditorUrl = it },
                        onPickMedia = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        },
                        onRemoveUrl = { viewModel.removeMediaUrl(it) },
                        onMoveMedia = { from, to -> viewModel.moveMedia(from, to) }
                    )

                    Spacer(Modifier.height(12.dp))

                    // Emoji shortcode autocomplete for gallery caption
                    val galleryEmojiState = remember(content) { detectEmojiAutocomplete(content) }
                    if (galleryEmojiState != null) {
                        EmojiShortcodePopup(
                            query = galleryEmojiState.query,
                            resolvedEmojis = resolvedEmojis,
                            onSelect = { shortcode ->
                                val newTfv = insertEmojiShortcode(content, galleryEmojiState.triggerIndex, shortcode)
                                viewModel.updateContent(newTfv)
                            }
                        )
                    }

                    // Caption text field (plain OutlinedTextField, no GIF keyboard / contentReceiver)
                    val galleryEmojiVisual = remember(resolvedEmojis) {
                        EmojiVisualTransformation(resolvedEmojis)
                    }
                    OutlinedTextField(
                        value = content,
                        onValueChange = { new ->
                            if (!cooking.zap.app.ui.component.NsecPasteGuard.blockIfNsec(content.text, new.text)) {
                                viewModel.updateContent(new)
                            }
                        },
                        placeholder = { Text(stringResource(R.string.compose_gallery_placeholder)) },
                        enabled = !publishing && countdownSeconds == null,
                        visualTransformation = galleryEmojiVisual,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 100.dp),
                        maxLines = 8
                    )

                    // Toolbar row, redesigned: photo picker + secondary panel
                    // (gallery redesign, Oct 2026). NSFW/PoW/schedule live in the
                    // sheet now.
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                                )
                            },
                            enabled = uploadProgress == null && countdownSeconds == null
                        ) {
                            Icon(Icons.Outlined.Image, contentDescription = stringResource(R.string.cd_attach_media))
                        }

                        Spacer(Modifier.weight(1f))

                        Box(contentAlignment = Alignment.TopEnd) {
                            IconButton(onClick = { showMoreSheet = true }) {
                                Icon(
                                    Icons.Outlined.MoreHoriz,
                                    contentDescription = stringResource(R.string.cd_more_options)
                                )
                            }
                            if (explicit || powEnabled || scheduleEnabled) {
                                Box(
                                    modifier = Modifier
                                        .padding(top = 10.dp, end = 10.dp)
                                        .size(8.dp)
                                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                                )
                            }
                        }
                    }

                    OnlySomeRelaysRow(sendChoices, onSendToEveryone = { viewModel.sendToEveryone() })

                    // NSFW feedback banner
                    AnimatedVisibility(
                        visible = explicit,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.content_marked_nsfw),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }

                    // Schedule info banner
                    AnimatedVisibility(
                        visible = scheduleEnabled && scheduleTimestamp != null,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clickable { showDatePicker = true }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Schedule,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                val formattedTime = scheduleTimestamp?.let {
                                    val fmt = SimpleDateFormat("MMM d, yyyy 'at' h:mm a", Locale.getDefault())
                                    fmt.format(Date(it * 1000))
                                } ?: ""
                                Text(
                                    text = "Scheduled for $formattedTime",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "Remove schedule",
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable { viewModel.toggleSchedule() }
                                )
                            }
                        }
                    }

                    // Hashtag chips
                    AnimatedVisibility(
                        visible = hashtags.isNotEmpty(),
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Row(
                            verticalAlignment = Alignment.Top,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp, horizontal = 4.dp)
                        ) {
                            Icon(
                                Icons.Outlined.Tag,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                                modifier = Modifier
                                    .size(16.dp)
                                    .padding(top = 2.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                hashtags.forEach { tag ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    ) {
                                        Text(
                                            text = "#$tag",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    error?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            } else {
                // ---- Regular note mode: existing compose flow ----
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 16.dp)
                        .padding(top = 16.dp)
                        .verticalScroll(scrollState)
                ) {
                    // Auto-restored draft: say so, and offer a way out to a fresh post.
                    if (restoredDraft && countdownSeconds == null && !publishing) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.compose_restored_draft_notice),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { viewModel.discardRestoredDraft(relayPool, signer) }) {
                                Text(stringResource(R.string.compose_restored_draft_discard))
                            }
                        }
                    }

                    // Reply context (expandable)
                    replyTo?.let {
                        val replyProfile = profileRepo?.get(it.pubkey)
                        val replyAuthorName = replyProfile?.displayString
                            ?: it.pubkey.toNpub().let { npub -> "${npub.take(12)}...${npub.takeLast(4)}" }
                        var replyExpanded by remember { mutableStateOf(false) }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 12.dp)
                                .clickable { replyExpanded = !replyExpanded }
                        ) {
                            Column(
                                modifier = Modifier
                                    .animateContentSize()
                                    .padding(12.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    ProfilePicture(url = replyProfile?.picture, size = 24)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.compose_replying_to),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = replyAuthorName,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(
                                        imageVector = if (replyExpanded) Icons.Filled.KeyboardArrowUp
                                            else Icons.Filled.KeyboardArrowDown,
                                        contentDescription = if (replyExpanded) "Collapse" else "Expand",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                if (it.content.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = if (replyExpanded) it.content
                                            else it.content.take(140) + if (it.content.length > 140) "..." else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = if (replyExpanded) Int.MAX_VALUE else 2
                                    )
                                }
                            }
                        }
                    }

                    // Mention autocomplete dropdown
                    AnimatedVisibility(
                        visible = mentionQuery != null && mentionCandidates.isNotEmpty(),
                        enter = fadeIn() + slideInVertically(),
                        exit = fadeOut() + slideOutVertically()
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            tonalElevation = 3.dp,
                            shadowElevation = 2.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 200.dp)
                                .padding(bottom = 4.dp)
                        ) {
                            LazyColumn {
                                items(mentionCandidates, key = { it.profile.pubkey }) { candidate ->
                                    MentionCandidateRow(
                                        candidate = candidate,
                                        onClick = { viewModel.selectMention(candidate) }
                                    )
                                }
                            }
                        }
                    }

                    // Emoji shortcode autocomplete
                    val emojiState = remember(content) { detectEmojiAutocomplete(content) }
                    if (emojiState != null && mentionQuery == null) {
                        EmojiShortcodePopup(
                            query = emojiState.query,
                            resolvedEmojis = resolvedEmojis,
                            onSelect = { shortcode ->
                                val newTfv = insertEmojiShortcode(content, emojiState.triggerIndex, shortcode)
                                viewModel.updateContent(newTfv)
                            }
                        )
                    }

                    // Text field with GIF keyboard support via BasicTextField(TextFieldState)
                    val textFieldState = remember { TextFieldState(content.text) }
                    val enabled = !publishing && countdownSeconds == null

                    // Sync ViewModel -> TextFieldState (for programmatic updates: mention select, draft restore)
                    LaunchedEffect(content) {
                        if (textFieldState.text.toString() != content.text) {
                            textFieldState.edit {
                                replace(0, length, content.text)
                                selection = content.selection
                            }
                        }
                    }

                    // Sync TextFieldState -> ViewModel (for user typing)
                    LaunchedEffect(textFieldState) {
                        snapshotFlow {
                            textFieldState.text.toString() to textFieldState.selection
                        }.collect { (text, selection) ->
                            if (text != content.text) {
                                viewModel.updateContent(TextFieldValue(text, selection))
                            }
                        }
                    }

                    BasicTextField(
                        state = textFieldState,
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp)
                            .contentReceiver(object : ReceiveContentListener {
                                override fun onReceive(
                                    transferableContent: TransferableContent
                                ): TransferableContent? {
                                    if (!transferableContent.hasMediaType(MediaType.Image)) {
                                        return transferableContent
                                    }
                                    val clipData = transferableContent.clipEntry.clipData
                                    val uris = (0 until clipData.itemCount)
                                        .mapNotNull { i -> clipData.getItemAt(i).uri }
                                    if (uris.isNotEmpty()) {
                                        viewModel.uploadMedia(uris, context.contentResolver, signer)
                                    }
                                    return transferableContent.consume { item -> item.uri != null }
                                }
                            }),
                        enabled = enabled,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        inputTransformation = cooking.zap.app.ui.component.NsecPasteGuard.inputTransformation,
                        lineLimits = TextFieldLineLimits.MultiLine(),
                        outputTransformation = outputTransformation,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        decorator = { innerTextField ->
                            // Borderless composer (matches iOS): no outline, no filled
                            // container — just the field and a muted placeholder overlay.
                            Box(modifier = Modifier.fillMaxWidth()) {
                                // Keyed to the local TextFieldState (not the collected
                                // ViewModel flow) so it can't lag what's on screen.
                                if (textFieldState.text.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.compose_placeholder),
                                        style = MaterialTheme.typography.bodyLarge.copy(
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                        )
                                    )
                                }
                                innerTextField()
                            }
                        }
                    )

                    // OnlyFood tag pills (iOS parity, wisp #83/#92/#98): shown
                    // when the composer was opened from the OnlyFood feed, so
                    // the author can tag the note into the feed they're
                    // writing from. The body text stays the source of truth —
                    // a pill toggle appends/removes the `#tag` token.
                    if (!galleryMode && foodTagSuggestions) {
                        FoodTagSuggestionRow(
                            hashtags = hashtags,
                            count = viewModel.foodTagCount,
                            atCap = viewModel.foodTagsAtCap,
                            overCap = viewModel.foodTagsOverCap,
                            isSelected = viewModel::isFoodTagSelected,
                            onToggle = { viewModel.toggleFoodTag(it) },
                            onOpenPicker = { showFoodTagPicker = true }
                        )
                    }

                    // Pasted-link offers, above the attachments section: every
                    // URL on a URL-only line becomes an attachment slot on tap
                    // (paste several and each gets its own offer). Offered,
                    // never auto-converted — a URL a person wrote can be
                    // deliberate prose; the sentence form ("mirror at … if the
                    // first dies") gets no offer.
                    if (!galleryMode && urlCandidates.isNotEmpty()) {
                        urlCandidates.forEach { candidate ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp)
                                    .clickable { viewModel.attachUrl(candidate) }
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.AttachFile,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        // Sidecar parity: no filename/URL in
                                        // the prompt — the offer itself is the
                                        // affordance, the thumbnail follows.
                                        text = stringResource(R.string.compose_attach_pasted_link),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    // Attachment strip (inline note/reply mode), under the text
                    // entry field: the thumbnails are where order is changed —
                    // arrow steppers on every cell (touch and keyboard both
                    // reach them), plus the per-image alt chip and remove. Alt
                    // text writes by URL, not index, so it follows its image
                    // through a reorder for free.
                    if (!galleryMode && uploadedUrls.isNotEmpty()) {
                        AttachmentThumbStrip(
                            urls = uploadedUrls,
                            isVideoUpload = { isVideoSlot(it, composerMedia) },
                            savedAltUrls = altTexts.keys,
                            onEditAlt = { altEditorUrl = it },
                            onRemove = { viewModel.removeMediaUrl(it) },
                            onMove = { from, to -> viewModel.moveMedia(from, to) }
                        )

                        // Read-only accounting for attachments that are no
                        // longer visible in the editor text: one collapsed
                        // line, expanding to one row per URL. Reordering
                        // belongs to the thumbnails — two places to change
                        // one array is two places to keep in step.
                        AttachmentSummaryDrawer(urls = uploadedUrls)
                    }

                    // Quoted post preview — shown below the comment so the user's
                    // note sits on top of the quoted note (matches iOS Wisp). Renders
                    // the quoted note richly (media + hashtags/mentions); the body is
                    // height-capped and clipped so a long/media-heavy note is cut off
                    // rather than pushing the composer off screen.
                    quoteTo?.let {
                        val quoteProfile = profileRepo?.get(it.pubkey)
                        val quoteAuthorName = quoteProfile?.displayString
                            ?: it.pubkey.toNpub().let { npub -> "${npub.take(12)}...${npub.takeLast(4)}" }
                        Spacer(Modifier.height(12.dp))
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(8.dp)
                                )
                        ) {
                            val (quoteImage, quoteText) = remember(it.id) { quotedPreviewParts(it) }
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    ProfilePicture(url = quoteProfile?.picture, size = 20)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(R.string.compose_quoting, quoteAuthorName),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                // Text (media URLs stripped), height-capped so a long note is
                                // cut off rather than pushing the composer around.
                                if (quoteText.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    Box(
                                        modifier = Modifier
                                            .heightIn(max = 96.dp)
                                            .clipToBounds()
                                    ) {
                                        RichContent(
                                            content = quoteText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            eventRepo = eventRepo,
                                            imetaMap = emptyMap()
                                        )
                                    }
                                }
                                // A single cropped thumbnail — fixed height, cropped to fit so
                                // it never overlaps or stretches the card.
                                if (quoteImage != null) {
                                    Spacer(Modifier.height(8.dp))
                                    AsyncImage(
                                        model = quoteImage,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(140.dp)
                                            .clip(RoundedCornerShape(6.dp))
                                    )
                                }
                            }
                        }
                    }

                    // Attach row, redesigned (composer redesign, Oct 2026):
                    // only what a standard social client offers inline. Media,
                    // GIF, poll, then an overflow into the secondary panel
                    // (NSFW / PoW / schedule / private reply / draft).
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                                )
                            },
                            enabled = uploadProgress == null && countdownSeconds == null
                        ) {
                            Icon(Icons.Outlined.Image, contentDescription = stringResource(R.string.cd_attach_media))
                        }

                        // GIF search (gifs.nostr.build) — not offered in gallery mode,
                        // which has its own video-count constraints that a URL-attached
                        // GIF doesn't participate in.
                        // Wrapped in a 48dp box so it occupies the same slot as the sibling
                        // IconButtons and the row stays evenly spaced.
                        if (!galleryMode) {
                            Box(
                                modifier = Modifier.size(48.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .border(1.5.dp, MaterialTheme.colorScheme.onSurfaceVariant, RoundedCornerShape(6.dp))
                                        .clickable(enabled = uploadProgress == null && countdownSeconds == null) {
                                            showGifPicker = true
                                        }
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_gif),
                                        contentDescription = stringResource(R.string.cd_add_gif),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.height(16.dp)
                                    )
                                }
                            }
                        }

                        IconButton(onClick = { viewModel.togglePoll() }) {
                            Icon(
                                Icons.Outlined.BarChart,
                                contentDescription = stringResource(R.string.cd_add_poll),
                                tint = if (pollEnabled) MaterialTheme.colorScheme.primary
                                       else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Spacer(Modifier.weight(1f))

                        // Secondary panel trigger. Active toggles surface a dot so
                        // state set in the sheet stays visible after it closes.
                        Box(contentAlignment = Alignment.TopEnd) {
                            IconButton(onClick = { showMoreSheet = true }) {
                                Icon(
                                    Icons.Outlined.MoreHoriz,
                                    contentDescription = stringResource(R.string.cd_more_options)
                                )
                            }
                            if (explicit || powEnabled || scheduleEnabled || privateReply) {
                                Box(
                                    modifier = Modifier
                                        .padding(top = 10.dp, end = 10.dp)
                                        .size(8.dp)
                                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                                )
                            }
                        }
                    }

                    // Uploading indicator on its own line as a capsule pill, so
                    // the label never has to wrap inside the crowded icon row.
                    AnimatedVisibility(
                        visible = uploadProgress != null,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 4.dp)
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                shape = RoundedCornerShape(50)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        stringResource(R.string.compose_uploading),
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    // Hashtag chips
                    AnimatedVisibility(
                        visible = hashtags.isNotEmpty(),
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Row(
                            verticalAlignment = Alignment.Top,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp, horizontal = 4.dp)
                        ) {
                            Icon(
                                Icons.Outlined.Tag,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                                modifier = Modifier
                                    .size(16.dp)
                                    .padding(top = 2.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                hashtags.forEach { tag ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    ) {
                                        Text(
                                            text = "#$tag",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Poll editor
                    AnimatedVisibility(
                        visible = pollEnabled,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            // Poll type selector (Standard / Zap)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                horizontalArrangement = Arrangement.Center
                            ) {
                                listOf(false to "Standard" , true to "Zap").forEach { (isZap, label) ->
                                    val selected = isZapPoll == isZap
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                                               else Color.Transparent,
                                        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                                                       else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .weight(1f)
                                            .clickable { if (!selected) viewModel.toggleZapPoll() }
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelLarge,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.padding(vertical = 8.dp)
                                        )
                                    }
                                }
                            }
                            // Polls publish as a dedicated kind (1068 / zap
                            // poll), which clients without poll support hide.
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.padding(bottom = 4.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = stringResource(R.string.poll_compat_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            pollOptions.forEachIndexed { index, option ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                                ) {
                                    OutlinedTextField(
                                        value = option,
                                        onValueChange = { viewModel.updatePollOption(index, it) },
                                        label = { Text(stringResource(R.string.poll_option, index + 1)) },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (pollOptions.size > 2) {
                                        IconButton(
                                            onClick = { viewModel.removePollOption(index) },
                                            modifier = Modifier.size(36.dp)
                                        ) {
                                            Icon(
                                                Icons.Filled.Close,
                                                contentDescription = "Remove option",
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(top = 4.dp)
                            ) {
                                if (pollOptions.size < 10) {
                                    TextButton(onClick = { viewModel.addPollOption() }) {
                                        Text(stringResource(R.string.poll_add_option))
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                if (!isZapPoll) {
                                    FilterChip(
                                        selected = pollType == Nip88.PollType.MULTIPLECHOICE,
                                        onClick = { viewModel.togglePollType() },
                                        label = {
                                            Text(
                                                if (pollType == Nip88.PollType.SINGLECHOICE) stringResource(R.string.poll_single_choice)
                                                else stringResource(R.string.poll_multiple_choice)
                                            )
                                        }
                                    )
                                }
                            }
                            pollEnds?.let { ends ->
                                pollEndsText(ends)?.let { text ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = text,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(onClick = { viewModel.clearPollEnds() }) {
                                            Icon(
                                                Icons.Filled.Close,
                                                contentDescription = stringResource(R.string.cd_remove_poll_end),
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            // Zap poll settings
                            if (isZapPoll) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(top = 4.dp)
                                ) {
                                    OutlinedTextField(
                                        value = zapPollMinSats?.toString() ?: "",
                                        onValueChange = { viewModel.setZapPollMinSats(it.toLongOrNull()) },
                                        label = { Text("Min sats") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                                    )
                                    OutlinedTextField(
                                        value = zapPollMaxSats?.toString() ?: "",
                                        onValueChange = { viewModel.setZapPollMaxSats(it.toLongOrNull()) },
                                        label = { Text("Max sats") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                                    )
                                }
                            }
                        }
                    }

                    OnlySomeRelaysRow(sendChoices, onSendToEveryone = { viewModel.sendToEveryone() })

                    // NSFW feedback banner
                    AnimatedVisibility(
                        visible = explicit,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.content_marked_nsfw),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }

                    // Schedule info banner
                    AnimatedVisibility(
                        visible = scheduleEnabled && scheduleTimestamp != null,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clickable { showDatePicker = true }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Schedule,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                val formattedTime = scheduleTimestamp?.let {
                                    val fmt = SimpleDateFormat("MMM d, yyyy 'at' h:mm a", Locale.getDefault())
                                    fmt.format(Date(it * 1000))
                                } ?: ""
                                Text(
                                    text = "Scheduled for $formattedTime",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    Icons.Filled.Close,
                                    contentDescription = "Remove schedule",
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable { viewModel.toggleSchedule() }
                                )
                            }
                        }
                    }

                    // Anchor for scroll-to-preview (always in layout so position is always valid)
                    Spacer(modifier = Modifier.onGloballyPositioned { coords ->
                        previewTopOffsetPx = coords.positionInParent().y.toInt()
                    })

                    // Live preview — always rendered (not gated on keyboard state) so the
                    // user can just scroll the composer down to see it while typing, iOS-style.
                    AnimatedVisibility(
                        visible = (content.text.isNotBlank() || uploadedUrls.isNotEmpty() ||
                            (pollEnabled && pollOptions.any { it.isNotBlank() })) && eventRepo != null
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                                    shape = RoundedCornerShape(8.dp)
                                )
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                val userProfile = userPubkey?.let { profileRepo?.get(it) }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                                ) {
                                    ProfilePicture(url = userProfile?.picture, size = 32)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = userProfile?.displayString ?: "You",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        // Take the remaining width so the Preview tag lands flush
                                        // against the box's right edge (iOS parity).
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = MaterialTheme.colorScheme.surfaceVariant
                                    ) {
                                        Text(
                                            text = stringResource(R.string.compose_preview_tag),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                                // Preview renders composeNoteContent — the same
                                // function publish uses — never the bare editor
                                // text, so it previews the note that will go out.
                                RichContent(
                                    content = composeNoteContent(content.text, composerMedia),
                                    emojiMap = resolvedEmojis,
                                    eventRepo = eventRepo
                                )
                                // Poll preview
                                if (pollEnabled) {
                                    val previewOptions = pollOptions.filter { it.isNotBlank() }
                                    if (previewOptions.isNotEmpty()) {
                                        Spacer(Modifier.height(6.dp))
                                        previewOptions.forEachIndexed { index, label ->
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 2.dp)
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                                ) {
                                                    Text(
                                                        text = if (pollType == Nip88.PollType.SINGLECHOICE) "○" else "☐",
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                    Spacer(Modifier.width(8.dp))
                                                    Text(
                                                        text = label,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        color = MaterialTheme.colorScheme.onSurface
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = if (pollType == Nip88.PollType.SINGLECHOICE) "Single choice poll"
                                                   else "Multiple choice poll",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(top = 4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    error?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            // Bottom bar — always visible above keyboard (shared by both modes).
            // A small constant bottom pad lifts Publish clear of the bottom nav's
            // protruding center FAB when the keyboard is down; when it's up, imePadding
            // (above) already lifts the whole column above the keyboard.
            Column(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(top = 12.dp, bottom = if (imeVisible) 0.dp else 28.dp)
            ) {
                    if (countdownSeconds != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Cancel — red circle with X
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(44.dp)
                                .background(Color(0xFFE53935), CircleShape)
                                .clickable { viewModel.cancelPublish() }
                        ) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(R.string.btn_undo),
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        // Progress bar pill — fills left-to-right over the undo window
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                                .clip(CircleShape)
                                .clickable { viewModel.publishNow() }
                        ) {
                            Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)))
                            Box(modifier = Modifier.fillMaxHeight().fillMaxWidth(countdownProgress).background(MaterialTheme.colorScheme.primary))
                            Text(
                                text = stringResource(R.string.compose_post_now, countdownSeconds!!),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.align(Alignment.Center)
                            )
                        }
                    }
                } else {
                    Button(
                        onClick = {
                            // OnlyFood parity: composing from that feed with
                            // no food tag would post a note that never shows
                            // up there — ask first (one tap adds #foodstr).
                            if (viewModel.needsFoodTagConfirm) {
                                showFoodTagConfirm = true
                            } else {
                                viewModel.publish(
                                    relayPool = relayPool,
                                    replyTo = replyTo,
                                    quoteTo = quoteTo,
                                    onSuccess = { onBack() },
                                    outboxRouter = outboxRouter,
                                    signer = signer,
                                    onNotePublished = onNotePublished,
                                    powManager = powManager,
                                    powPrefs = powPrefs,
                                    resolvedEmojis = resolvedEmojis
                                )
                            }
                        },
                        // Publish gating (iOS parity, wisp #567): mirrors publish()'s
                        // validation — gallery posts need an upload (caption optional),
                        // everything else needs text or an attachment slot (the URLs
                        // are appended at publish, so media alone is a publishable note).
                        enabled = !publishing && !isMiningBusy &&
                            (if (galleryMode) uploadedUrls.isNotEmpty()
                             else content.text.isNotBlank() || uploadedUrls.isNotEmpty()),
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text(
                            when {
                                isMiningBusy -> stringResource(R.string.compose_mining)
                                publishing && scheduleEnabled -> stringResource(R.string.compose_scheduling)
                                publishing -> stringResource(R.string.compose_publishing)
                                scheduleEnabled -> stringResource(R.string.compose_schedule_post)
                                else -> stringResource(R.string.compose_publish)
                            }
                        )
                    }
                }
            }
        }

        if (showDatePicker) {
            // Only 5 minutes to 90 days out can be picked (ScheduleTime); the picker
            // opens on the set time, or about an hour ahead — never in the past.
            val zone = remember { ZoneId.systemDefault() }
            val openedAt = remember { System.currentTimeMillis() / 1000 }
            val initialTime = scheduleTimestamp
                ?.takeIf { ScheduleTime.check(it, openedAt) == ScheduleTime.Check.OK }
                ?: ScheduleTime.defaultTime(openedAt)
            val datePickerState = rememberDatePickerState(
                initialSelectedDateMillis = ScheduleTime.utcDayMillisOf(initialTime, zone),
                selectableDates = object : SelectableDates {
                    override fun isSelectableDate(utcTimeMillis: Long): Boolean =
                        ScheduleTime.isSelectableDay(utcTimeMillis, System.currentTimeMillis() / 1000, zone)

                    override fun isSelectableYear(year: Int): Boolean =
                        ScheduleTime.isSelectableYear(year, System.currentTimeMillis() / 1000, zone)
                }
            )
            DatePickerDialog(
                onDismissRequest = {
                    showDatePicker = false
                    if (scheduleTimestamp == null) viewModel.toggleSchedule()
                },
                confirmButton = {
                    TextButton(onClick = {
                        val selectedDate = datePickerState.selectedDateMillis
                        if (selectedDate != null) {
                            pendingDateMillis = selectedDate
                            showDatePicker = false
                            showTimePicker = true
                        }
                    }) { Text("Next") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showDatePicker = false
                        if (scheduleTimestamp == null) viewModel.toggleSchedule()
                    }) { Text("Cancel") }
                }
            ) {
                DatePicker(state = datePickerState)
            }
        }

        if (showTimePicker) {
            val zone = remember { ZoneId.systemDefault() }
            // Opens on the set time, or about an hour ahead — so today plus the
            // untouched default is a valid choice, never "now".
            val initial = remember {
                val now = System.currentTimeMillis() / 1000
                val seconds = scheduleTimestamp
                    ?.takeIf { ScheduleTime.check(it, now) == ScheduleTime.Check.OK }
                    ?: ScheduleTime.defaultTime(now)
                java.time.Instant.ofEpochSecond(seconds).atZone(zone).toLocalTime()
            }
            val timePickerState = rememberTimePickerState(
                initialHour = initial.hour,
                initialMinute = initial.minute
            )
            var pickedTimeError by remember { mutableStateOf<Int?>(null) }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = {
                    showTimePicker = false
                    if (scheduleTimestamp == null) viewModel.toggleSchedule()
                },
                title = { Text("Select time") },
                text = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        TimePicker(state = timePickerState)
                        pickedTimeError?.let { message ->
                            Text(
                                text = stringResource(message),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val datePart = pendingDateMillis ?: return@TextButton
                        val picked = ScheduleTime.combine(datePart, timePickerState.hour, timePickerState.minute, zone)
                        // The clock face cannot grey out minutes, so the bound is
                        // enforced here: an out-of-range time keeps the dialog open.
                        when (ScheduleTime.check(picked, System.currentTimeMillis() / 1000)) {
                            ScheduleTime.Check.TOO_SOON -> {
                                pickedTimeError = R.string.schedule_picker_too_soon
                                return@TextButton
                            }
                            ScheduleTime.Check.TOO_FAR -> {
                                pickedTimeError = R.string.schedule_picker_too_far
                                return@TextButton
                            }
                            ScheduleTime.Check.OK -> Unit
                        }
                        viewModel.setScheduleTimestamp(picked)
                        showTimePicker = false
                        pendingDateMillis = null
                    }) { Text("Confirm") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        showTimePicker = false
                        pendingDateMillis = null
                        if (scheduleTimestamp == null) viewModel.toggleSchedule()
                    }) { Text("Cancel") }
                }
            )
        }

        if (showGifPicker) {
            cooking.zap.app.ui.component.GifPickerSheet(
                onSelect = { gif ->
                    // Already hosted on a Nostr media host: attach by URL, with the
                    // GIF's own title seeded as its alt text. Nothing is uploaded.
                    viewModel.attachGif(gif.url, gif.width, gif.height, gif.title)
                    showGifPicker = false
                },
                onDismiss = { showGifPicker = false }
            )
        }

        if (showMoreSheet) {
            ComposerMoreSheet(
                explicit = explicit,
                onToggleExplicit = { viewModel.toggleExplicit() },
                powEnabled = powEnabled,
                powAvailable = powPrefs != null,
                onTogglePow = { powPrefs?.let { viewModel.togglePow(it) } },
                scheduleEnabled = scheduleEnabled,
                // A private reply cannot be scheduled.
                scheduleAvailable = !privateReply,
                scheduleSummary = scheduleTimestamp?.let {
                    context.getString(
                        R.string.compose_scheduled_for,
                        SimpleDateFormat("MMM d, yyyy 'at' h:mm a", Locale.getDefault()).format(Date(it * 1000))
                    )
                },
                onToggleSchedule = {
                    if (scheduleEnabled) {
                        viewModel.toggleSchedule()
                    } else {
                        viewModel.toggleSchedule()
                        showMoreSheet = false
                        showDatePicker = true
                    }
                },
                privateReplyVisible = replyTo != null && quoteTo == null && !galleryMode && !pollEnabled && !scheduleEnabled,
                privateReplyEnabled = privateReply,
                privateReplyLocked = privateReplyLocked,
                onTogglePrivateReply = { viewModel.togglePrivateReply() },
                saveDraftVisible = content.text.isNotBlank(),
                onSaveDraft = {
                    onSaveDraft()
                    showMoreSheet = false
                },
                onDismiss = { showMoreSheet = false }
            )
        }
    }
}

@Composable
private fun MentionCandidateRow(
    candidate: MentionCandidate,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ProfilePicture(
            url = candidate.profile.picture,
            size = 32,
            showFollowBadge = candidate.isContact
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = candidate.profile.displayString,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
            val subtitle = candidate.profile.name?.let { "@$it" }
                ?: candidate.profile.nip05
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
        if (candidate.isContact) {
            Text(
                text = "Following",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryComposeSection(

    uploadedUrls: List<String>,
    uploadProgress: String?,
    countdownSeconds: Int?,
    savedAltUrls: Set<String>,
    isImageUpload: (String) -> Boolean,
    isVideoUpload: (String) -> Boolean,
    onEditAlt: (String) -> Unit,
    onPickMedia: () -> Unit,
    onRemoveUrl: (String) -> Unit,
    onMoveMedia: (Int, Int) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (uploadedUrls.isEmpty()) {
            // Empty state — prominent upload area
            Surface(
                onClick = onPickMedia,
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (uploadProgress != null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(36.dp),
                                strokeWidth = 3.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                uploadProgress,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                Icons.Outlined.Image,
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                stringResource(R.string.compose_gallery_tap_to_add),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        } else {
            // Image pager with uploaded media
            val pagerState = rememberPagerState(pageCount = { uploadedUrls.size })
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f)
                    .clip(RoundedCornerShape(16.dp))
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize()
                ) { page ->
                    val pageUrl = uploadedUrls[page]
                    // Long-press drag: pull the page past the step threshold
                    // to swap it with its neighbor, which becomes the shown
                    // page (the pager snaps so the dragged image stays under
                    // the finger). Drag left = later, right = earlier.
                    val dragScope = rememberCoroutineScope()
                    var reorderStepDragging by remember { mutableStateOf(false) }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                if (reorderStepDragging) {
                                    scaleX = 1.02f; scaleY = 1.02f
                                }
                            }
                            .pointerInput(uploadedUrls.size) {
                                var accumulated = 0f
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        accumulated = 0f
                                        reorderStepDragging = true
                                    },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        if (uploadedUrls.size < 2) return@detectDragGesturesAfterLongPress
                                        accumulated += amount.x
                                        val step = 120.dp.toPx()
                                        var current = page
                                        while (accumulated <= -step || accumulated >= step) {
                                            val target = if (accumulated < 0) current + 1 else current - 1
                                            if (target !in uploadedUrls.indices) { accumulated = 0f; break }
                                            onMoveMedia(current, target)
                                            dragScope.launch { pagerState.scrollToPage(target) }
                                            accumulated += if (accumulated < 0) step else -step
                                            current = target
                                        }
                                    },
                                    onDragEnd = { reorderStepDragging = false },
                                    onDragCancel = { reorderStepDragging = false }
                                )
                            }
                    ) {
                        RetryingAsyncImage(
                            url = pageUrl,
                            contentDescription = "Uploaded media ${page + 1}",
                            isVideo = isVideoUpload(pageUrl),
                            modifier = Modifier.fillMaxSize()
                        )
                        if (isVideoUpload(pageUrl)) {
                            VideoBadge(modifier = Modifier.align(Alignment.BottomStart))
                        }
                        // Alt chip (top-start) — "+ ALT" undescribed, "✓ ALT" saved
                        if (isImageUpload(pageUrl)) {
                            AltChip(
                                saved = pageUrl in savedAltUrls,
                                onClick = { onEditAlt(pageUrl) },
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(4.dp)
                            )
                        }
                        // Remove button
                        RemoveAttachmentButton(
                            onClick = { onRemoveUrl(pageUrl) },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp)
                        )
                    }
                }
                // Page indicator dots
                if (uploadedUrls.size > 1) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        repeat(uploadedUrls.size) { index ->
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 3.dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (index == pagerState.currentPage)
                                            Color.White
                                        else
                                            Color.White.copy(alpha = 0.4f)
                                    )
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            // Add more / uploading indicator
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onPickMedia,
                    enabled = uploadProgress == null && countdownSeconds == null,
                    modifier = Modifier.height(36.dp)
                ) {
                    Icon(Icons.Outlined.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add more", style = MaterialTheme.typography.labelMedium)
                }
                // The count label never swaps out for the progress label — a
                // label swap resizes the row and everything sized to it.
                Text(
                    "${uploadedUrls.size} ${if (uploadedUrls.size == 1) "item" else "items"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AnimatedVisibility(visible = uploadProgress != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            uploadProgress.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/**
 * The composer's per-image alt chip (alt-text handoff §3): "+ ALT" on an
 * undescribed image, "✓ ALT" (accent) once a description is saved. Tapping
 * opens the editor; saving nothing (clear) removes the imeta on publish.
 */
@Composable
private fun AltChip(
    saved: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // The saved chip opens an existing description — announce the action the
    // tap actually performs, not the one it performed the first time.
    val cdText = stringResource(if (saved) R.string.cd_edit_alt_text else R.string.cd_add_alt_text)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (saved) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.6f))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp)
            .semantics { contentDescription = cdText }
    ) {
        Text(
            text = if (saved) stringResource(R.string.alt_chip_saved) else stringResource(R.string.alt_chip_add),
            style = MaterialTheme.typography.labelSmall,
            color = if (saved) MaterialTheme.colorScheme.onPrimary else Color.White
        )
    }
}

/**
 * The remove X on an attachment cell: a plain scrimmed circle sized to its
 * content. Material's IconButton enforces a 48dp minimum touch target that
 * rendered as an outsized dark circle floating the glyph away from the
 * corner — this stays a compact 22dp.
 */
@Composable
private fun RemoveAttachmentButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.6f))
            .clickable(onClick = onClick)
    ) {
        Icon(
            Icons.Filled.Close,
            contentDescription = stringResource(R.string.cd_remove_attachment),
            tint = Color.White,
            modifier = Modifier.size(12.dp)
        )
    }
}

/**
 * Corner badge marking a video slot (iOS parity: a small scrimmed glyph in
 * the corner rather than a glyph floating mid-image, where it drowns on a
 * busy frame). Bottom-start — the ALT chip owns top-start, remove owns
 * top-end.
 */
@Composable
private fun VideoBadge(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .padding(4.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.6f))
            .padding(horizontal = 5.dp, vertical = 3.dp)
    ) {
        Icon(
            imageVector = Icons.Outlined.Videocam,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(13.dp)
        )
    }
}

/**
 * Reorderable attachment thumbnails for the inline (non-gallery) composer.
 * ONE row, sliding horizontally when attachments overflow the viewport —
 * a second row broke the row-matched drag math, and a strip reads better
 * than a grid in a composer anyway. Reordering is long-press drag: pick a
 * thumbnail up, it lifts and follows the finger, and crossing a neighbor's
 * midline splices it there. Scroll (a plain swipe) brings off-screen
 * attachments into view; a long-press claims the gesture, so the row
 * doesn't scroll mid-drag. The same onMove splice the gallery pager uses;
 * alt and upload metadata key by URL, so they follow the moved image.
 */
@Composable
private fun AttachmentThumbStrip(
    urls: List<String>,
    isVideoUpload: (String) -> Boolean,
    savedAltUrls: Set<String>,
    onEditAlt: (String) -> Unit,
    onRemove: (String) -> Unit,
    onMove: (Int, Int) -> Unit
) {
    var draggingIndex by remember { mutableStateOf<Int?>(null) }
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var containerOrigin by remember { mutableStateOf(Offset.Zero) }
    val itemOrigins = remember { mutableStateMapOf<Int, Offset>() }
    val currentOnMove by rememberUpdatedState(onMove)
    val thumbSide = 84.dp

    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(vertical = 4.dp)
            .onGloballyPositioned { containerOrigin = it.positionInRoot() }
    ) {
        urls.forEachIndexed { index, url ->
            val isDragging = draggingIndex == index
            Box(
                modifier = Modifier
                    .zIndex(if (isDragging) 1f else 0f)
                    .graphicsLayer {
                        if (isDragging) {
                            // Horizontal only: vertical drag stays with the
                            // composer's scroll; a row swap is the whole move.
                            translationX = dragOffsetX
                            scaleX = 1.06f
                            scaleY = 1.06f
                        }
                    }
                    .onGloballyPositioned { coords ->
                        itemOrigins[index] = coords.positionInRoot() - containerOrigin
                    }
                    .pointerInput(Unit) {
                        // All swap math runs against a SNAPSHOT taken at drag
                        // start. Reading live positions mid-drag raced the
                        // recomposition (layout lags the splice by a frame),
                        // and the one-frame-stale reads made every swap jump.
                        // Slots are equal-size, so snapshot pitches are exact.
                        var from = -1
                        var offsetX = 0f
                        var snapshot: Map<Int, Offset> = emptyMap()
                        var rowSlots: List<Int> = emptyList()
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                val origin = itemOrigins[index] ?: return@detectDragGesturesAfterLongPress
                                from = index
                                offsetX = 0f
                                draggingIndex = index
                                snapshot = itemOrigins.toMap()
                                rowSlots = snapshot.entries
                                    .filter { abs(it.value.y - origin.y) < thumbSide.toPx() / 2f }
                                    .sortedBy { it.value.x }
                                    .map { it.key }
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                if (from < 0) return@detectDragGesturesAfterLongPress
                                // Horizontal only — vertical movement is
                                // ignored, both visually and for hit-testing.
                                offsetX += amount.x
                                dragOffsetX = offsetX
                                val half = thumbSide.toPx() / 2f
                                var guard = rowSlots.size
                                while (guard-- > 0) {
                                    val pos = rowSlots.indexOf(from)
                                    val next = rowSlots.getOrNull(pos + 1)
                                    val prev = rowSlots.getOrNull(pos - 1)
                                    val fromX = snapshot[from]?.x ?: break
                                    val centerX = fromX + offsetX + half
                                    val swapped = when {
                                        // Swap at the midpoint between cell centers.
                                        next != null && centerX >
                                            (fromX + snapshot.getValue(next).x) / 2f + half -> {
                                            currentOnMove(from, next)
                                            offsetX -= snapshot.getValue(next).x - fromX
                                            from = next
                                            true
                                        }
                                        prev != null && centerX <
                                            (fromX + snapshot.getValue(prev).x) / 2f + half -> {
                                            currentOnMove(from, prev)
                                            offsetX -= snapshot.getValue(prev).x - fromX
                                            from = prev
                                            true
                                        }
                                        else -> false
                                    }
                                    if (!swapped) break
                                    draggingIndex = from
                                }
                            },
                            onDragEnd = {
                                from = -1
                                draggingIndex = null
                                dragOffsetX = 0f
                            },
                            onDragCancel = {
                                from = -1
                                draggingIndex = null
                                dragOffsetX = 0f
                            }
                        )
                    }
            ) {
                RetryingAsyncImage(
                    url = url,
                    contentDescription = null,
                    isVideo = isVideoUpload(url),
                    modifier = Modifier
                        .size(thumbSide)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                )
                if (isVideoUpload(url)) {
                    VideoBadge(modifier = Modifier.align(Alignment.BottomStart))
                } else {
                    // Every non-video slot gets the chip — images for sure,
                    // and unknown-mime slots too: a pasted link whose metadata
                    // fetch is in flight or failed is probably an image, and
                    // alt doesn't depend on knowing the mime (publish emits
                    // it either way). Same overlay treatment as the gallery
                    // pager's cell: chip 8dp off the corner.
                    AltChip(
                        saved = url in savedAltUrls,
                        onClick = { onEditAlt(url) },
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(4.dp)
                    )
                }
                // Remove — a plain scrimmed box: an IconButton here renders
                // its 48dp minimum touch target as a dark circle twice the
                // intended size, pushing the X well inside the corner.
                RemoveAttachmentButton(
                    onClick = { onRemove(url) },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                )
            }
        }
    }
}

/**
 * One collapsed line accounting for attachments that are no longer visible in
 * the editor text — "N attachments, added to the end of your post" — expanding
 * to one read-only row per URL. Read-only on purpose: the order it shows is
 * the thumbnails' order, and reordering belongs to the thumbnails.
 */
@Composable
private fun AttachmentSummaryDrawer(urls: List<String>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.AttachFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = pluralStringResource(R.plurals.compose_attachments_summary, urls.size, urls.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
                ) {
                    urls.forEachIndexed { index, url ->
                        Text(
                            text = "${index + 1}.  $url",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * The OnlyFood composer's tag pills (iOS parity, wisp #83/#92/#98): a hint
 * line with the structural tag count, then one scrollable row of chips —
 * selected food tags pinned first (so a tag from the picker or the keyboard
 * is never hidden), then the fixed suggested set, then a trailing "+" that
 * opens the full food-tag picker. Selected chips read filled; at the cap
 * the unselected chips disable.
 */
@Composable
private fun FoodTagSuggestionRow(
    hashtags: List<String>,
    count: Int,
    atCap: Boolean,
    overCap: Boolean,
    isSelected: (String) -> Boolean,
    onToggle: (String) -> Unit,
    onOpenPicker: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = stringResource(R.string.tag_row_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = stringResource(R.string.tag_count_label, count, OnlyFoodCompose.MAX_TAGS),
                style = MaterialTheme.typography.labelSmall,
                color = if (overCap) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .horizontalScroll(rememberScrollState())
        ) {
            OnlyFoodCompose.rowOrder(hashtags).forEach { tag ->
                val selected = isSelected(tag)
                FilterChip(
                    selected = selected,
                    onClick = { onToggle(tag) },
                    enabled = selected || !atCap,
                    label = { Text("#$tag") }
                )
            }
            // The trailing "+": outlined like an unselected chip, so it reads
            // as one more thing to tap.
            FilterChip(
                selected = false,
                onClick = onOpenPicker,
                label = { Text(stringResource(R.string.tag_picker_more)) }
            )
        }
    }
}

/** A draft that web limited to the Pantry or to some relays says so, since there's no control for it here. */
@Composable
private fun OnlySomeRelaysRow(choices: SendChoices, onSendToEveryone: () -> Unit) {
    if (!choices.isNarrowed) return
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            text = if (choices.audience == SendChoices.Audience.PANTRY) {
                stringResource(R.string.compose_only_pantry)
            } else {
                stringResource(R.string.compose_only_relays, choices.relays.joinToString { it.substringAfter("://").trimEnd('/') })
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        TextButton(onClick = onSendToEveryone) { Text(stringResource(R.string.compose_send_to_everyone)) }
    }
}

/** Null for a poll that stays open. */
@Composable
private fun pollEndsText(ends: PollEnds): String? {
    val length = ends.length
    if (length != null) {
        val days = (length / 86_400).toInt()
        val hours = ((length + 3_599) / 3_600).toInt()
        val spelled = if (length % 86_400 == 0L) pluralStringResource(R.plurals.poll_length_days, days, days)
        else pluralStringResource(R.plurals.poll_length_hours, hours, hours)
        return stringResource(R.string.poll_closes_after, spelled)
    }
    val at = ends.closesAt(0) ?: return null
    return stringResource(R.string.poll_closes_at, SimpleDateFormat("MMM d, yyyy 'at' h:mm a", Locale.getDefault()).format(Date(at * 1000)))
}
