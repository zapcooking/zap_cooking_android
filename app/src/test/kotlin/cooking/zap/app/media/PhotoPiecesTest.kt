package cooking.zap.app.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Files shared with the website and the iPhone app. The location in them is made up: 40.6892, -74.0445. */
internal fun mediaFixture(name: String): ByteArray =
    PhotoPiecesTest::class.java.getResource("/media/$name")!!.readBytes()

internal fun ByteArray.latin(): String = String(this, Charsets.ISO_8859_1)

class PhotoPiecesTest {
    /** All but the GIF are on their side (orientation 6). */
    private val files =
        listOf("gps.jpg", "gps.png", "gps.webp", "gps-moving.gif", "gps-moving.png", "gps-moving.webp")

    /** In camera details, in XMP and in a comment; and 40 degrees, 41 minutes, either way round. */
    private val location = Regex(
        "GPSLat|40\\.6892|40,41|TestCam|xmpmeta|" +
            "\\x00{3}\\x28\\x00{3}\\x01\\x00{3}\\x29|" +
            "\\x28\\x00{3}\\x01\\x00{3}\\x29\\x00{3}",
    )

    /** Camera details with only "orientation 6". */
    private val turned =
        "MM\u0000*\u0000\u0000\u0000\u0008\u0000\u0001\u0001\u0012\u0000\u0003\u0000\u0000\u0000\u0001\u0000\u0006"

    private fun ByteArray.count(piece: String) = latin().split(piece).size - 1

    @Test
    fun copiesOnlyThePicture() {
        for (name in files) {
            val original = mediaFixture(name)
            assertTrue(name, location.containsMatchIn(original.latin()))
            val clean = PhotoPieces.copyPicture(original)!!
            assertFalse(name, location.containsMatchIn(clean.latin()))
            assertEquals(name, PhotoPieces.photoType(original), PhotoPieces.photoType(clean))
            assertEquals(name, "moving" in name, PhotoPieces.isMoving(clean))
            if (!name.endsWith("gif")) assertEquals(name, 1, clean.count(turned))
            for (piece in listOf("ICC_PROFILE", "iCCP", "IDAT", "fcTL", "ANMF", "NETSCAPE2.0")) {
                assertEquals("$name $piece", original.count(piece), clean.count(piece))
            }
            // A clean file has nothing left to take out.
            assertArrayEquals(name, clean, PhotoPieces.copyPicture(clean))
        }
    }

    @Test
    fun givesUpOnAFileThatStopsEarlyExceptAGifBetweenFrames() {
        for (name in files) {
            val whole = mediaFixture(name)
            for (part in listOf(0.0, 0.1, 0.5, 0.75)) {
                val copy = PhotoPieces.copyPicture(whole.copyOf((whole.size * part).toInt())) ?: continue
                assertEquals("gps-moving.gif", name)
                assertFalse(location.containsMatchIn(copy.latin()))
            }
        }
    }

    @Test
    fun givesUpOnAWebpThatSaysItIsShorterThanItsOwnStart() {
        for (name in listOf("gps.webp", "gps-moving.webp")) for (says in 0..4) {
            val damaged = mediaFixture(name)
            for (i in 4..7) damaged[i] = 0
            damaged[4] = says.toByte()
            assertNull("$name $says", PhotoPieces.copyPicture(damaged))
        }
    }

    @Test(timeout = 60_000)
    fun neverHangsThrowsOrKeepsALocationInADamagedFile() {
        val random = Random(1)
        for (name in files) repeat(2000) {
            val damaged = mediaFixture(name)
            repeat(3) { damaged[random.nextInt(minOf(damaged.size, 600))] = random.nextInt().toByte() }
            PhotoPieces.isMoving(damaged)
            PhotoPieces.photoType(damaged)
            val copy = PhotoPieces.copyPicture(damaged.copyOf(damaged.size - random.nextInt(3) * random.nextInt(400)))
            if (copy != null) assertFalse(name, Regex("GPSLat|40\\.6892|TestCam").containsMatchIn(copy.latin()))
        }
    }

    @Test
    fun knowsHeicAndAvifStillAndMoving() {
        fun file(brands: String) = "\u0000\u0000\u0000${(8 + brands.length).toChar()}ftyp$brands".toByteArray(Charsets.ISO_8859_1)
        assertEquals("image/heic", PhotoPieces.photoType(file("heic\u0000\u0000\u0000\u0000mif1heic")))
        assertEquals("image/avif", PhotoPieces.photoType(file("avif\u0000\u0000\u0000\u0000mif1avif")))
        assertNull(PhotoPieces.photoType(file("isom\u0000\u0000\u0000\u0000isommp42")))
        assertNull(PhotoPieces.photoType(ByteArray(0)))
        assertFalse(PhotoPieces.isMoving(file("heic\u0000\u0000\u0000\u0000mif1heic")))
        assertTrue(PhotoPieces.isMoving(file("msf1\u0000\u0000\u0000\u0000hevcmif1")))
        assertTrue(PhotoPieces.isMoving(file("avis\u0000\u0000\u0000\u0000msf1avif")))
    }
}
