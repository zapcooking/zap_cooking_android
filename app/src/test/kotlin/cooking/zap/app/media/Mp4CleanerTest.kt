package cooking.zap.app.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

/**
 * The website's `cleanMp4.test.ts`, with the same files. gps-track.mov has the
 * location in its metadata and in a timed metadata track, the way an iPhone writes
 * it. plain.mp4 has none.
 */
class Mp4CleanerTest {
    private val mov = mediaFixture("gps-track.mov")
    private val mp4 = mediaFixture("plain.mp4")
    private val place = latin("+40.6892-074.0445/")

    private fun clean(b: ByteArray) = b.copyOf().also { Mp4Cleaner.clean(it) }
    private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun zeros(n: Int) = ByteArray(n)
    private fun u16(n: Int) = byteArrayOf((n shr 8).toByte(), n.toByte())
    private fun u32(vararg all: Int) = ByteBuffer.allocate(4 * all.size).also { b -> all.forEach { b.putInt(it) } }.array()
    private fun box(type: String, body: ByteArray) = u32(8 + body.size) + latin(type) + body
    private fun ByteArray.u32At(at: Int) = ByteBuffer.wrap(this).getInt(at)
    private fun handlers(b: ByteArray) =
        Regex("hdlr.{8}(vide|soun|meta)", RegexOption.DOT_MATCHES_ALL).findAll(b.latin()).map { it.groupValues[1] }.toList()

    private fun refused(b: ByteArray) = try {
        clean(b)
        fail("should have been refused")
    } catch (_: Mp4Cleaner.Uncleanable) {
    }

    /** Add boxes to the end of `moov` (last in the file, so no offset changes). */
    private fun inMovie(source: ByteArray, extra: ByteArray): ByteArray {
        val at = source.latin().lastIndexOf("moov") - 4
        val size = source.u32At(at)
        assertEquals(source.size, at + size)
        return (source + extra).also { ByteBuffer.wrap(it).putInt(at, size + extra.size) }
    }

    @Test
    fun takesTheLocationAndItsTrackOutOfAMov() {
        assertTrue("+40.6892-074.0445" in mov.latin())
        assertTrue("meta" in handlers(mov))
        val out = clean(mov)
        assertFalse(Regex("40\\.6892|074\\.0445|ISO6709|quicktime\\.location").containsMatchIn(out.latin()))
        assertEquals(listOf("vide"), handlers(out))
        assertEquals(mov.size, out.size)
        assertArrayEquals(out, clean(out))
    }

    @Test
    fun leavesThePictureDataAlone() {
        val out = clean(mp4)
        // Its size is in the eight bytes after the name.
        val box = mp4.latin().indexOf("mdat") - 4
        assertEquals(1, mp4.u32At(box))
        val at = box + 16
        val end = box + mp4.u32At(box + 12)
        assertTrue(end - at > 100)
        assertArrayEquals(mp4.copyOfRange(at, end), out.copyOfRange(at, end))
    }

    @Test
    fun removesALocationHoweverItIsStored() {
        val ways = mapOf(
            "xyz" to box("udta", box("\u00a9xyz", byteArrayOf(0, 18, 0x15, 0xc7.toByte()) + place)),
            "loci" to box("udta", box("loci", zeros(4) + latin("home") + zeros(1) + place)),
            "XMP" to box("uuid", ByteArray(16) { 7 } + latin("<exif:GPSLatitude>40,41N")),
            "free" to box("free", place),
        )
        for ((name, extra) in ways) {
            val dirty = inMovie(mp4, extra)
            val out = clean(dirty)
            assertEquals(name, dirty.size, out.size)
            assertFalse(name, Regex("40\\.6892|GPSLatitude|loci|\u00a9xyz|40,41N|home").containsMatchIn(out.latin()))
        }
        for (type in listOf("gps0", "mdat", "wide")) {
            assertFalse(type, "40.6892" in clean(mp4 + box(type, place)).latin())
        }
    }

    /** plain.mp4 with a box added inside the first box at this path. */
    private fun inside(path: List<String>, extra: ByteArray): ByteArray {
        var at = 0
        var end = mp4.size
        val open = mutableListOf<Int>()
        for (type in path) {
            // A size of 1 means the real one follows the type.
            while (String(mp4, at + 4, 4, Charsets.ISO_8859_1) != type) {
                at += if (mp4.u32At(at) == 1) mp4.u32At(at + 12) else mp4.u32At(at)
            }
            open += at
            end = at + mp4.u32At(at)
            at += 8
        }
        val out = mp4.copyOf(end) + extra + mp4.copyOfRange(end, mp4.size)
        for (box in open) ByteBuffer.wrap(out).putInt(box, out.u32At(box) + extra.size)
        return out
    }

    @Test
    fun removesBoxesItDoesNotKnowAtEveryLevel() {
        for (path in listOf(
            "moov", "moov trak", "moov trak mdia", "moov trak mdia minf",
            "moov trak mdia minf stbl", "moov trak mdia minf dinf",
        )) for (type in listOf("gps ", "udta", "wide")) {
            val dirty = inside(path.split(' '), box(type, place))
            val out = clean(dirty)
            assertTrue("40.6892" in dirty.latin())
            assertFalse("$type in $path", "40.6892" in out.latin())
            assertEquals(dirty.size, out.size)
        }
    }

