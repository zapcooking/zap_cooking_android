package cooking.zap.app.bites

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/** What the phone can tell about a video file. All of it reads files: not for the main thread. */
object BiteMedia {
    private const val STILL_EDGE = 720
    private const val STILL_AT_MS = 500L

    /** How many seconds of picture it has. Null when it can't be played, or isn't there. */
    fun length(file: File): Double? {
        if (!file.isFile) return null
        val reader = MediaExtractor()
        return try {
            reader.setDataSource(file.path)
            (0 until reader.trackCount).map(reader::getTrackFormat)
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }
                ?.let { it.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0 }
        } catch (_: Exception) {
            null
        } finally {
            reader.release()
        }
    }

    fun look(file: File): BiteUpload.Look? = read(file) { video ->
        fun number(key: Int) = video.extractMetadata(key)?.toIntOrNull()?.takeIf { it > 0 }
        if (video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == null) return@read null
        val ms = video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return@read null
        val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        // Turned a quarter, it's shown the other way round.
        val onItsSide = (number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: 0) % 180 != 0
        when {
            width == null || height == null -> BiteUpload.Look(ms / 1000.0)
            onItsSide -> BiteUpload.Look(ms / 1000.0, height, width)
            else -> BiteUpload.Look(ms / 1000.0, width, height)
        }
    }

    /** A small JPEG from just after the start. */
    fun still(file: File): ByteArray? = read(file) { video ->
        val ms = video.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return@read null
        val frame = video.getFrameAtTime(minOf(STILL_AT_MS, ms / 2) * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return@read null
        val scale = minOf(1f, STILL_EDGE.toFloat() / maxOf(frame.width, frame.height))
        val small = Bitmap.createScaledBitmap(
            frame, (frame.width * scale).roundToInt().coerceAtLeast(1), (frame.height * scale).roundToInt().coerceAtLeast(1), true,
        )
        ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }

    /** A copy of what was chosen, for the app to keep or delete. Stops once it's more than a Bite may be. */
    suspend fun copy(context: Context, from: Uri): File = withContext(Dispatchers.IO) {
        val to = File.createTempFile("bite-", ".video", context.cacheDir)
        try {
            val source = context.contentResolver.openInputStream(from) ?: throw BiteUpload.Unusable(BiteUpload.Problem.UNOPENED)
            source.use { video ->
                to.outputStream().use { file ->
                    val part = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        ensureActive()
                        val count = video.read(part)
                        if (count < 0) break
                        size += count
                        if (size > BiteUpload.MOST_BYTES) throw BiteUpload.Unusable(BiteUpload.Problem.SIZE)
                        file.write(part, 0, count)
                    }
                }
            }
            to
        } catch (e: Throwable) {
            to.delete()
            throw e
        }
    }

    private fun <T> read(file: File, act: (MediaMetadataRetriever) -> T?): T? {
        val video = MediaMetadataRetriever()
        return try {
            video.setDataSource(file.path)
            act(video)
        } catch (_: Exception) {
            null
        } finally {
            video.release()
        }
    }
}
