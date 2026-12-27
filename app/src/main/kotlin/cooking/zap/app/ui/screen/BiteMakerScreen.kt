package cooking.zap.app.ui.screen

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.TextureView
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Restaurant
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import cooking.zap.app.R
import cooking.zap.app.bites.BiteCamera
import cooking.zap.app.bites.BiteDraft
import cooking.zap.app.bites.BiteMaker
import cooking.zap.app.bites.BiteMedia
import cooking.zap.app.bites.BitePress
import cooking.zap.app.bites.BiteShots
import cooking.zap.app.bites.BiteUpload
import cooking.zap.app.relay.HttpClientFactory
import cooking.zap.app.ui.component.AudioPlayerController
import cooking.zap.app.ui.component.BiteButton
import cooking.zap.app.ui.component.PipController
import cooking.zap.app.ui.component.findHostActivity
import cooking.zap.app.viewmodel.BiteMakerViewModel
import kotlinx.coroutines.delay

private val Dim = Color.Black.copy(alpha = 0.75f)

/** What lies partly on the video and partly on the black around it has to show on both. */
private val Solid = Color(0xFF2B2930)
private val Red = Color(0xFFFF3B30)

/** More would push the picture off a small phone. A screen reader reads the names in any case. */
private const val LARGEST_TEXT = 1.5f

/**
 * Record a Bite or choose a video, and watch it before it's posted. Only this opens the camera and
 * the microphone, and both are off once it's gone.
 */
@Composable
fun BiteMakerScreen(
    viewModel: BiteMakerViewModel,
    maker: BiteMaker,
    onPost: () -> Unit,
    pickRecipe: @Composable (onPick: (BiteDraft.Recipe) -> Unit, onDismiss: () -> Unit) -> Unit,
) {
    var isLeaving by rememberSaveable { mutableStateOf(false) }
    var isStuck by rememberSaveable { mutableStateOf(false) }
    /** For the camera and the microphone: once, when this opens. After that it's up to Settings. */
    var isAsked by rememberSaveable { mutableStateOf(false) }

    fun leave() = viewModel.run {
        endShot()
        if (hasSomething) isLeaving = true else viewModel.close()
    }

    fun back() {
        when (maker.screen) {
            BiteMaker.Screen.PREVIEW -> maker.back()
            BiteMaker.Screen.CAMERA -> leave()
            else -> viewModel.close()
        }
    }

    KeepUpright()
    Dialog(
        onDismissRequest = ::back,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false),
    ) {
        FillTheScreen()
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                when (maker.screen) {
                    BiteMaker.Screen.OPENING -> {
                        val loading = stringResource(R.string.bites_loading)
                        CircularProgressIndicator(
                            color = Color.White,
                            modifier = Modifier.align(Alignment.Center).semantics { contentDescription = loading },
                        )
                    }
                    BiteMaker.Screen.UNREAD -> Notice(stringResource(R.string.bites_unread)) {
                        Button(onClick = { viewModel.run { open() } }) { Text(stringResource(R.string.bites_try_again)) }
                        if (maker.canDiscardUnread) {
                            TextButton(onClick = { isStuck = !maker.discardUnread() }) {
                                Text(stringResource(R.string.bites_discard), color = Red)
                            }
                        }
                        TextButton(onClick = viewModel::close) { Text(stringResource(R.string.btn_close), color = Color.White) }
                    }
                    BiteMaker.Screen.CAMERA -> maker.camera?.let { CameraPage(viewModel, maker, it, isAsked, onAsked = { isAsked = true }, onClose = ::leave) }
                    BiteMaker.Screen.PREVIEW -> PreviewPage(viewModel, maker, onPost, pickRecipe)
                }
            }
        }
        if (isLeaving) {
            AlertDialog(
                onDismissRequest = { isLeaving = false },
                title = { Text(stringResource(R.string.bites_keep_title)) },
                confirmButton = {
                    TextButton(onClick = {
                        isLeaving = false
                        viewModel.close()
                    }) { Text(stringResource(R.string.bites_save_draft)) }
                },
                dismissButton = {
                    TextButton(onClick = {
                        isLeaving = false
                        viewModel.run { if (discard()) viewModel.close() else isStuck = true }
                    }) { Text(stringResource(R.string.bites_discard), color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { isLeaving = false }) { Text(stringResource(R.string.btn_cancel)) }
                },
            )
        }
        if (isStuck) {
            AlertDialog(
                onDismissRequest = { isStuck = false },
                text = { Text(stringResource(R.string.bites_not_discarded)) },
                confirmButton = { TextButton(onClick = { isStuck = false }) { Text(stringResource(R.string.btn_ok)) } },
            )
        }
    }
}