    @Test
    fun keepsATrackLinkOnlyIfItListsTracks() {
        fun link(body: ByteArray) = inside(listOf("moov", "trak"), box("tref", box("gps ", body)))
        assertFalse("40.6892" in clean(link(place + zeros(2))).latin())
        assertTrue("gps " in clean(link(u32(1))).latin())
    }

    private class Sound(
        val type: String = "sowt",
        /** What the size table says. */
        val size: Int,
        val count: Int,
        val version: Int = 0,
        val channels: Int = 2,
        val more: ByteArray = ByteArray(0),
    )

    private val sound = ByteArray(48) { (it + 1).toByte() }

    /** plain.mp4 with a sound track, its 48 bytes followed by a location. */
    private fun withSound(s: Sound): ByteArray {
        val moov = mp4.latin().lastIndexOf("moov") - 4
        val description = box(
            s.type,
            zeros(6) + u16(1) + u16(s.version) + zeros(6) +
                u16(s.channels) + u16(16) + zeros(4) + u16(48000) + zeros(2) + s.more,
        )
        fun one(type: String, vararg body: Int) = box(type, zeros(4) + u32(1) + u32(*body))
        val tables = box("stsd", zeros(4) + u32(1) + description) +
            one("stts", s.count, 1) +
            one("stsc", 1, s.count, 1) +
            box("stsz", zeros(4) + u32(s.size, s.count)) +
            one("stco", moov + 8)
        val track = box(
            "trak",
            box("tkhd", byteArrayOf(0, 0, 0, 7) + zeros(8) + u32(9) + zeros(68)) +
                box(
                    "mdia",
                    box("mdhd", zeros(12) + u32(48000, s.count) + zeros(4)) +
                        box("hdlr", zeros(8) + latin("soun") + zeros(13)) +
                        box("minf", box("stbl", tables)),
                ),
        )
        val media = box("mdat", sound + place)
        return inMovie(mp4.copyOf(moov) + media + mp4.copyOfRange(moov, mp4.size), track)
    }

    private fun v1(perPacket: Int, perFrame: Int) = u32(perPacket, 2, perFrame, 2)

    @Test
    fun keepsAllOfTheSoundAndClearsWhatIsAfterIt() {
        val at = mp4.latin().lastIndexOf("moov") + 4
        for (s in listOf(
            Sound(size = 4, count = 12),
            Sound(size = 1, count = 12),
            Sound(type = "alaw", channels = 1, size = 1, count = 48),
            Sound(size = 1, count = 12, version = 1, more = v1(1, 4)),
            Sound(type = "ima4", size = 1, count = 128, version = 1, more = v1(64, 24)),
            Sound(type = "lpcm", size = 4, count = 12, version = 2, more = zeros(28) + u32(4, 1)),
            Sound(type = "ipcm", size = 4, count = 12),
        )) {
            val name = "${s.type} ${s.size} v${s.version}"
            val dirty = withSound(s)
            val out = clean(dirty)
            assertTrue(name, "40.6892" in dirty.latin())
            assertFalse(name, "40.6892" in out.latin())
            assertArrayEquals(name, sound, out.copyOfRange(at, at + 48))
        }
    }

    @Test
    fun refusesSoundWhoseSizeIsUnclear() {
        refused(withSound(Sound(type = "abcd", size = 1, count = 48)))
        refused(withSound(Sound(size = 3, count = 16)))
        refused(withSound(Sound(type = "ima4", size = 1, count = 100, version = 1, more = v1(64, 24))))
    }

    @Test
    fun refusesWhatItCannotReadInFull() {
        for (part in listOf(0.0, 0.1, 0.4, 0.7, 0.95)) refused(mov.copyOf((mov.size * part).toInt()))
        refused(mp4.copyOf(mp4.size - 1))
        refused(mp4 + box("moof", zeros(0)))
        val webm = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 1, 0, 0, 0, 0, 0, 0, 0x1f)
        refused(webm)
        assertFalse(Mp4Cleaner.looksLikeMp4(webm))
        assertTrue(Mp4Cleaner.looksLikeMp4(mp4) && Mp4Cleaner.looksLikeMp4(mov))
    }

    @Test
    fun refusesALocationStillThereAfterCleaning() {
        // Inside the picture data, where nothing can be removed safely.
        refused(mp4.copyOf().also { latin("\$GPGGA").copyInto(it, mp4.latin().indexOf("mdat") + 40) })
        // Written coordinates too, which a damaged file can pass off as picture data.
        refused(mp4.copyOf().also { place.copyInto(it, mp4.latin().indexOf("mdat") + 40) })
        // In the picture's description: players need it, so it isn't taken apart.
        refused(mp4.copyOf().also { place.copyInto(it, mp4.latin().indexOf("stsd") + 24) })
    }

    @Test(timeout = 120_000)
    fun neverAnEndlessOrWildReadOnRandomDamage() {
        val random = Random(1)
        repeat(20_000) {
            val b = mov.copyOf()
            repeat(4) { b[random.nextInt(b.size)] = random.nextInt().toByte() }
            try {
                assertFalse("+40.6892-074.0445" in clean(b).latin())
            } catch (_: Mp4Cleaner.Uncleanable) {
            }
        }
    }
}
