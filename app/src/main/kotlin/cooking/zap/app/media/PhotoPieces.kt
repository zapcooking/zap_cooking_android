package cooking.zap.app.media

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * Copies a JPEG, PNG, WebP or GIF without re-encoding it, keeping only the
 * pieces needed to show the picture: pixels, colour profile, rotation and
 * animation. Camera details, XMP, comments and anything after the end of the
 * picture are left out, and so is any location in them.
 *
 * The website has the same thing in `src/lib/photoPieces.ts`, and the iPhone app
 * in `PhotoLocationCleaner.swift`.
 */
object PhotoPieces {

    private val PNG_START =
        byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

    private fun isJpeg(b: ByteArray) = b.size > 2 && b.u8(0) == 0xff && b.u8(1) == 0xd8
    private fun isPng(b: ByteArray) = b.size > 8 && PNG_START.indices.all { b[it] == PNG_START[it] }
    private fun isGif(b: ByteArray) = b.text(0, 4) == "GIF8"
    private fun isWebp(b: ByteArray) = b.text(0, 4) == "RIFF" && b.text(8, 4) == "WEBP"

    /** What the file is, whatever its name or type says. */
    fun photoType(b: ByteArray): String? {
        if (isJpeg(b)) return "image/jpeg"
        if (isPng(b)) return "image/png"
        if (isGif(b)) return "image/gif"
        if (isWebp(b)) return "image/webp"
        val brands = brands(b) ?: return null
        if (Regex("avi[fs]").containsMatchIn(brands)) return "image/avif"
        return if (Regex("hei[cxms]|hev[cxms]|mif1|msf1").containsMatchIn(brands)) "image/heic" else null
    }

    /** HEIC, AVIF, MP4 and MOV list what they hold at the start. */
    private fun brands(b: ByteArray): String? =
        if (b.text(4, 4) != "ftyp") null
        else b.text(8, minOf(b.int(0, 4), 256L, b.size.toLong()).toInt() - 8)

    /** Whether it's meant to move, so redrawing it would freeze it. */
    fun isMoving(b: ByteArray): Boolean {
        if (isGif(b)) return true
        if (isWebp(b)) return b.text(12, 4) == "VP8X" && b.size > 20 && b.u8(20) and 2 != 0
        if (isPng(b)) {
            var at = 8L
            while (at + 8 <= b.size) {
                val type = b.text(at.toInt() + 4, 4)
                if (type == "IDAT") return false
                if (type == "acTL") return true
                at += 12 + b.int(at.toInt(), 4)
            }
            return false
        }
        return brands(b)?.let { Regex("msf1|hev[cx]|avis").containsMatchIn(it) } ?: false
    }

    /** The clean copy, or null if it isn't one of the four or is damaged. */
    fun copyPicture(b: ByteArray): ByteArray? = try {
        when {
            isJpeg(b) -> copyJpeg(b)
            isPng(b) -> copyPng(b)
            isGif(b) -> copyGif(b)
            isWebp(b) -> copyWebp(b)
            else -> null
        }
    } catch (_: IndexOutOfBoundsException) {
        null // Reading past the end of a damaged file.
    }

    /** Which way up the photo goes, 1 to 8, from camera details between [at] and [end]. */
    private fun orientationIn(b: ByteArray, at: Int, end: Int): Int {
        if (at + 8 > end) return 1
        val little = b.u8(at) == 0x49
        val list = at + b.int(at + 4, 4, little)
        if (list + 2 > end) return 1
        val count = b.int(list.toInt(), 2, little)
        for (i in 0 until count) {
            val entry = list + 2 + i * 12
            if (entry + 12 > end) return 1
            if (b.int(entry.toInt(), 2, little) != 0x0112L) continue
            val value = b.int(entry.toInt() + 8, 2, little).toInt()
            return if (value in 1..8) value else 1
        }
        return 1
    }

    /** Camera details with nothing in them but which way up the photo goes. */
    private fun rotationOnly(orientation: Int) = byteArrayOf(
        0x4d, 0x4d, 0, 0x2a, 0, 0, 0, 8, 0, 1,
        0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0,
    )

