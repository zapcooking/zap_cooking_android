package cooking.zap.app.media

/**
 * Takes the location (and everything else that isn't picture or sound) out of an
 * MP4 or MOV, without re-encoding. The same as `src/lib/video/cleanMp4.ts` on the
 * website.
 *
 * Nothing is moved: what goes is overwritten with zeros and, where it was a box,
 * renamed to `free`, which players skip. So every offset in the file still holds,
 * and length and quality can't change.
 *
 * - removed: `udta`, `meta` and `uuid` boxes at any level (Android `©xyz`, 3GPP
 *   `loci`, Apple `com.apple.quicktime.location.*`, XMP); every track that isn't
 *   video or sound, with its samples (GPS is recorded as timed metadata,
 *   sometimes as subtitles); every box we don't know, at any level; leftover bytes
 *   no remaining track uses
 * - refused: anything this can't read in full or can't account for, fragmented
 *   files, and files where the check afterwards still finds a location
 *
 * Not covered: data a camera hides inside the encoded picture or sound itself.
 */
object Mp4Cleaner {

    class Uncleanable(why: String) : Exception(why)

    private class Box(val type: String, val start: Int, /** Where its contents start. */ val body: Int, val end: Int)

    private class Span(val start: Long, val end: Long)

    private class Track(val box: Box, val id: Long, val handler: String, val samples: List<Span>)

    private fun fail(why: String): Nothing = throw Uncleanable(why)

    private fun names(list: String) = list.split(' ').toSet()

    /**
     * What stays, by the box it's in ("" is the file itself). Everything else goes:
     * any box can hold a location, so one we don't know can't be left in.
     */
    private val KEPT_BOXES = mapOf(
        "" to names("ftyp moov mdat"),
        "moov" to names("mvhd iods trak"),
        "trak" to names("tkhd tapt edts tref mdia"),
        "tapt" to names("clef prof enof"),
        "edts" to names("elst"),
        "mdia" to names("mdhd hdlr elng minf"),
        "minf" to names("vmhd smhd hdlr dinf stbl"),
        "dinf" to names("dref"),
        "stbl" to names(
            "stsd stts ctts cslg stss stps stsz stsc stco co64 sdtp sbgp sgpd csgp subs saiz saio padb stdp",
        ),
    )
    private val KEPT_TRACKS = setOf("vide", "soun")

    /** Is this an MP4 or MOV at all? (Not whether it's a good one.) */
    fun looksLikeMp4(b: ByteArray): Boolean =
        b.text(4, 4) in setOf("ftyp", "moov", "mdat", "wide", "free", "skip", "pnot")

    /**
     * Cleans [bytes] in place: a second copy of a long video could run the phone
     * out of memory. Throws [Uncleanable] rather than let one through, and then
     * [bytes] may be half cleaned and is no use.
     */
    fun clean(bytes: ByteArray) {
        val file = Reader(bytes)
        try {
            val top = file.boxes(0, bytes.size)
            if (top.any { it.type == "moof" }) fail("fragmented")
            val moov = top.filter { it.type == "moov" }.singleOrNull() ?: fail("needs one moov")
            val media = top.filter { it.type == "mdat" }
            val tracks = file.boxes(moov.body, moov.end).filter { it.type == "trak" }.map { readTrack(file, it) }
            val (kept, unwanted) = tracks.partition { it.handler in KEPT_TRACKS }
            if (kept.none { it.handler == "vide" }) fail("no picture")

            val used = joined(kept.flatMap { it.samples })
            if (!used.all { within(it, media) }) fail("samples outside the media data")
            val unwantedSamples = joined(unwanted.flatMap { it.samples })
            if (!unwantedSamples.all { within(it, media) }) fail("samples outside the media data")
            for (span in unwantedSamples) {
                if (used.any { span.start < it.end && it.start < span.end }) fail("tracks share data")
                bytes.fill(0, span.start.toInt(), span.end.toInt())
            }
            for (box in media) for (gap in gaps(box, used)) bytes.fill(0, gap.start.toInt(), gap.end.toInt())

            for (track in unwanted) file.blank(track.box)
            // Listed first: blanking a box changes what the walk would find inside it.
            val found = mutableListOf<Pair<Box, Boolean>>()
            walk(file, kept.map { it.id }.toSet()) { box, keep -> found += box to keep }
            for ((box, keep) in found) if (!keep) file.blank(box)
            check(file)
        } catch (e: IndexOutOfBoundsException) {
            fail("damaged: $e") // Reading past the end.
        }
    }

