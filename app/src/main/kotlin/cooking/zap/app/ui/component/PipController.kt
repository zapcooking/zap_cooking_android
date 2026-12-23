package cooking.zap.app.ui.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import android.view.TextureView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Surface
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector2D
import androidx.compose.animation.core.TwoWayConverter
import androidx.compose.animation.core.tween
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.roundToInt

/** Identifies the live stream a pip'd video belongs to, so the mini player can
 * return to the stream page (where the chat lives) instead of a bare player. */
data class PipStreamRef(
    val hostPubkey: String,
    val dTag: String,
    val relayHint: String?
)

data class PipState(
    val url: String,
    val player: ExoPlayer,
    val aspectRatio: Float,
    val streamRef: PipStreamRef? = null
)

/** Position animation for the mini player window (clamped + corner-snapped). */
private val PipOffsetConverter = TwoWayConverter<IntOffset, AnimationVector2D>(
    { AnimationVector2D(it.x.toFloat(), it.y.toFloat()) },
    { vector -> IntOffset(vector.v1.roundToInt(), vector.v2.roundToInt()) }
)

object PipController {
    val globalMuted = MutableStateFlow(true)
    val activeVideoUrl = MutableStateFlow<String?>(null)
    val pipState = MutableStateFlow<PipState?>(null)

    fun enterPip(
        url: String,
        player: ExoPlayer,
        aspectRatio: Float,
        streamRef: PipStreamRef? = null
    ) {
        val old = pipState.value
        if (old != null && old.url != url) {
            old.player.release()
        }
        pipState.value = PipState(url, player, aspectRatio, streamRef)
        activeVideoUrl.value = url
    }

    fun exitPip() {
        val state = pipState.value ?: return
        VideoMediaSession.release()
        state.player.release()
        pipState.value = null
        activeVideoUrl.compareAndSet(state.url, null)
    }

    fun reclaimPlayer(url: String): ExoPlayer? {
        val state = pipState.value ?: return null
        if (state.url != url) return null
        pipState.value = null
        return state.player
    }
}

