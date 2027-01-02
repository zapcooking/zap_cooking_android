package cooking.zap.app.bites

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Puts the shots of a Bite together in the one file that is posted: an ordinary MP4 with H.264
 * picture and AAC sound, 720 by 1280, upright, in ordinary colour. A shot that is too wide or
 * too high is cut off evenly, and one without sound is silent, so the others stay in step.
 */
object BiteJoin {
    const val WIDTH = 720
    const val HEIGHT = 1280
    /** 15 seconds come to about 8 MB. The most allowed is 10. */
    private const val PICTURE_BITS = 4_000_000

    /** How much of each shot goes in, in milliseconds. A file can be a frame longer than was asked for. */
    fun lengths(shots: List<BiteShots.Shot>, longest: Double = BiteShots.LONGEST): List<Long> {
        var left = (longest * 1000).toLong()
        return shots.map { shot -> minOf((shot.seconds * 1000).toLong(), left).also { left -= it } }.filter { it > 0 }
    }

    /** The shots stay as they are. If it fails or is cancelled, there's no file. */
    @OptIn(UnstableApi::class)
    suspend fun join(context: Context, shots: List<BiteShots.Shot>, to: File) {
        withContext(Dispatchers.IO) { to.delete() }
        var whole = false
        try {
            val result = make(context.applicationContext, shots, to)
            if (result.videoMimeType != MimeTypes.VIDEO_H264 || result.width != WIDTH || result.height != HEIGHT) {
                // The phone's encoder settled for something else.
                throw IOException("Made ${result.videoMimeType} ${result.width}x${result.height}")
            }
            whole = true
        } finally {
            if (!whole) withContext(NonCancellable + Dispatchers.IO) { to.delete() }
        }
    }

    /** The library wants to be started, stopped and heard on one thread that has a looper. */
    @OptIn(UnstableApi::class)
    private suspend fun make(context: Context, shots: List<BiteShots.Shot>, to: File): ExportResult =
        withContext(Dispatchers.Main) {
            val fill = Presentation.createForWidthAndHeight(WIDTH, HEIGHT, Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP)
            val items = shots.zip(lengths(shots)) { shot, ms ->
                val part = MediaItem.ClippingConfiguration.Builder().setEndPositionMs(ms).build()
                val item = MediaItem.Builder().setUri(Uri.fromFile(shot.file)).setClippingConfiguration(part).build()
                EditedMediaItem.Builder(item).setEffects(Effects(emptyList(), listOf(fill))).build()
            }
            if (items.isEmpty()) throw IOException("No shots")
            val composition = Composition.Builder(EditedMediaItemSequence.Builder(items).build())
                .experimentalSetForceAudioTrack(true)
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                .build()

            val done = CompletableDeferred<ExportResult>()
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                // Really upright, instead of on its side with a note to turn it.
                .setPortraitEncodingEnabled(true)
                .setEncoderFactory(
                    DefaultEncoderFactory.Builder(context).setRequestedVideoEncoderSettings(
                        VideoEncoderSettings.Builder().setBitrate(PICTURE_BITS).setiFrameIntervalSeconds(1f).build(),
                    ).build(),
                )
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        done.complete(exportResult)
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        done.completeExceptionally(exportException)
                    }
                })
                .build()
            try {
                transformer.start(composition, to.path)
                done.await()
            } finally {
                // Does nothing once it's over. Before that, no more is written after this.
                transformer.cancel()
            }
        }
}
