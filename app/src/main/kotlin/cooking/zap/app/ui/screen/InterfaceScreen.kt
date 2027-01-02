package cooking.zap.app.ui.screen

import android.app.Activity
import android.app.Application
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import android.media.MediaPlayer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import android.content.Intent
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import cooking.zap.app.R
import cooking.zap.app.repo.DiagnosticLogger
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.LocaleRepository
import cooking.zap.app.repo.NotificationSoundPreferences
import cooking.zap.app.ui.component.BottomTab
import cooking.zap.app.ui.theme.ThemePreset
import cooking.zap.app.ui.theme.Themes
import cooking.zap.app.ui.theme.wispSwitchColors
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.TextButton

/**
 * Previews bundled raw sounds for the settings picker. Reuses a single
 * MediaPlayer — the previous one is released before each play — so repeated
 * taps don't leak players (which was causing inconsistent / silent playback).
 */
private class SoundPreviewPlayer(private val context: android.content.Context) {
    private var player: MediaPlayer? = null

    fun play(rawName: String) {
        release()
        val resId = context.resources.getIdentifier(rawName, "raw", context.packageName)
        if (resId == 0) return
        try {
            player = MediaPlayer.create(context, resId)?.also { mp ->
                mp.setOnCompletionListener {
                    it.release()
                    if (player === it) player = null
                }
                mp.start()
            }
        } catch (_: Exception) {
            release()
        }
    }

    fun release() {
        try { player?.release() } catch (_: Exception) {}
        player = null
    }
}

/**
 * A single notification-sound picker: a labeled dropdown of the selectable
 * tones plus a ▶ button to replay the current selection. Disabled preview when
 * "None (silent)" is chosen. Selecting an option previews it and persists via
 * [onSelect]; the ▶ button re-plays the current [selected] via [onPreview].
 */
