package cooking.zap.app.ui.component

import android.provider.Settings
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import coil3.compose.AsyncImage
import cooking.zap.app.R
import cooking.zap.app.bites.BiteRules
import cooking.zap.app.bites.BiteStore
import cooking.zap.app.bites.BiteVideo
import cooking.zap.app.relay.HttpClientFactory
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** Nothing has loaded after this long: skip the clip. */
private const val LOAD_TIMEOUT_MS = 10_000L

/** The phone says it's offline a moment after a video fails for that reason. */
private const val OFFLINE_NOTICE_MS = 1_000L

/** Between tries, when a clip that was playing lost its connection. */
private const val RETRY_MS = 3_000L

/** A clip that starts or goes on sooner than this shows no spinner. */
private const val SPINNER_AFTER_MS = 500L

/**
 * One Bites clip, looping. Plays only while [active]; a tap pauses it. Compose it for the clip
 * on screen and the one after, since each holds a player.
 *
 * With autoplay off, or animations off on the phone, it waits for a tap. With media loading
 * off, nothing is downloaded before that tap either.
 *
 * @param onSkip the clip on screen can't be a Bite here: every address failed or nothing
 *   loaded in time while online, or it turned out too long. A clip that has played stays, and
 *   is tried again.
 */
@OptIn(UnstableApi::class)
@Composable
fun BitePlayer(
    video: BiteVideo,
    active: Boolean,
    muted: Boolean,
    online: Boolean,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val settings = LocalMediaSettings.current
    val stillPhone = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    val autoplay = settings.autoLoadMedia && settings.videoAutoPlay && !stillPhone
    /** What the cook last tapped, until the clip leaves the screen. */
    var tapped by remember(active) { mutableStateOf<Boolean?>(null) }
    var tooLong by remember(video) { mutableStateOf(false) }
    val play = active && !tooLong && (tapped ?: autoplay)
    val load = autoplay || tapped != null

    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var size by remember(video) { mutableStateOf(IntSize(video.width, video.height)) }
    var loaded by remember(video) { mutableStateOf(false) }
    var drawn by remember(video) { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var buffering by remember(video) { mutableStateOf(false) }
    var failed by remember(video) { mutableStateOf(false) }
    var attempt by remember(video) { mutableIntStateOf(0) }
    var played by remember(video) { mutableStateOf(false) }
    /** Where the connection was lost, until it plays again. */
    var resumeAt by remember(video) { mutableLongStateOf(0L) }
    val skip by rememberUpdatedState(onSkip)

    DisposableEffect(video, load, attempt) {
        if (!load) return@DisposableEffect onDispose {}
        failed = false
        val addresses = video.variants.iterator()
        val created = HttpClientFactory.createExoPlayer(context, BiteStore.of(context))
        fun next(from: Long): Boolean {
            if (!addresses.hasNext()) return false
            val variant = addresses.next()
            created.setMediaItem(
                MediaItem.Builder().setUri(variant.url)
                    .apply { if (variant.isHls) setMimeType(MimeTypes.APPLICATION_M3U8) }
                    .build(),
                from,
            )
            created.prepare()
            return true
        }
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    size = IntSize((videoSize.width * videoSize.pixelWidthHeightRatio).roundToInt(), videoSize.height)
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state != Player.STATE_READY) return
                loaded = true
                // It can still load just after it was given up on.
                failed = false
                // Many events don't say how long the video is.
                if (BiteRules.tooLongMs(created.duration)) tooLong = true
            }

            override fun onRenderedFirstFrame() {
                drawn = true
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) {
                    played = true
                    resumeAt = 0L
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val from = created.currentPosition
                if (next(from)) return
                resumeAt = from
                failed = true
            }
        }
        created.repeatMode = Player.REPEAT_MODE_ONE
        created.addListener(listener)
        next(resumeAt)
        player = created
        onDispose {
            created.removeListener(listener)
            created.release()
            player = null
            isPlaying = false
            buffering = false
            loaded = false
            drawn = false
        }
    }

    LaunchedEffect(player, muted) { player?.volume = if (muted) 0f else 1f }
    LaunchedEffect(player, play) {
        // The mini player would talk over it.
        if (play && player != null) PipController.pipState.value?.player?.pause()
        player?.playWhenReady = play
    }
    val awake = remember { Any() }
    DisposableEffect(isPlaying) {
        context.updateKeepScreenOn(awake, isPlaying)
        onDispose { context.updateKeepScreenOn(awake, false) }
    }

    LaunchedEffect(play, online, loaded, attempt) {
        if (!play || !online || loaded) return@LaunchedEffect
        delay(LOAD_TIMEOUT_MS)
        failed = true
    }
    var failedOffline by remember(video) { mutableStateOf(false) }
    LaunchedEffect(tooLong) { if (tooLong) skip() }
    LaunchedEffect(failed, online, active) {
        when {
            !failed -> Unit
            !online -> failedOffline = true
            failedOffline -> {
                failedOffline = false
                attempt++
            }
            // The next clip waits its turn: a lost connection mustn't empty the list unseen.
            !active -> Unit
            played -> {
                delay(RETRY_MS)
                attempt++
            }
            else -> {
                delay(OFFLINE_NOTICE_MS)
                skip()
            }
        }
    }

    // Also between tries, when a clip that was playing lost its connection.
    val waiting = active && play && (buffering || failed)
    var spinner by remember { mutableStateOf(false) }
    LaunchedEffect(waiting) {
        if (waiting) delay(SPINNER_AFTER_MS)
        spinner = waiting
    }

    BoxWithConstraints(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clipToBounds()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = stringResource(if (play) R.string.bites_pause else R.string.bites_play),
            ) { tapped = !play },
    ) {
        val crop = BiteRules.fillsFrame(size.width, size.height, constraints.maxWidth, constraints.maxHeight)
        if (player != null) {
            val shape = if (size.width > 0 && size.height > 0) {
                val ratio = size.width.toFloat() / size.height
                val wide = ratio > maxWidth / maxHeight
                // Cropped, it covers the frame. Whole, it stays inside it.
                if (wide == crop) Modifier.requiredSize(maxHeight * ratio, maxHeight)
                else Modifier.requiredSize(maxWidth, maxWidth / ratio)
            } else Modifier.fillMaxSize()
            AndroidView(
                factory = { TextureView(it) },
                update = { view -> player?.setVideoTextureView(view) },
                modifier = shape,
            )
        }
        if (!drawn && video.poster != null && (settings.autoLoadMedia || tapped != null)) {
            AsyncImage(
                model = video.poster,
                contentDescription = null,
                contentScale = if (crop) ContentScale.Crop else ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (waiting && spinner) CircularProgressIndicator(color = Color.White)
        if (active && !play) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(72.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape),
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(40.dp))
            }
        }
    }
}