    private class Reader(val bytes: ByteArray) {
        fun type(at: Int): String = if (at + 4 <= bytes.size) bytes.text(at, 4) else fail("cut short")
        fun u16(at: Int): Int = bytes.int(at, 2).toInt()
        fun u32(at: Int): Long = bytes.int(at, 4)

        fun u64(at: Int): Long {
            val high = u32(at)
            return if (high < 1L shl 21) high shl 32 or u32(at + 4) else fail("size out of range")
        }

        /** The boxes between two offsets, which they must fill exactly. */
        fun boxes(from: Int, to: Int): List<Box> {
            val found = mutableListOf<Box>()
            var at = from
            while (at < to) {
                // QuickTime ends some lists with four zero bytes.
                if (to - at < 8) {
                    if ((at until to).all { bytes[it] == 0.toByte() }) break
                    fail("cut short")
                }
                val type = type(at + 4)
                var size = u32(at)
                var body = at + 8
                if (size == 1L) {
                    if (to - at < 16) fail("cut short")
                    size = u64(at + 8)
                    body = at + 16
                } else if (size == 0L) {
                    size = (to - at).toLong()
                }
                if (size < body - at || at + size > to) fail("bad size for $type")
                val end = at + size.toInt()
                found += Box(type, at, body, end)
                at = end
            }
            return found
        }

        fun blank(box: Box) {
            "free".latin().copyInto(bytes, box.start + 4)
            bytes.fill(0, box.body, box.end)
        }

        /** How many entries a table has, after its version/flags word. They start 8 bytes in. */
        fun count(box: Box, width: Int): Int {
            if (box.end - box.body < 8) fail("short table")
            val count = u32(box.body + 4)
            if (box.body + 8 + count * width > box.end) fail("short table")
            return count.toInt()
        }
    }

    private fun List<Box>.child(type: String): Box? = firstOrNull { it.type == type }
    private fun List<Box>.need(type: String): Box = child(type) ?: fail("no $type")

    private fun readTrack(file: Reader, box: Box): Track {
        val inTrack = file.boxes(box.body, box.end)
        val tkhd = inTrack.need("tkhd")
        val mdia = inTrack.need("mdia")
        val inMedia = file.boxes(mdia.body, mdia.end)
        val hdlr = inMedia.need("hdlr")
        if (hdlr.end - hdlr.body < 12) fail("short hdlr")
        val minf = inMedia.need("minf")
        val stbl = file.boxes(minf.body, minf.end).need("stbl")
        val long = tkhd.end > tkhd.body && file.bytes[tkhd.body] == 1.toByte()
        if (tkhd.end - tkhd.body < (if (long) 96 else 84)) fail("short tkhd")
        val handler = file.type(hdlr.body + 8)
        return Track(
            box = box,
            id = file.u32(tkhd.body + if (long) 20 else 12),
            handler = handler,
            samples = samplesOf(file, file.boxes(stbl.body, stbl.end), handler),
        )
    }

    /** Uncompressed sound, with the bits per channel where the type settles it. */
    private val PCM = mapOf(
        "raw " to null, "twos" to null, "sowt" to null, "lpcm" to null,
        "in24" to 24, "in32" to 32, "fl32" to 32, "fl64" to 64, "ulaw" to 8, "alaw" to 8,
    )

