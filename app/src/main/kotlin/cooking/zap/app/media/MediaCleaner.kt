package cooking.zap.app.media

import android.content.Context
import androidx.annotation.StringRes
import cooking.zap.app.R

/** A photo or video whose location couldn't be removed, so it isn't sent. [reason] is for the person. */
class MediaNotCleanException(@StringRes val reason: Int, cause: Throwable? = null) :
    Exception("Not cleaned, so not uploaded", cause)

/** What to tell the person when an upload didn't work. */
fun uploadErrorText(context: Context, error: Exception): String =
    if (error is MediaNotCleanException) context.getString(error.reason)
    else context.getString(R.string.upload_failed, error.message)

/**
 * Takes the location out of a photo or video before it's uploaded or encrypted.
 * `BlossomRepository` runs every upload through here, so no screen can skip it.
 */
object MediaCleaner {

    class Clean(val bytes: ByteArray, val mimeType: String)

    /**
     * [redraw] makes a JPEG of a photo that can't be copied piece by piece, like a
     * HEIC, or gives null if Android can't read it. Videos are cleaned in place.
     */
    suspend fun clean(
        bytes: ByteArray,
        mimeType: String,
        redraw: suspend (ByteArray) -> ByteArray?,
    ): Clean {
        val type = PhotoPieces.photoType(bytes)
        if (type != null || mimeType.startsWith("image/")) {
            PhotoPieces.copyPicture(bytes)?.let { return Clean(it, type ?: mimeType) }
            // Redrawing one that's meant to move would freeze it.
            val redrawn = if (PhotoPieces.isMoving(bytes)) null else redraw(bytes)
            return Clean(redrawn ?: throw MediaNotCleanException(R.string.upload_photo_not_clean), "image/jpeg")
        }
        if (!Mp4Cleaner.looksLikeMp4(bytes)) throw MediaNotCleanException(R.string.upload_video_format)
        // An MP4 names its brand first. Older MOVs have none, newer ones say "qt".
        val isMov = bytes.text(4, 4) != "ftyp" || bytes.text(8, 4) == "qt  "
        try {
            Mp4Cleaner.clean(bytes)
        } catch (e: Mp4Cleaner.Uncleanable) {
            throw MediaNotCleanException(R.string.upload_video_not_clean, e)
        }
        return Clean(bytes, if (isMov) "video/quicktime" else "video/mp4")
    }
}