/** The film is upright only, so turning the phone may not turn the picture. */
@Composable
private fun KeepUpright() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val activity = context.findHostActivity() ?: return@DisposableEffect onDispose {}
        val before = activity.requestedOrientation
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { activity.requestedOrientation = before }
    }
}

/** Also behind the clock and the buttons of the phone, which have to be white on black. */
@Composable
private fun FillTheScreen() {
    val view = LocalView.current
    DisposableEffect(view) {
        ((view as? DialogWindowProvider) ?: (view.parent as? DialogWindowProvider))?.window?.let { window ->
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // Without this the window keeps clear of the bars by itself but still has the height of the
            // whole screen, and the buttons at the bottom end up below the edge.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.attributes = window.attributes.apply {
                    fitInsetsTypes = 0
                    // A camera hole or notch isn't one of the bars.
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            } else {
                window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            }
            // The page makes room for the keyboard itself. Otherwise the window moves up as well.
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            window.setWindowAnimations(0)
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
        onDispose {}
    }
}

@Composable
private fun KeepScreenOnWhile(wanted: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, wanted) {
        view.keepScreenOn = wanted
        onDispose { view.keepScreenOn = false }
    }
}

@Composable
private fun Notice(text: String, buttons: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 420.dp),
        ) {
            Text(text, textAlign = TextAlign.Center)
            buttons()
        }
    }
}

@Composable
private fun problemText(problem: BiteUpload.Problem): String = stringResource(biteProblem(problem))

/** The words for a video that can't be used. */
internal fun biteProblem(problem: BiteUpload.Problem): Int = when (problem) {
    BiteUpload.Problem.NOT_TAKEN -> R.string.bites_problem_not_taken
    BiteUpload.Problem.MISSING -> R.string.bites_problem_missing
    BiteUpload.Problem.UNOPENED -> R.string.bites_problem_unopened
    BiteUpload.Problem.TYPE -> R.string.bites_problem_type
    BiteUpload.Problem.SIZE -> R.string.bites_problem_size
    BiteUpload.Problem.LENGTH -> R.string.bites_problem_length
    BiteUpload.Problem.UNREADABLE -> R.string.bites_problem_unreadable
    BiteUpload.Problem.LOCATION -> R.string.upload_video_not_clean
}

// The camera