    /**
     * The bytes a run of [count] sound samples takes, when the size table gives one
     * size for all ([same]). QuickTime often writes 1 there, whatever the real size
     * is, and puts that in the sound's description. Guessing wrong would leave other
     * data in or cut the sound, so if the two don't add up the file is refused.
     */
    private fun soundBytes(file: Reader, entries: List<Box>, same: Long, description: Long, count: Long): Long {
        val entry = entries.getOrNull((description - 1).coerceIn(-1, Int.MAX_VALUE.toLong()).toInt())
            ?: fail("no such sound description")
        val room = entry.end - entry.body
        val version = file.u16(entry.body + 8)
        val pcm = entry.type in PCM
        var frames = 1L
        var bytes = 0L
        if (version == 2 && room >= 64) {
            bytes = file.u32(entry.body + 56)
            frames = file.u32(entry.body + 60)
        } else if (version == 1 && room >= 44) {
            frames = file.u32(entry.body + 28)
            bytes = file.u32(entry.body + 36)
        }
        var whole = true
        if (pcm && version < 2 && (frames == 0L || bytes == 0L)) {
            frames = 1
            val bits = file.u16(entry.body + 16).toLong() * (PCM[entry.type] ?: file.u16(entry.body + 18))
            whole = bits % 8 == 0L
            bytes = bits / 8
        }
        val described = frames > 0 && bytes > 0 && whole
        if (same != 1L && (!pcm || !described)) return count * same
        if (!described || (same != 1L && same * frames != bytes) || count % frames != 0L) {
            fail("sound of unknown size")
        }
        return count / frames * bytes
    }

    /** Where a track's samples are in the file. */
    private fun samplesOf(file: Reader, tables: List<Box>, handler: String): List<Span> {
        val stsz = tables.need("stsz")
        if (stsz.end - stsz.body < 12) fail("short stsz")
        val same = file.u32(stsz.body + 4)
        val count = file.u32(stsz.body + 8)
        if (same == 0L && stsz.body + 12 + count * 4 > stsz.end) fail("short stsz")
        val sounds = if (handler == "soun" && same != 0L && count != 0L) {
            val stsd = tables.need("stsd")
            file.boxes(stsd.body + 8, stsd.end)
        } else null

        val co64 = tables.child("co64")
        val chunkTable = co64 ?: tables.child("stco") ?: fail("missing table")
        val chunks = file.count(chunkTable, if (co64 != null) 8 else 4)
        val runTable = tables.child("stsc") ?: fail("missing table")
        val runs = file.count(runTable, 12)
        fun runAt(run: Int) = runTable.body + 8 + run * 12

        val samples = mutableListOf<Span>()
        var sample = 0L
        for (run in 0 until runs) {
            val first = file.u32(runAt(run))
            val perChunk = file.u32(runAt(run) + 4)
            val next = if (run + 1 < runs) file.u32(runAt(run + 1)) else chunks + 1L
            if (first == 0L || next < first || next > chunks + 1L) fail("bad stsc")
            var chunk = first
            while (chunk < next && sample < count) {
                val at = chunkTable.body + 8 + (chunk - 1).toInt() * (if (co64 != null) 8 else 4)
                val start = if (co64 != null) file.u64(at) else file.u32(at)
                var end = start
                val here = minOf(perChunk, count - sample)
                if (sounds != null) {
                    end += soundBytes(file, sounds, same, file.u32(runAt(run) + 8), here)
                } else if (same != 0L) {
                    end += here * same
                } else {
                    for (n in sample until sample + here) end += file.u32(stsz.body + 12 + n.toInt() * 4)
                }
                sample += here
                samples += Span(start, end)
                chunk++
            }
        }
        if (sample != count) fail("samples missing")
        return samples
    }

    /** Sorted, with overlaps and neighbours joined. */
    private fun joined(spans: List<Span>): List<Span> {
        val out = mutableListOf<Span>()
        for (span in spans.sortedBy { it.start }) {
            val last = out.lastOrNull()
            if (last != null && span.start <= last.end) {
                out[out.lastIndex] = Span(last.start, maxOf(last.end, span.end))
            } else if (span.end > span.start) {
                out += span
            }
        }
        return out
    }

    private fun within(span: Span, boxes: List<Box>) = boxes.any { span.start >= it.body && span.end <= it.end }

    /** What's between [spans] inside a box. */
    private fun gaps(box: Box, spans: List<Span>): List<Span> {
        val out = mutableListOf<Span>()
        var at = box.body.toLong()
        for (span in spans) {
            if (span.end <= box.body || span.start >= box.end) continue
            if (span.start > at) out += Span(at, span.start)
            at = maxOf(at, span.end)
        }
        if (at < box.end) out += Span(at, box.end.toLong())
        return out
    }

