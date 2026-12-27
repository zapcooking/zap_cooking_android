package cooking.zap.app.bites

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/**
 * The phone's camera, 720 by 1280 where it can. It never tells the recorder where the phone is, so
 * a shot carries no location.
 */
class CameraXRig(context: Context) : BiteRig {
    private val context = context.applicationContext
    private val main = ContextCompat.getMainExecutor(context)

    override var onTaken: (Boolean) -> Unit = {}
    override var hasSound = false
        private set
    override var recorded = 0.0
        private set

    /** The camera is on for as long as [start] and [stop] say, not for as long as a screen is there. */
    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this).also { it.currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }
    private var cameras: ProcessCameraProvider? = null
    private var isBack = true
    private var recording: Recording? = null

    private val picture = Preview.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build(),
        )
        .build()
    private val film: VideoCapture<Recorder> = VideoCapture.Builder(
        Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.HD, FallbackStrategy.higherQualityOrLowerThan(Quality.HD)))
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .build(),
    )
        // Only the picture on screen is mirrored, for the front camera.
        .setMirrorMode(MirrorMode.MIRROR_MODE_OFF)
        .build()

    /** Music from another app would be recorded too. */
    private val quiet = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(),
        )
        .build()

    private var watched: LiveData<CameraState>? = null
    private val watch = Observer<CameraState> { now ->
        when {
            now.type == CameraState.Type.OPEN -> onTaken(false)
            now.error != null -> {
                Log.w("BiteCamera", "camera error ${now.error?.code}")
                onTaken(true)
            }
        }
    }

    override fun showOn(screen: Preview.SurfaceProvider?) {
        picture.surfaceProvider = screen
    }

    override suspend fun start(back: Boolean, sound: Boolean): Boolean? {
        hasSound = sound && context.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        val found = cameras ?: provider()?.also { cameras = it } ?: return null
        val side = listOf(back, !back).firstOrNull { has(found, it) } ?: return null
        if (!bind(found, side)) return null
        if (hasSound) context.getSystemService(AudioManager::class.java)?.requestAudioFocus(quiet)
        return side
    }

    override suspend fun use(back: Boolean): Boolean {
        val found = cameras ?: return false
        if (!has(found, back)) return false
        if (bind(found, back)) return true
        bind(found, isBack)
        return false
    }

    override fun stop() {
        context.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(quiet)
        unbind()
    }

    private fun unbind() {
        watched?.removeObserver(watch)
        watched = null
        cameras?.unbind(picture, film)
    }

    private suspend fun provider(): ProcessCameraProvider? = suspendCancellableCoroutine { waiting ->
        val coming = ProcessCameraProvider.getInstance(context)
        coming.addListener({ waiting.resume(runCatching { coming.get() }.getOrNull()) }, main)
    }

    private fun side(back: Boolean) = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA

    private fun has(cameras: ProcessCameraProvider, back: Boolean) = runCatching { cameras.hasCamera(side(back)) }.getOrDefault(false)

    private fun bind(cameras: ProcessCameraProvider, back: Boolean): Boolean {
        unbind()
        turn()
        return try {
            val camera = cameras.bindToLifecycle(owner, side(back), picture, film)
            isBack = back
            watched = camera.cameraInfo.cameraState.also { it.observeForever(watch) }
            true
        } catch (e: Exception) {
            Log.w("BiteCamera", "didn't start: ${e.message}")
            cameras.unbind(picture, film)
            false
        }
    }

    /** As the screen is held now: a tablet's own upright isn't always 0. */
    private fun turn() {
        val screen = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = screen?.rotation ?: Surface.ROTATION_0
        picture.targetRotation = rotation
        film.targetRotation = rotation
    }

    // `hasSound` is only true when the microphone is allowed.
    @SuppressLint("MissingPermission")
    override suspend fun record(to: File, longest: Double) {
        turn()
        recorded = 0.0
        val options = FileOutputOptions.Builder(to).setDurationLimitMillis((longest * 1000).toLong().coerceAtLeast(1)).build()
        val done = CompletableDeferred<Unit>()
        try {
            recording = film.output.prepareRecording(context, options)
                .apply { if (hasSound) withAudioEnabled() }
                .start(main) { event ->
                    recorded = event.recordingStats.recordedDurationNanos / 1e9
                    if (event is VideoRecordEvent.Finalize) {
                        // The time limit and a lost camera count as errors too, though the film is fine.
                        if (event.hasError()) Log.i("BiteCamera", "shot ended: ${event.error}")
                        done.complete(Unit)
                    }
                }
        } catch (e: Exception) {
            Log.w("BiteCamera", "didn't record: ${e.message}")
            return
        }
        try {
            done.await()
        } finally {
            recording?.close()
            recording = null
        }
    }

    override fun end() {
        recording?.stop()
    }
}