private fun isAllowed(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

@Composable
private fun CameraPage(
    viewModel: BiteMakerViewModel,
    maker: BiteMaker,
    camera: BiteCamera,
    isAsked: Boolean,
    onAsked: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val inFront = lifecycle.isAtLeast(Lifecycle.State.RESUMED)

    fun start() {
        val mayLook = isAllowed(context, Manifest.permission.CAMERA)
        val mayListen = isAllowed(context, Manifest.permission.RECORD_AUDIO)
        viewModel.run { camera.start(mayLook, mayListen) }
    }

    /** The phone's own question is up. */
    var isAsking by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        isAsking = false
    }
    // Also back from Settings, or from another app that had the camera.
    LaunchedEffect(inFront, isAsking) {
        if (!inFront || isAsking) return@LaunchedEffect
        maker.lookForRoom()
        // Not over the camera's sound.
        if (AudioPlayerController.state.value?.isPlaying == true) AudioPlayerController.togglePlayPause()
        PipController.pipState.value?.player?.pause()
        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filterNot { isAllowed(context, it) }
        if (missing.isNotEmpty() && !isAsked) {
            onAsked()
            isAsking = true
            ask.launch(missing.toTypedArray())
        } else {
            start()
        }
    }
    // A call, or the lock button. What was recorded is kept.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { viewModel.run { endShot() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.run { camera.stop() } }

    KeepScreenOnWhile(camera.isRecording)
    // At the time limit there's nothing more to record.
    var wasRecording by remember { mutableStateOf(false) }
    LaunchedEffect(camera.isRecording) {
        if (wasRecording && !camera.isRecording && camera.shots.isFull) maker.preview()
        wasRecording = camera.isRecording
    }

    // The phone's own picker: the app sees only what's chosen, and needs no permission.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { chosen ->
        if (chosen != null) viewModel.run { choose { BiteMedia.copy(context.applicationContext, chosen) } }
    }

    val isWorking = camera.state in listOf(BiteCamera.State.OFF, BiteCamera.State.STARTING, BiteCamera.State.READY)
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BiteButton(Icons.Filled.Close, stringResource(R.string.btn_close), onClose)
            TimeBar(camera.shots, camera.recorded, maker.isDeleting, Modifier.weight(1f))
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(9f / 16f).clip(RoundedCornerShape(12.dp))) {
                key(camera) {
                    AndroidView(
                        factory = {
                            PreviewView(it).apply {
                                // The other kind isn't clipped to the round corners.
                                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                scaleType = PreviewView.ScaleType.FILL_CENTER
                                camera.showOn(surfaceProvider)
                            }
                        },
                        onRelease = { camera.showOn(null) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    if (maker.isPhoneFull) Note(stringResource(R.string.bites_phone_full))
                    if (camera.lostShot) Note(stringResource(R.string.bites_lost_shot))
                    if (maker.isChecking) Note(stringResource(R.string.bites_checking))
                    maker.problem?.let { Note(problemText(it)) }
                    if (camera.state == BiteCamera.State.READY && !camera.hasSound) Note(stringResource(R.string.bites_no_sound))
                }
            }
            when (camera.state) {
                BiteCamera.State.REFUSED -> Notice(stringResource(R.string.bites_camera_refused)) {
                    Button(onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                        )
                    }) { Text(stringResource(R.string.bites_open_settings)) }
                }
                BiteCamera.State.TAKEN -> Notice(stringResource(R.string.bites_camera_taken)) {
                    Button(onClick = ::start) { Text(stringResource(R.string.bites_try_again)) }
                }
                BiteCamera.State.MISSING -> Notice(stringResource(R.string.bites_camera_missing)) {}
                else -> Unit
            }
        }
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, minOf(density.fontScale, LARGEST_TEXT))) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    if (camera.isRecording) {
                        Spacer(Modifier.height(48.dp))
                    } else if (camera.shots.shots.isEmpty()) {
                        Tool(stringResource(R.string.bites_choose), Icons.Outlined.PhotoLibrary, enabled = maker.canChoose) {
                            pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                        }
                    } else {
                        Tool(
                            stringResource(if (maker.isDeleting) R.string.bites_delete_shot_again else R.string.bites_delete_shot),
                            Icons.AutoMirrored.Outlined.Backspace,
                            colour = if (maker.isDeleting) Red else Color.White,
                            onClick = maker::deleteLastShot,
                        )
                    }
                }
                if (isWorking) {
                    RecordButton(maker.button, onStart = maker::startShot, onEnd = { viewModel.run { endShot() } })
                } else {
                    Spacer(Modifier.size(RECORD_BUTTON))
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (isWorking) {
                        Tool(stringResource(R.string.bites_flip), Icons.Outlined.Cameraswitch, enabled = camera.canFlip) {
                            viewModel.run { camera.flip() }
                        }
                    }
                    if (maker.canGoOn) Button(onClick = maker::preview) { Text(stringResource(R.string.bites_next)) }
                }
            }
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier.background(Dim, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun Tool(name: String, icon: ImageVector, enabled: Boolean = true, colour: Color = Color.White, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .alpha(if (enabled) 1f else 0.4f),
    ) {
        Icon(icon, contentDescription = null, tint = colour)
        Text(name, style = MaterialTheme.typography.labelMedium, color = colour, textAlign = TextAlign.Center)
    }
}

private val RECORD_BUTTON = 82.dp

@Composable
private fun RecordButton(button: BitePress.Button, onStart: () -> Unit, onEnd: () -> Unit) {
    val press = remember { BitePress() }
    val now by rememberUpdatedState(button)
    val start by rememberUpdatedState(onStart)
    val end by rememberUpdatedState(onEnd)
    fun act(what: BitePress.Act?) {
        when (what) {
            BitePress.Act.START -> start()
            BitePress.Act.END -> end()
            null -> Unit
        }
    }
    // The finger may have been down since before the last shot was saved.
    LaunchedEffect(button) { if (button == BitePress.Button.READY) act(press.ready()) }

    val isRecording = button == BitePress.Button.RECORDING
    val name = stringResource(if (isRecording) R.string.bites_stop_recording else R.string.bites_record)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(RECORD_BUTTON)
            .alpha(if (button == BitePress.Button.WAITING) 0.4f else 1f)
            .border(5.dp, Color.White, CircleShape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    act(press.down(SystemClock.uptimeMillis(), now))
                    var isLost = true
                    try {
                        while (true) {
                            val changes = awaitPointerEvent().changes
                            if (changes.any { it.pressed }) continue
                            // When the phone takes the touch away, its last event counts as used up.
                            isLost = changes.any { it.isConsumed }
                            break
                        }
                    } finally {
                        act(if (isLost) press.lost() else press.up(SystemClock.uptimeMillis()))
                    }
                }
            }
            .clearAndSetSemantics {
                contentDescription = name
                role = Role.Button
                if (button == BitePress.Button.WAITING) disabled()
                onClick {
                    if (now == BitePress.Button.RECORDING) end() else if (now == BitePress.Button.READY) start()
                    true
                }
            },
    ) {
        Box(Modifier.size(if (isRecording) 34.dp else 68.dp).background(Red, RoundedCornerShape(if (isRecording) 8.dp else 34.dp)))
    }
}

