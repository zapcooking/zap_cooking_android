package cooking.zap.app.media

import cooking.zap.app.R
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** What each kind of file becomes before it's uploaded. */
class MediaCleanerTest {
    private val redrawn = "redrawn".toByteArray()
    private var redraws = 0

    private fun clean(bytes: ByteArray, mime: String, canRead: Boolean = true) = runBlocking {
        MediaCleaner.clean(bytes, mime) {
            redraws++
            if (canRead) redrawn else null
        }
    }

    private fun refused(reason: Int, bytes: ByteArray, mime: String, canRead: Boolean = true) = try {
        clean(bytes, mime, canRead)
        fail("should have been refused")
    } catch (e: MediaNotCleanException) {
        assertEquals(reason, e.reason)
    }

    @Test
    fun photosAreCopiedNotRedrawnWhateverTheirTypeSays() {
        for ((name, type) in listOf("gps.jpg" to "image/jpeg", "gps-moving.webp" to "image/webp", "gps-moving.gif" to "image/gif")) {
            for (says in listOf(type, "application/octet-stream", "image/png")) {
                val out = clean(mediaFixture(name), says)
                assertEquals(type, out.mimeType)
                assertFalse(Regex("GPSLat|40\\.6892").containsMatchIn(out.bytes.latin()))
            }
        }
        assertEquals(0, redraws)
    }

    @Test
    fun aHeicBecomesAJpegOrIsRefused() {
        val heic = "\u0000\u0000\u0000\u0018ftypheic\u0000\u0000\u0000\u0000mif1heic GPS".toByteArray(Charsets.ISO_8859_1)
        val out = clean(heic, "image/heic")
        assertArrayEquals(redrawn, out.bytes)
        assertEquals("image/jpeg", out.mimeType)
        refused(R.string.upload_photo_not_clean, heic, "image/heic", canRead = false)
    }

    @Test
    fun aDamagedMovingPhotoIsRefusedNotFrozen() {
        val webp = mediaFixture("gps-moving.webp")
        refused(R.string.upload_photo_not_clean, webp.copyOf(webp.size / 2), "image/webp")
        val noLength = webp.copyOf().also { for (i in 4..7) it[i] = 0 }
        refused(R.string.upload_photo_not_clean, noLength, "image/webp")
        assertEquals(0, redraws)
    }

    @Test
    fun videosAreCleanedOrRefused() {
        val mov = clean(mediaFixture("gps-track.mov"), "video/mp4")
        assertEquals("video/quicktime", mov.mimeType)
        assertFalse("40.6892" in mov.bytes.latin())
        assertEquals("video/mp4", clean(mediaFixture("plain.mp4"), "application/octet-stream").mimeType)
        val cut = mediaFixture("plain.mp4").let { it.copyOf(it.size - 1) }
        refused(R.string.upload_video_not_clean, cut, "video/mp4")
        refused(R.string.upload_video_format, byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 1, 0, 0, 0), "video/webm")
        assertTrue(redraws == 0)
    }
}