@Composable
fun FloatingVideoPlayer(
    onExpandToFullScreen: (url: String, positionMs: Long, player: ExoPlayer, aspectRatio: Float) -> Unit,
    /** A live stream minimized with its [PipStreamRef]: tap returns to the
     * stream page (player + chat) instead of the bare fullscreen player. */
    onReturnToStream: ((hostPubkey: String, dTag: String, relayHint: String?) -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** Kept free at the bottom. The default clears the bottom navigation bar,
     * which this overlays. */
    bottomClear: Dp = 76.dp,
) {
    val state by PipController.pipState.collectAsState()
    val currentState = state

    val context = LocalContext.current

    AnimatedVisibility(
        visible = currentState != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        val pipState = currentState ?: return@AnimatedVisibility
        val isMuted by PipController.globalMuted.collectAsState()

        DisposableEffect(pipState.player) {
            VideoMediaSession.attach(context, pipState.player)
            onDispose {}
        }

        LaunchedEffect(isMuted) {
            pipState.player.volume = if (isMuted) 0f else 1f
        }

        DisposableEffect(pipState.url) {
            onDispose {
                val current = PipController.pipState.value
                if (current?.url == pipState.url) {
                    PipController.exitPip()
                }
            }
        }

        val pipWidth = 200.dp
        val pipHeight = (200f / pipState.aspectRatio).dp.coerceAtMost(260.dp)
        val tabWidth = 44.dp
        // Same height as the minimized video: the tab reads as the video
        // slid behind the screen edge.
        val tabHeight = pipHeight

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val marginPx = with(density) { 12.dp.roundToPx() }
            val bottomClearPx = with(density) { bottomClear.roundToPx() }
            val playerW = with(density) { pipWidth.roundToPx() }
            val playerH = with(density) { pipHeight.roundToPx() }
            val tabW = with(density) { tabWidth.roundToPx() }
            val tabH = with(density) { tabHeight.roundToPx() }
            val maxX = (constraints.maxWidth - playerW - marginPx).coerceAtLeast(marginPx)
            val maxY = (constraints.maxHeight - playerH - bottomClearPx).coerceAtLeast(marginPx)
            val maxTabY = (constraints.maxHeight - tabH - bottomClearPx).coerceAtLeast(marginPx)

            // Per-video window state: drag freely — the position is always
            // clamped on-screen, so the window can never drift under the
            // bars or off-screen.
            var collapsed by remember(pipState.url) { mutableStateOf(false) }
            var target by remember(pipState.url) { mutableStateOf(IntOffset(maxX, maxY)) }
            val offsetAnim = remember { Animatable(target, PipOffsetConverter) }
            val scope = rememberCoroutineScope()

            fun clampToScreen(v: IntOffset): IntOffset = IntOffset(
                v.x.coerceIn(marginPx, maxX),
                v.y.coerceIn(marginPx, maxY)
            )

            // Re-clamp on size changes (rotation, fold) so the window can
            // never end up outside the new viewport.
            LaunchedEffect(constraints.maxWidth, constraints.maxHeight) {
                target = clampToScreen(target)
                offsetAnim.snapTo(clampToScreen(offsetAnim.value))
            }

            val buttonColors = IconButtonDefaults.iconButtonColors(
                containerColor = Color.Black.copy(alpha = 0.6f),
                contentColor = Color.White
            )

            if (collapsed) {
                // Hidden: a tab docked to the trailing edge, as tall as the
                // video. Audio keeps playing. The caret pops it back out;
                // the whole tab drags vertically along the edge (grip icon).
                val tabOffset = IntOffset(
                    constraints.maxWidth - tabW,
                    target.y.coerceIn(marginPx, maxTabY)
                )
                Surface(
                    shape = RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp),
                    color = Color.Black.copy(alpha = 0.75f),
                    modifier = Modifier
                        .offset { IntOffset(tabOffset.x, tabOffset.y) }
                        .size(tabWidth, tabHeight)
                        .pointerInput(maxTabY) {
                            // Vertical-only slide: x stays docked to the edge.
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                target = IntOffset(
                                    target.x,
                                    (target.y + dragAmount.y.roundToInt())
                                        .coerceIn(marginPx, maxTabY)
                                )
                            }
                        }
                        .clickable { collapsed = false }
                ) {
                    Column(
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Icon(
                            // Points left: tapping docks-out the player into
                            // the screen (the tab hugs the trailing edge).
                            Icons.Filled.ChevronLeft,
                            contentDescription = "Show mini player",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.height(10.dp))
                        GripDots(Modifier.size(12.dp, 19.dp))
                    }
                }
            } else {
                var offsetX by remember(pipState.url) { mutableFloatStateOf(target.x.toFloat()) }
                var offsetY by remember(pipState.url) { mutableFloatStateOf(target.y.toFloat()) }
                var showControls by remember { mutableStateOf(false) }
                var controlsTrigger by remember { mutableStateOf(0) }

                LaunchedEffect(controlsTrigger, showControls) {
                    if (showControls) {
                        delay(2000)
                        showControls = false
                    }
                }

                var isPlaying by remember { mutableStateOf(pipState.player.isPlaying) }

                DisposableEffect(pipState.player) {
                    val listener = object : Player.Listener {
                        override fun onIsPlayingChanged(playing: Boolean) {
                            isPlaying = playing
                            context.updateKeepScreenOn(this, playing)
                        }
                    }
                    pipState.player.addListener(listener)
                    // A handed-over video is already playing, so no change is reported.
                    context.updateKeepScreenOn(listener, pipState.player.isPlaying)
                    onDispose {
                        pipState.player.removeListener(listener)
                        context.updateKeepScreenOn(listener, false)
                    }
                }

                Box(
                    modifier = Modifier
                        // Clamped here too: the space can shrink while it's open.
                        .offset { clampToScreen(IntOffset(offsetX.roundToInt(), offsetY.roundToInt())) }
                        .width(pipWidth)
                        .height(pipHeight)
                        .shadow(8.dp, RoundedCornerShape(12.dp))
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black)
                        .pointerInput(pipState.url, maxX, maxY) {
                            // Free drag, clamped on-screen (see clampToScreen
                            // and the coerce bounds below).
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                offsetX = (offsetX + dragAmount.x)
                                    .coerceIn(marginPx.toFloat(), maxX.toFloat())
                                offsetY = (offsetY + dragAmount.y)
                                    .coerceIn(marginPx.toFloat(), maxY.toFloat())
                                target = IntOffset(offsetX.roundToInt(), offsetY.roundToInt())
                                scope.launch { offsetAnim.snapTo(target) }
                            }
                        }
                ) {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).also { pipState.player.setVideoTextureView(it) }
                        },
                        update = { view -> pipState.player.setVideoTextureView(view) },
                        modifier = Modifier.fillMaxSize()
                    )

                    // Tap overlay to toggle controls
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                showControls = !showControls
                                controlsTrigger++
                            }
                    )

                    AnimatedVisibility(
                        visible = showControls,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            IconButton(
                                onClick = { PipController.exitPip() },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                                    .size(28.dp),
                                colors = buttonColors
                            ) {
                                Icon(Icons.Filled.Close, "Close", Modifier.size(16.dp))
                            }

                            // Streams go back to their page (player + chat); plain
                            // videos expand to the bare fullscreen player.
                            val streamRef = pipState.streamRef
                            if (streamRef != null && onReturnToStream != null) {
                                IconButton(
                                    onClick = {
                                        // Leaving the mini player for the stream
                                        // page: release this player — the page
                                        // loads the live edge fresh, and a
                                        // detached player would keep playing
                                        // audio with no surface (double audio
                                        // once the page's own player starts).
                                        PipController.exitPip()
                                        onReturnToStream(
                                            streamRef.hostPubkey, streamRef.dTag, streamRef.relayHint
                                        )
                                    },
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(4.dp)
                                        .size(28.dp),
                                    colors = buttonColors
                                ) {
                                    Icon(
                                        Icons.Outlined.ChatBubbleOutline,
                                        "Back to stream chat",
                                        Modifier.size(16.dp)
                                    )
                                }
                            } else {
                                IconButton(
                                    onClick = {
                                        val position = pipState.player.currentPosition
                                        val url = pipState.url
                                        val player = pipState.player
                                        val ratio = pipState.aspectRatio
                                        PipController.pipState.value = null
                                        onExpandToFullScreen(url, position, player, ratio)
                                    },
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(4.dp)
                                        .size(28.dp),
                                    colors = buttonColors
                                ) {
                                    Icon(Icons.Filled.Fullscreen, "Expand", Modifier.size(16.dp))
                                }
                            }

                            IconButton(
                                onClick = {
                                    PipController.globalMuted.value = !isMuted
                                    controlsTrigger++
                                },
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(4.dp)
                                    .size(28.dp),
                                colors = buttonColors
                            ) {
                                Icon(
                                    if (isMuted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                                    contentDescription = if (isMuted) "Unmute" else "Mute",
                                    Modifier.size(16.dp)
                                )
                            }

                            // Collapse-to-edge caret, bottom-start.
                            IconButton(
                                onClick = {
                                    showControls = false
                                    collapsed = true
                                },
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(4.dp)
                                    .size(28.dp),
                                colors = buttonColors
                            ) {
                                Icon(
                                    Icons.Filled.ChevronRight,
                                    contentDescription = "Hide to edge tab",
                                    Modifier.size(16.dp)
                                )
                            }

                            IconButton(
                                onClick = {
                                    if (pipState.player.isPlaying) {
                                        pipState.player.pause()
                                    } else {
                                        pipState.player.play()
                                    }
                                    controlsTrigger++
                                },
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .size(36.dp),
                                colors = buttonColors
                            ) {
                                Icon(
                                    if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    contentDescription = if (isPlaying) "Pause" else "Play",
                                    Modifier.size(22.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The classic six-dot drag grip: two columns of three dots. */
@Composable
fun GripDots(modifier: Modifier = Modifier, tint: Color = Color.White.copy(alpha = 0.7f)) {
    val dot = 3.dp
    val gap = 4.dp
    Column(verticalArrangement = Arrangement.spacedBy(gap), horizontalAlignment = Alignment.CenterHorizontally, modifier = modifier) {
        repeat(3) {
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                repeat(2) {
                    Box(Modifier.size(dot).background(tint, androidx.compose.foundation.shape.CircleShape))
                }
            }
        }
    }
}