/** How much of the 15 seconds is used, and where each shot ends. */
@Composable
private fun TimeBar(shots: BiteShots, recorded: Double, isDeleting: Boolean, modifier: Modifier) {
    val seconds = minOf(BiteShots.LONGEST, shots.seconds + recorded)
    val ends = shots.ends
    val used = MaterialTheme.colorScheme.primary
    val name = stringResource(R.string.bites_recorded)
    val value = pluralStringResource(R.plurals.bites_seconds, seconds.toInt(), seconds.toInt())
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.clearAndSetSemantics {
            contentDescription = name
            stateDescription = value
        },
    ) {
        Box(
            Modifier.weight(1f).height(8.dp).clip(CircleShape).drawBehind {
                fun part(from: Double, to: Double, colour: Color) = drawRect(
                    colour,
                    topLeft = Offset((size.width * from).toFloat(), 0f),
                    size = Size((size.width * (to - from)).toFloat().coerceAtLeast(0f), size.height),
                )
                part(0.0, 1.0, Color.White.copy(alpha = 0.3f))
                part(0.0, seconds / BiteShots.LONGEST, used)
                if (isDeleting && ends.isNotEmpty()) part(ends.dropLast(1).lastOrNull() ?: 0.0, ends.last(), Red)
                val line = 2.dp.toPx()
                for (end in ends) {
                    drawRect(Color.White, Offset((size.width * end.toFloat() - line).coerceAtLeast(0f), 0f), Size(line, size.height))
                }
            },
        )
        Text(stringResource(R.string.bites_seconds_short, seconds.toInt()), style = MaterialTheme.typography.bodyMedium)
    }
}

// The finished clip

@Composable
private fun PreviewPage(
    viewModel: BiteMakerViewModel,
    maker: BiteMaker,
    onPost: () -> Unit,
    pickRecipe: @Composable (onPick: (BiteDraft.Recipe) -> Unit, onDismiss: () -> Unit) -> Unit,
) {
    val clip = maker.clip
    val focus = LocalFocusManager.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var muted by rememberSaveable { mutableStateOf(false) }
    var isPicking by rememberSaveable { mutableStateOf(false) }
    // The camera's sound first, then the clip's.
    LaunchedEffect(Unit) { viewModel.run { camera?.stop() } }
    /** Post is where the record button was. A tap meant for the camera may not post anything. */
    var isSettled by remember(clip) { mutableStateOf(false) }
    LaunchedEffect(clip) {
        if (clip !is BiteMaker.Clip.Ready) return@LaunchedEffect
        delay(700)
        isSettled = true
    }

    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { focus.clearFocus() } }) {
        when (clip) {
            BiteMaker.Clip.Making -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.align(Alignment.Center).padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                CircularProgressIndicator(color = Color.White)
                Text(
                    stringResource(if (maker.isSlow) R.string.bites_still_making else R.string.bites_making),
                    textAlign = TextAlign.Center,
                )
            }
            BiteMaker.Clip.Failed -> Notice(stringResource(R.string.bites_not_made)) {
                Button(onClick = maker::make) { Text(stringResource(R.string.bites_try_again)) }
            }
            is BiteMaker.Clip.Ready -> Clip(
                clip,
                muted = muted,
                play = lifecycle.isAtLeast(Lifecycle.State.RESUMED) && maker.camera?.state == BiteCamera.State.OFF,
            )
        }
        if (clip is BiteMaker.Clip.Ready) {
            Details(maker, isSettled, onPost, onLinkRecipe = { isPicking = true }, modifier = Modifier.align(Alignment.BottomCenter))
        }
        Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.systemBars).padding(12.dp)) {
            BiteButton(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.cd_back), maker::back)
            Spacer(Modifier.weight(1f))
            if (clip is BiteMaker.Clip.Ready) {
                BiteButton(
                    if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    stringResource(if (muted) R.string.bites_sound_on else R.string.bites_sound_off),
                ) { muted = !muted }
            }
        }
    }
    if (isPicking) {
        pickRecipe({ recipe ->
            isPicking = false
            // The only kind a Bite can link.
            if (recipe.address.startsWith("30023:")) maker.setRecipe(recipe)
        }) { isPicking = false }
    }
}