    private fun copyJpeg(b: ByteArray): ByteArray? {
        val intro = ByteArrayOutputStream()
        val rest = ByteArrayOutputStream(b.size)
        var orientation = 1
        var hasPixels = false
        var at = 2
        while (at + 1 < b.size) {
            if (b.u8(at) != 0xff) return null
            val marker = b.u8(at + 1)
            if (marker == 0xff) {
                at++
                continue
            }
            if (marker == 0xd9) {
                if (!hasPixels) return null
                val out = ByteArrayOutputStream(b.size + 64)
                out.write(byteArrayOf(0xff.toByte(), 0xd8.toByte()))
                intro.writeTo(out)
                if (orientation != 1) {
                    val exif = "Exif\u0000\u0000".latin() + rotationOnly(orientation)
                    out.write(byteArrayOf(0xff.toByte(), 0xe1.toByte()))
                    out.write(bytesOf(exif.size + 2L, 2))
                    out.write(exif)
                }
                rest.writeTo(out)
                out.write(byteArrayOf(0xff.toByte(), 0xd9.toByte()))
                return out.toByteArray()
            }
            val length = b.int(at + 2, 2).toInt()
            var end = at + 2 + length
            if (length < 2 || end > b.size) return null

            var keep = false
            when {
                marker in 0xc0..0xcf || marker in 0xda..0xdd -> keep = true
                marker == 0xe0 -> keep = b.text(at + 4, 5) == "JFIF\u0000"
                marker == 0xe2 -> keep = b.text(at + 4, 12) == "ICC_PROFILE\u0000"
                marker == 0xee -> keep = b.text(at + 4, 5) == "Adobe"
                marker == 0xe1 && b.text(at + 4, 6) == "Exif\u0000\u0000" ->
                    orientation = orientationIn(b, at + 10, end)
                marker !in 0xe1..0xef && marker != 0xfe -> return null
            }
            if (marker == 0xda) {
                // The pixels follow, up to the next marker that isn't part of them.
                while (end + 1 < b.size &&
                    (b.u8(end) != 0xff || b.u8(end + 1) == 0 || b.u8(end + 1) in 0xd0..0xd7)
                ) end++
                if (end + 1 >= b.size) return null
                hasPixels = true
            }
            if (keep) (if (marker == 0xe0) intro else rest).write(b, at, end - at)
            at = end
        }
        return null
    }

    private val PNG_KEEP = (
        "IHDR PLTE IDAT IEND tRNS cHRM gAMA iCCP sBIT sRGB cICP mDCV cLLI bKGD hIST pHYs sPLT " +
            "acTL fcTL fdAT"
        ).split(' ').toSet()

    private fun copyPng(b: ByteArray): ByteArray? {
        val header = ByteArrayOutputStream().apply { write(PNG_START) }
        val rest = ByteArrayOutputStream(b.size)
        var orientation = 1
        var at = 8
        while (at + 12 <= b.size) {
            val end = at + 12 + b.int(at, 4)
            if (end > b.size) return null
            val type = b.text(at + 4, 4)
            if (type == "eXIf") orientation = orientationIn(b, at + 8, end.toInt() - 4)
            if (type in PNG_KEEP) (if (type == "IHDR") header else rest).write(b, at, end.toInt() - at)
            if (type == "IEND") {
                if (orientation != 1) {
                    // Right after the header, before any pixels.
                    val chunk = "eXIf".latin() + rotationOnly(orientation)
                    header.write(bytesOf(chunk.size - 4L, 4))
                    header.write(chunk)
                    header.write(bytesOf(CRC32().apply { update(chunk) }.value, 4))
                }
                rest.writeTo(header)
                return header.toByteArray()
            }
            at = end.toInt()
        }
        return null
    }

    private fun copyWebp(b: ByteArray): ByteArray? {
        val end = b.int(4, 4, little = true) + 8
        if (end < 12 || end > b.size) return null
        val found = intArrayOf(1)
        val keep = setOf("VP8X", "ICCP", "ANIM", "ANMF", "ALPH", "VP8 ", "VP8L")
        var chunks = webpChunks(b, 12, end.toInt(), keep, found) ?: return null
        if (chunks.isEmpty()) return null
        if (chunks.text(0, 4) == "VP8X") {
            chunks[8] = (chunks.u8(8) and 0x0c.inv()).toByte() // no EXIF, no XMP
            if (found[0] != 1) {
                chunks[8] = (chunks.u8(8) or 0x08).toByte()
                val exif = rotationOnly(found[0])
                chunks += "EXIF".latin() + bytesOf(exif.size.toLong(), 4, little = true) + exif
            }
        }
        return "RIFF".latin() + bytesOf(chunks.size + 4L, 4, little = true) + "WEBP".latin() + chunks
    }