    /** Every box, at any level we look into, and whether it may stay. */
    private fun walk(
        file: Reader,
        tracks: Set<Long>,
        parent: String = "",
        boxes: List<Box> = file.boxes(0, file.bytes.size),
        visit: (Box, Boolean) -> Unit,
    ) {
        for (box in boxes) {
            // In `tref` the type says what the link is for. It may only list tracks.
            val keep = if (parent == "tref") linksOnly(file, box, tracks) else box.type in KEPT_BOXES[parent].orEmpty()
            visit(box, keep)
            if (keep && parent != "tref" && (box.type in KEPT_BOXES || box.type == "tref")) {
                walk(file, tracks, box.type, file.boxes(box.body, box.end), visit)
            }
        }
    }

    private fun linksOnly(file: Reader, link: Box, tracks: Set<Long>): Boolean =
        (link.end - link.body) % 4 == 0 &&
            (link.body until link.end step 4).all { file.u32(it) in tracks }

    private fun isEmpty(b: ByteArray, start: Int, end: Int) = (start until end).all { b[it] == 0.toByte() }

    /** Text that only a location would put in a video. Looked for everywhere. */
    private val LOCATION_TEXT = listOf(
        "com.apple.quicktime.location", "GPSLatitude", "GPSLongitude", "GPSCoordinates",
        "\$GPGGA", "\$GPRMC", "\$GNGGA", "\$GNRMC",
    ).map { it.latin() }

    /** Coordinates as phones write them: +40.6892-074.0445. Too long to turn up by chance in picture data. */
    private val COORDINATES = Regex("""[+-]\d{2,6}\.\d{2,}[+-]\d{3,7}\.\d{2,}""")

    /** Too short to look for inside picture data: they turn up by chance. */
    private val LOCATION_CODES = listOf("\u00a9xyz", "loci", "GPS5", "GPS9", "GPSU")

    private fun contains(b: ByteArray, text: ByteArray): Boolean {
        val first = text[0]
        for (at in 0..b.size - text.size) {
            if (b[at] == first && text.indices.all { b[at + it] == text[it] }) return true
        }
        return false
    }

    /** A plain loop: `any` makes an object for every byte, and a video has millions. */
    private fun containsCoordinates(b: ByteArray): Boolean {
        for (at in 0..b.size - 13) {
            if ((b[at] == '+'.code.toByte() || b[at] == '-'.code.toByte()) &&
                b[at + 1] in DIGITS && b[at + 2] in DIGITS &&
                COORDINATES.matchesAt(b.text(at, 40), 0)
            ) {
                return true
            }
        }
        return false
    }

    private val DIGITS = '0'.code.toByte()..'9'.code.toByte()

    /** Read the cleaned file from scratch and refuse it if anything is left. */
    private fun check(file: Reader) {
        val b = file.bytes
        val top = file.boxes(0, b.size)
        val media = top.filter { it.type == "mdat" }
        val moov = top.need("moov")
        val tracks = file.boxes(moov.body, moov.end).filter { it.type == "trak" }.map { readTrack(file, it) }
        if (tracks.any { it.handler !in KEPT_TRACKS }) fail("a data track is still there")
        walk(file, tracks.map { it.id }.toSet()) { box, keep ->
            if (box.type == "free" || box.type == "skip") {
                if (!isEmpty(b, box.body, box.end)) fail("free space is not empty")
            } else if (!keep) {
                fail("${box.type} is still there")
            }
        }
        val used = joined(tracks.flatMap { it.samples })
        for (box in media) {
            if (!gaps(box, used).all { isEmpty(b, it.start.toInt(), it.end.toInt()) }) fail("media data no track uses")
        }
        for (text in LOCATION_TEXT) if (contains(b, text)) fail("found a location")
        if (containsCoordinates(b)) fail("found coordinates")
        var at = 0
        for ((start, end) in media.map { it.start to it.end } + (b.size to 0)) {
            val headers = b.text(at, start - at)
            for (code in LOCATION_CODES) if (code in headers) fail("found $code")
            at = end
        }
    }
}