/** Loops the clip as it will be posted, whole. */
@Composable
private fun Clip(clip: BiteMaker.Clip.Ready, muted: Boolean, play: Boolean) {
    val context = LocalContext.current
    val name = stringResource(R.string.bites_video)
    var shape by remember(clip) { mutableFloatStateOf(9f / 16f) }
    var isPlaying by remember(clip) { mutableStateOf(false) }
    val player = remember(clip) {
        val source = clip.file?.let(Uri::fromFile) ?: Uri.parse(clip.url.orEmpty())
        // The app's own player only reads from the internet.
        val new = if (clip.file != null) ExoPlayer.Builder(context).build() else HttpClientFactory.createExoPlayer(context)
        new.apply {
            repeatMode = Player.REPEAT_MODE_ONE
            setMediaItem(MediaItem.fromUri(source))
            prepare()
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    shape = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(player, muted) { player.volume = if (muted) 0f else 1f }
    LaunchedEffect(player, play) { player.playWhenReady = play }
    KeepScreenOnWhile(isPlaying)
    Box(Modifier.fillMaxSize().semantics { contentDescription = name }, contentAlignment = Alignment.Center) {
        key(player) {
            AndroidView(factory = { TextureView(it).also(player::setVideoTextureView) }, modifier = Modifier.aspectRatio(shape))
        }
    }
}

/** All of it is optional, except Post. */
@Composable
private fun Details(maker: BiteMaker, isSettled: Boolean, onPost: () -> Unit, onLinkRecipe: () -> Unit, modifier: Modifier) {
    /** The box stays when the caption is made empty. */
    var isWriting by rememberSaveable { mutableStateOf(maker.draft.caption.isNotEmpty()) }
    var isTyping by remember { mutableStateOf(false) }
    // Large text and the keyboard together leave little room. Some of the video has to stay in
    // reach, because a tap on it closes the keyboard.
    val isTight = LocalDensity.current.fontScale > LARGEST_TEXT
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth().imePadding().windowInsetsPadding(WindowInsets.systemBars).padding(12.dp),
    ) {
        if (maker.isUnsaved && !(isTight && isTyping)) Note(stringResource(R.string.bites_unsaved))
        if (isWriting) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { if (maker.draft.caption.isEmpty()) focus.requestFocus() }
            val name = stringResource(R.string.bites_caption)
            BasicTextField(
                value = maker.draft.caption,
                onValueChange = maker::setCaption,
                enabled = isSettled || isTyping,
                textStyle = LocalTextStyle.current.merge(MaterialTheme.typography.bodyLarge).copy(color = Color.White),
                cursorBrush = SolidColor(Color.White),
                maxLines = if (isTight) 2 else 4,
                decorationBox = { text ->
                    Box {
                        if (maker.draft.caption.isEmpty()) {
                            Text(stringResource(R.string.bites_add_caption), color = Color.White.copy(alpha = 0.7f))
                        }
                        text()
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Solid, RoundedCornerShape(12.dp))
                    .heightIn(min = 48.dp)
                    .padding(12.dp)
                    .focusRequester(focus)
                    .onFocusChanged { isTyping = it.isFocused }
                    .semantics { contentDescription = name },
            )
        } else {
            Chip(stringResource(R.string.bites_add_caption), Icons.Outlined.TextFields, isSettled) { isWriting = true }
        }
        val recipe = maker.draft.recipe
        if (recipe == null) {
            Chip(stringResource(R.string.bites_link_recipe), Icons.Outlined.Restaurant, isSettled, onLinkRecipe)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.background(Solid, CircleShape)) {
                Icon(Icons.Outlined.Restaurant, contentDescription = null, modifier = Modifier.padding(start = 14.dp).size(20.dp))
                Text(
                    recipe.title,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).padding(start = 8.dp),
                )
                IconButton(onClick = { maker.setRecipe(null) }, enabled = isSettled) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.bites_remove_recipe), tint = Color.White)
                }
            }
        }
        Button(onClick = onPost, enabled = isSettled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.bites_post))
        }
    }
}

@Composable
private fun Chip(name: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .clip(CircleShape)
            .background(Solid)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Text(name, fontWeight = FontWeight.SemiBold)
    }
}