    private fun webpChunks(b: ByteArray, start: Int, end: Int, keep: Set<String>, orientation: IntArray): ByteArray? {
        val out = ByteArrayOutputStream(end - start)
        var at = start
        while (at < end) {
            val length = b.int(at + 4, 4, little = true)
            if (at + 8 + length > end) return null
            val next = at + 8 + length.toInt()
            val type = b.text(at, 4)
            if (type == "VP8X" && length < 10) return null
            if (type == "EXIF") {
                val prefix = if (b.text(at + 8, 6) == "Exif\u0000\u0000") 6 else 0
                orientation[0] = orientationIn(b, at + 8 + prefix, next)
            } else if (type == "ANMF" && type in keep) {
                // A frame: 16 bytes about it, then chunks of its own.
                if (length < 16) return null
                val inner = webpChunks(b, at + 24, next, setOf("ALPH", "VP8 ", "VP8L"), orientation)
                    ?: return null
                out.write(b, at, 4)
                out.write(bytesOf(16L + inner.size, 4, little = true))
                out.write(b, at + 8, 16)
                out.write(inner)
            } else if (type in keep) {
                out.write(b, at, next - at)
                if (length % 2 == 1L) out.write(0)
            }
            at = next + (length % 2).toInt()
        }
        return out.toByteArray()
    }

    private fun copyGif(b: ByteArray): ByteArray? {
        fun tableSize(flags: Int) = if (flags and 0x80 != 0) 3 shl ((flags and 7) + 1) else 0

        /** The end of a run of data blocks, each with its length in front. */
        fun blocksEnd(from: Int): Int? {
            var at = from
            while (at < b.size) {
                if (b.u8(at) == 0) return at + 1
                at += 1 + b.u8(at)
            }
            return null
        }

        var at = 13 + tableSize(b.u8(10))
        if (at >= b.size) return null
        val out = ByteArrayOutputStream(b.size)
        out.write(b, 0, at)
        while (at < b.size && b.u8(at) != 0x3b) {
            if (b.u8(at) == 0) {
                at++ // Some encoders leave a stray zero between blocks.
                continue
            }
            val isImage = b.u8(at) == 0x2c
            if (!isImage && b.u8(at) != 0x21) return null
            val end = blocksEnd(if (isImage) at + 11 + tableSize(b.u8(at + 9)) else at + 2) ?: return null
            val kind = b.u8(at + 1)
            val app = if (b.u8(at + 2) == 11) b.text(at + 3, 11) else ""
            // Timing, text drawn on the picture, looping and colour. Not comments or XMP.
            val isNeeded = kind == 0xf9 || kind == 0x01 ||
                (kind == 0xff && app in setOf("NETSCAPE2.0", "ANIMEXTS1.0", "ICCRGBG1012"))
            if (isImage || isNeeded) out.write(b, at, end - at)
            at = end
        }
        // Players accept a GIF that stops without its last byte.
        out.write(0x3b)
        return out.toByteArray()
    }
}

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xff

/** Up to [count] bytes as text, fewer if the file ends first. */
internal fun ByteArray.text(at: Int, count: Int): String {
    if (count <= 0 || at < 0 || at >= size) return ""
    return String(this, at, minOf(count, size - at), Charsets.ISO_8859_1)
}

/** A whole number of up to four bytes. */
internal fun ByteArray.int(at: Int, count: Int, little: Boolean = false): Long {
    var value = 0L
    for (i in 0 until count) value = value shl 8 or u8(if (little) at + count - 1 - i else at + i).toLong()
    return value
}

private fun bytesOf(value: Long, count: Int, little: Boolean = false): ByteArray {
    val out = ByteArray(count) { (value shr (8 * it)).toByte() }
    return if (little) out else out.reversedArray()
}

internal fun String.latin(): ByteArray = toByteArray(Charsets.ISO_8859_1)