@Composable
private fun NotificationSoundPickerRow(
    label: String,
    selected: String,
    onSelect: (String) -> Unit,
    onPreview: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Text(
        label,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(4.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(modifier = Modifier.weight(1f)) {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(NotificationSoundPreferences.labelFor(selected))
                    Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
                }
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false }
            ) {
                NotificationSoundPreferences.SOUNDS.forEach { sound ->
                    DropdownMenuItem(
                        text = { Text(sound.label) },
                        onClick = {
                            onSelect(sound.rawName)
                            expanded = false
                        }
                    )
                }
            }
        }
        val canPreview = selected != NotificationSoundPreferences.NONE
        IconButton(onClick = onPreview, enabled = canPreview) {
            Icon(
                Icons.Filled.PlayArrow,
                contentDescription = "Preview sound",
                tint = if (canPreview) MaterialTheme.colorScheme.primary
                       else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun InterfaceScreen(
    application: Application,
    interfacePrefs: InterfacePreferences,
    onBack: () -> Unit,
    onChanged: () -> Unit
) {
    var isLargeText by remember { mutableStateOf(interfacePrefs.isLargeText()) }
    var newNotesHidden by remember { mutableStateOf(interfacePrefs.isNewNotesButtonHidden()) }
    var clientTagEnabled by remember { mutableStateOf(interfacePrefs.isClientTagEnabled()) }
    var autoLoadMedia by remember { mutableStateOf(interfacePrefs.isAutoLoadMedia()) }
    var videoAutoPlay by remember { mutableStateOf(interfacePrefs.isVideoAutoPlay()) }
    var mediaLayout by remember { mutableStateOf(interfacePrefs.getMediaLayoutStyle()) }
    var liveStreamsHidden by remember { mutableStateOf(interfacePrefs.isLiveStreamsHidden()) }
    var notifFeedStyle by remember { mutableStateOf(interfacePrefs.getNotificationFeedStyle()) }
    var autoTranslate by remember { mutableStateOf(interfacePrefs.isAutoTranslate()) }
    var appearance by remember { mutableStateOf(interfacePrefs.getAppearanceMode()) }
    var autoHideFeedBars by remember { mutableStateOf(interfacePrefs.isAutoHideFeedBars()) }
    var startupTab by remember { mutableStateOf(interfacePrefs.getStartupTab()) }
    var selectedLanguage by remember { mutableStateOf(interfacePrefs.getLanguage()) }
    var languagesExpanded by remember { mutableStateOf(false) }

    Scaffold(
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_interface)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cd_back))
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
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            // Language section
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { languagesExpanded = !languagesExpanded }
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.settings_language),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = LocaleRepository.getLanguageDisplayName(selectedLanguage),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = if (languagesExpanded) "▲" else "▼",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (languagesExpanded) {
                Spacer(Modifier.height(8.dp))
                LocaleRepository.supportedLanguages.forEach { language ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedLanguage = language.code
                                interfacePrefs.setLanguage(language.code)
                                LocaleRepository.applyLanguage(application, language.code)
                                languagesExpanded = false
                                (application as? android.app.Activity)?.let { activity ->
                                    activity.finish()
                                    activity.startActivity(activity.intent)
                                }
                            }
                            .padding(vertical = 12.dp, horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = language.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (selectedLanguage == language.code) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f)
                        )
                        if (selectedLanguage == language.code) {
                            Text(
                                text = "✓",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))

            // Text Size section
            Text(
                text = stringResource(R.string.settings_text_size),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_large_text), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_increase_text_size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = isLargeText,
                    onCheckedChange = {
                        isLargeText = it
                        interfacePrefs.setLargeText(it)
                        onChanged()
                    },
                    colors = wispSwitchColors()
                )
            }

            Spacer(Modifier.height(24.dp))

            // Appearance section — the only color choice the app offers.
            // Replaces the sixteen-scheme picker and the custom accent HSV
            // wheel: one brand palette, light or dark, or follow the system.
            Text(
                text = stringResource(R.string.settings_appearance),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(12.dp))
            AppearanceSelector(
                selected = appearance,
                onSelect = { mode ->
                    appearance = mode
                    interfacePrefs.setAppearanceMode(mode)
                    onChanged()
                }
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_auto_hide_feed_bars), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_auto_hide_feed_bars_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = autoHideFeedBars,
                    onCheckedChange = {
                        autoHideFeedBars = it
                        interfacePrefs.setAutoHideFeedBars(it)
                        onChanged()
                    },
                    colors = wispSwitchColors(),
                    modifier = Modifier.testTag("settings-auto-hide-feed-bars")
                )
            }

            Spacer(Modifier.height(24.dp))

            // Startup section — which tab the app opens on. Same treatment as
            // the Appearance buttons: the bar's own glyphs, in the bar's order
            // (Feed · Recipes), the selected one filled on the accent.
            Text(
                text = stringResource(R.string.settings_startup),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(12.dp))
            StartupTabSelector(
                selected = startupTab,
                onSelect = { tab ->
                    startupTab = tab
                    interfacePrefs.setStartupTab(tab)
                    onChanged()
                }
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.settings_startup_caption),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(24.dp))

            // New Notes Button section
            Text(
                text = stringResource(R.string.settings_new_notes_button),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_hide_new_notes_button), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_hide_new_notes_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = newNotesHidden,
                    onCheckedChange = {
                        newNotesHidden = it
                        interfacePrefs.setNewNotesButtonHidden(it)
                        onChanged()
                    },
                    colors = wispSwitchColors()
                )
            }

            Spacer(Modifier.height(24.dp))

            // Notification Sounds section — separate tones for replies vs. other
            // activity (zaps use a dedicated sound). Tap a row or its ▶ to preview.
            Text(
                text = "Notification Sounds",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            val soundCtx = LocalContext.current
            val soundPrefs = remember { NotificationSoundPreferences.get(soundCtx) }
            val soundPreview = remember { SoundPreviewPlayer(soundCtx) }
            DisposableEffect(Unit) { onDispose { soundPreview.release() } }
            val soundsEnabled by soundPrefs.soundsEnabled.collectAsState()
            val replySound by soundPrefs.replySound.collectAsState()
            val activitySound by soundPrefs.activitySound.collectAsState()

            Spacer(Modifier.height(12.dp))
            // Master switch — silences all notification sounds (in-app + pushed).
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Play notification sounds", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Turn off to silence every notification sound.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = soundsEnabled,
                    onCheckedChange = { soundPrefs.setSoundsEnabled(it) },
                    colors = wispSwitchColors()
                )
            }

            Spacer(Modifier.height(16.dp))
            NotificationSoundPickerRow(
                label = "Replies",
                selected = replySound,
                onSelect = { soundPrefs.setReplySound(it); soundPreview.play(it) },
                onPreview = { soundPreview.play(replySound) }
            )
            Spacer(Modifier.height(12.dp))
            NotificationSoundPickerRow(
                label = "Reactions, mentions & reposts",
                selected = activitySound,
                onSelect = { soundPrefs.setActivitySound(it); soundPreview.play(it) },
                onPreview = { soundPreview.play(activitySound) }
            )

            Spacer(Modifier.height(24.dp))

            // Media section
            Text(
                text = stringResource(R.string.settings_media),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_auto_load_media), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_auto_load_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = autoLoadMedia,
                    onCheckedChange = {
                        autoLoadMedia = it
                        interfacePrefs.setAutoLoadMedia(it)
                        onChanged()
                    },
                    colors = wispSwitchColors()
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_video_autoplay), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_video_autoplay_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = videoAutoPlay,
                    onCheckedChange = {
                        videoAutoPlay = it
                        interfacePrefs.setVideoAutoPlay(it)
                        onChanged()
                    },
                    colors = wispSwitchColors()
                )
            }
            Spacer(Modifier.height(12.dp))
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_media_layout), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.settings_media_layout_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                val mediaLayoutOptions = listOf(
                    InterfacePreferences.MediaLayoutStyle.GALLERY to R.string.settings_media_layout_gallery,
                    InterfacePreferences.MediaLayoutStyle.STACK to R.string.settings_media_layout_stack
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    mediaLayoutOptions.forEachIndexed { index, (style, labelRes) ->
                        SegmentedButton(
                            selected = mediaLayout == style,
                            onClick = {
                                mediaLayout = style
                                interfacePrefs.setMediaLayoutStyle(style)
                                onChanged()
                            },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = mediaLayoutOptions.size
                            )
                        ) {
                            Text(stringResource(labelRes))
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_hide_live_streams), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_hide_live_streams_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = liveStreamsHidden,
                    onCheckedChange = {
                        liveStreamsHidden = it
                        interfacePrefs.setLiveStreamsHidden(it)
                        onChanged()
                    },
                    colors = wispSwitchColors()
                )
            }

            Spacer(Modifier.height(24.dp))

            // Notifications section
            Text(
                text = stringResource(R.string.settings_notifications),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(8.dp))
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_notif_list_style), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.settings_notif_list_style_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                val notifStyleOptions = listOf(
                    InterfacePreferences.NotificationFeedStyle.EXPANDED to R.string.settings_notif_list_style_expanded,
                    InterfacePreferences.NotificationFeedStyle.COMPACT to R.string.settings_notif_list_style_compact
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    notifStyleOptions.forEachIndexed { index, (style, labelRes) ->
                        SegmentedButton(
                            selected = notifFeedStyle == style,
                            onClick = {
                                notifFeedStyle = style
                                interfacePrefs.setNotificationFeedStyle(style)
                                onChanged()
                            },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = notifStyleOptions.size
                            )
                        ) {
                            Text(stringResource(labelRes))
                        }
                    }
                }
            }

            // Translation section — hidden until translation is reliably enabled.
            if (cooking.zap.app.FeatureFlags.TRANSLATION_ENABLED) {
                Spacer(Modifier.height(24.dp))

                Text(
                    text = stringResource(R.string.settings_translation),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_auto_translate), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.settings_auto_translate_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoTranslate,
                        onCheckedChange = {
                            autoTranslate = it
                            interfacePrefs.setAutoTranslate(it)
                            onChanged()
                        },
                        colors = wispSwitchColors()
                    )
                }
            }

            Spacer(Modifier.height(24.dp))

            // Posting section
            Text(
                text = stringResource(R.string.settings_posting),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            var undoTimerEnabled by remember { mutableStateOf(interfacePrefs.isPostUndoTimerEnabled()) }
            var undoTimerSeconds by remember { mutableIntStateOf(interfacePrefs.getPostUndoTimerSeconds()) }
            var undoTimerForReplies by remember { mutableStateOf(interfacePrefs.isPostUndoTimerForReplies()) }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_undo_countdown), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_undo_countdown_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = undoTimerEnabled,
                    onCheckedChange = {
                        undoTimerEnabled = it
                        interfacePrefs.setPostUndoTimerEnabled(it)
                    }
                )
            }

            if (undoTimerEnabled) {
                Spacer(Modifier.height(8.dp))
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    InterfacePreferences.postUndoTimerOptions.forEachIndexed { index, secs ->
                        SegmentedButton(
                            selected = undoTimerSeconds == secs,
                            onClick = {
                                undoTimerSeconds = secs
                                interfacePrefs.setPostUndoTimerSeconds(secs)
                            },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = InterfacePreferences.postUndoTimerOptions.size
                            )
                        ) {
                            Text("${secs}s")
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_undo_include_replies), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.settings_undo_include_replies_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Switch(
                            checked = undoTimerForReplies,
                            onCheckedChange = {
                                undoTimerForReplies = it
                                interfacePrefs.setPostUndoTimerForReplies(it)
                            }
                        )
                    }
                }
            }

            var smartQuotes by remember { mutableStateOf(interfacePrefs.isSmartQuotesEnabled()) }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_smart_quotes), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_smart_quotes_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = smartQuotes,
                    onCheckedChange = {
                        smartQuotes = it
                        interfacePrefs.setSmartQuotesEnabled(it)
                    },
                    colors = wispSwitchColors()
                )
            }

            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_tag_notes), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.settings_tag_notes_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = clientTagEnabled,
                    onCheckedChange = {
                        clientTagEnabled = it
                        interfacePrefs.setClientTagEnabled(it)
                    },
                    colors = wispSwitchColors()
                )
            }

            Spacer(Modifier.height(32.dp))

            // Version — long-press 5 times to reveal diagnostic mode
            val context = LocalContext.current
            val versionName = remember {
                try {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
                } catch (_: Exception) { "?" }
            }
            var tapCount by remember { mutableIntStateOf(0) }
            var diagnosticRevealed by remember { mutableStateOf(DiagnosticLogger.isEnabled) }
            var diagnosticEnabled by remember { mutableStateOf(DiagnosticLogger.isEnabled) }

            Text(
                text = "Zap Cooking v$versionName",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        tapCount++
                        if (tapCount >= 5) diagnosticRevealed = true
                    }
                    .padding(vertical = 8.dp)
            )

            if (diagnosticRevealed) {
                Spacer(Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.diagnostics_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.diagnostic_mode), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.diagnostic_mode_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = diagnosticEnabled,
                        onCheckedChange = {
                            diagnosticEnabled = it
                            DiagnosticLogger.setEnabled(context, it)
                        },
                        colors = wispSwitchColors()
                    )
                }

                if (diagnosticEnabled) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.share_logs),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable {
                                    val logFile = DiagnosticLogger.getLogFile(context)
                                    if (logFile.exists()) {
                                        val uri = FileProvider.getUriForFile(
                                            context,
                                            "${context.packageName}.fileprovider",
                                            logFile
                                        )
                                        val intent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(intent, context.getString(R.string.share_diagnostic_logs)))
                                    }
                                }
                                .padding(vertical = 8.dp)
                        )
                        Text(
                            text = stringResource(R.string.clear_logs),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .clickable { DiagnosticLogger.clear(context) }
                                .padding(vertical = 8.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * System / Light / Dark, as one segmented control.
 *
 * A segmented row rather than a dropdown or three radio rows: the options are
 * mutually exclusive, few, and short, and showing all three at once makes the
 * current one readable at a glance without opening anything.
 */
@Composable
private fun AppearanceSelector(
    selected: InterfacePreferences.AppearanceMode,
    onSelect: (InterfacePreferences.AppearanceMode) -> Unit
) {
    val options = listOf(
        InterfacePreferences.AppearanceMode.SYSTEM to R.string.settings_appearance_system,
        InterfacePreferences.AppearanceMode.LIGHT to R.string.settings_appearance_light,
        InterfacePreferences.AppearanceMode.DARK to R.string.settings_appearance_dark
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        options.forEach { (mode, labelRes) ->
            val isSelected = mode == selected
            val label = stringResource(labelRes)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        }
                    )
                    // `selectable` with a role gives TalkBack the
                    // "selected"/"not selected" state a plain clickable drops.
                    .selectable(
                        selected = isSelected,
                        role = Role.RadioButton,
                        onClick = { onSelect(mode) }
                    )
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * The Startup choice: the bottom bar's own glyphs and labels, in the bar's
 * order (Feed · Recipes), so the choice reads as "the tab I know" at a
 * glance. The selected one gets the bar's filled glyph on the accent
 * background, the same treatment as the Appearance buttons below it.
 */
@Composable
private fun StartupTabSelector(
    selected: InterfacePreferences.StartupTab,
    onSelect: (InterfacePreferences.StartupTab) -> Unit
) {
    // The bar's tab entries, so the glyph pair and label stay the bar's own
    val options = listOf(
        InterfacePreferences.StartupTab.FEED to BottomTab.FEED,
        InterfacePreferences.StartupTab.RECIPES to BottomTab.RECIPES
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        options.forEach { (tab, barTab) ->
            val isSelected = tab == selected
            val label = stringResource(barTab.labelResId)
            val glyph = painterResource(
                if (isSelected) barTab.selectedIconRes ?: barTab.unselectedIconRes ?: 0
                else barTab.unselectedIconRes ?: barTab.selectedIconRes ?: 0
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant
                    )
                    // `selectable` with a role gives TalkBack the
                    // "selected"/"not selected" state a plain clickable drops.
                    .selectable(
                        selected = isSelected,
                        role = Role.RadioButton,
                        onClick = { onSelect(tab) }
                    )
                    .padding(vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    painter = glyph,
                    contentDescription = null,
                    tint = if (isSelected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isSelected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
            }
        }
    }
}
