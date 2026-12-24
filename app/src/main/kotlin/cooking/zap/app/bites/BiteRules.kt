package cooking.zap.app.bites

import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import kotlin.math.floor
import kotlin.math.min

/**
 * Which clips belong in Bites, and which copy of a clip counts. The rules for web, Android
 * and iPhone are `docs/bites-contract.md` in zapcooking/frontend; this follows the website's
 * `src/lib/bites/rules.ts`.
 */
object BiteRules {
    /** A clip needs one of these. `food`, `foodie` and `chef` alone never qualify. */
    val COOKING_TAGS = words(
        "foodstr zapcooking cookstr cooking homecooking homecook recipe recipes baking breadbaking " +
            "sourdough bbq grilling mealprep fermentation cookingtips cookingvideo"
    )
    private val COOKING = COOKING_TAGS.toSet()
    private val OFF_TOPIC_TAGS = words(
        "comedy funny meme memes memestr goblin ufc sports localsports news newspaper media politics"
    ).toSet()
    private val ADULT_TAGS = words(
        "nsfw porn gayporn sex nude nudity xxx hentai anal blowjob cum cumshot fellatio pussy tits breasts"
    ).toSet()
    /** Short on purpose: "chicken breasts" in a title is fine. */
    private val ADULT_WORDS = words("nsfw porn xxx hentai blowjob cumshot").toSet()

    private const val MAX_TAGS = 15
    private const val MAX_SECONDS = 60
    const val MAX_FUTURE_SECONDS = 10 * 60
    /** Crop a clip to fill the screen only if at least this much of the picture still shows. */
    private const val MIN_SHOWN = 0.85f

    private fun words(list: String) = list.split(' ')

    enum class LeftOut { KIND, NO_VIDEO, NO_COOKING_TAG, OFF_TOPIC, ADULT, TOO_MANY_TAGS, TOO_LONG, FUTURE, HIDDEN }

    fun isClipKind(kind: Int?): Boolean = kind == Nip71.KIND_VIDEO_VERTICAL || kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO

    /** Why a clip is left out of Bites, or null if it belongs. Doesn't check the signature. */
    fun whyNot(event: NostrEvent, now: Long, hidden: HiddenBites): LeftOut? {
        if (!isClipKind(event.kind)) return LeftOut.KIND
        val video = BiteVideo.of(event) ?: return LeftOut.NO_VIDEO

        val tags = event.tags.filter { it.firstOrNull() == "t" && !it.getOrNull(1).isNullOrEmpty() }
            .mapTo(HashSet()) { it[1].trim().lowercase() }
        if (tags.none { it in COOKING }) return LeftOut.NO_COOKING_TAG
        if (tags.any { it in OFF_TOPIC_TAGS }) return LeftOut.OFF_TOPIC

        val title = event.tags.firstOrNull { it.firstOrNull() == "title" }?.getOrNull(1).orEmpty()
        val text = "$title ${event.content}".lowercase().split(NOT_LETTERS)
        if (hasWarning(event) || tags.any { it in ADULT_TAGS } || text.any { it in ADULT_WORDS }) return LeftOut.ADULT

        if (tags.size > MAX_TAGS) return LeftOut.TOO_MANY_TAGS
        if (video.seconds != null && tooLong(video.seconds)) return LeftOut.TOO_LONG
        if (event.created_at > now + MAX_FUTURE_SECONDS) return LeftOut.FUTURE
        return if (hidden.has(event)) LeftOut.HIDDEN else null
    }

    /** Also for a clip whose length is only known once it loads. */
    fun tooLong(seconds: Double): Boolean = floor(seconds + 0.5) > MAX_SECONDS

    /** The same limit for the length a player reports. Zero or less: it doesn't know. */
    fun tooLongMs(durationMs: Long): Boolean = durationMs > 0 && tooLong(durationMs / 1000.0)

    fun hasWarning(event: NostrEvent): Boolean = event.tags.any { it.firstOrNull() == "content-warning" }

    /** What identifies a clip across versions: its address, or its id for kind 22. */
    fun clipKey(event: NostrEvent): String =
        if (event.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO) "${event.kind}:${event.pubkey}:${Nip71.dTagOf(event)}"
        else event.id

    /** The title, unless the caption already starts with it: ours is its first line. */
    fun titleToShow(title: String?, caption: String): String {
        val shown = title?.trim().orEmpty()
        return if (caption.trim().startsWith(shown)) "" else shown
    }

    /** Whether to crop the clip to fill the frame, instead of showing all of it with bars. */
    fun fillsFrame(clipWidth: Int, clipHeight: Int, frameWidth: Int, frameHeight: Int): Boolean {
        if (clipWidth <= 0 || clipHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) return false
        val ratio = (clipWidth.toFloat() / clipHeight) / (frameWidth.toFloat() / frameHeight)
        return min(ratio, 1 / ratio) >= MIN_SHOWN
    }

    /** The address of the recipe a clip links. Other `a` tags (diVine's series) mean something else. */
    fun linkedRecipe(event: NostrEvent): Nip71.Coordinate? {
        val address = event.tags.firstOrNull { it.firstOrNull() == "a" && it.getOrNull(1)?.startsWith("30023:") == true }
            ?.get(1) ?: return null
        val (kind, author, dTag) = address.split(":", limit = 3).takeIf { it.size == 3 } ?: return null
        if (!HEX_64.matches(author) || dTag.isEmpty()) return null
        return Nip71.Coordinate(kind.toInt(), author, dTag)
    }

    val newestFirst: Comparator<NostrEvent> = compareByDescending<NostrEvent> { it.created_at }.thenBy { it.id }

    fun isSameVideo(a: NostrEvent, b: NostrEvent): Boolean {
        val keys = sameVideoKeys(a)
        return sameVideoKeys(b).any { it in keys }
    }

    /** One entry per video per creator (a 34236 copy beats a 22), newest first. */
    fun withoutRepeats(events: List<NostrEvent>): List<NostrEvent> {
        val seen = HashSet<String>()
        return events.sortedWith(compareByDescending<NostrEvent> { it.kind }.then(newestFirst))
            .filter { event ->
                val keys = sameVideoKeys(event)
                keys.none { it in seen }.also { new -> if (new) seen += keys }
            }
            .sortedWith(newestFirst)
    }

    /** Whether this deletion request takes this version down. */
    fun isDeletedBy(deletion: NostrEvent, event: NostrEvent): Boolean {
        if (deletion.kind != 5 || deletion.pubkey != event.pubkey) return false
        return deletion.tags.any {
            when (it.firstOrNull()) {
                "e" -> it.getOrNull(1) == event.id
                "a" -> event.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO && it.getOrNull(1) == clipKey(event) &&
                    deletion.created_at >= event.created_at
                else -> false
            }
        }
    }

    /**
     * Whether this request, one of the cook's own, names what a link points at: a clip's address
     * or its id. For when the clip itself can't be found any more.
     */
    fun names(deletion: NostrEvent, link: String): Boolean = deletion.kind == 5 && deletion.tags.any {
        it.getOrNull(1) == link &&
            (it[0] == "e" || (it[0] == "a" && link.split(":", limit = 3).getOrNull(1) == deletion.pubkey))
    }

    /**
     * What marks two events of one creator as the same video: file hash, or URL. A deletion
     * goes by this, so only the video's own `imeta` counts: a logo or cover shared by two
     * clips doesn't make them one.
     */
    private fun sameVideoKeys(event: NostrEvent): List<String> {
        val files = event.tags.filter { it.firstOrNull() == "imeta" }
            .map { tag -> tag to BiteVideo.variants(listOf(tag)) }
            .filter { it.second.isNotEmpty() }
        val videos = files.filter { (_, variants) ->
            variants.any { it.isHls || it.mime.startsWith("video/", ignoreCase = true) }
        }
        // None says it's a video: go by the one that plays.
        return videos.ifEmpty { files.take(1) }.flatMap { (tag, variants) ->
            tag.filter { it.startsWith("x ") }.map { it.drop(2).trim().lowercase() }.filter(::isFileHash) +
                variants.map { it.url }
        }.map { "${event.pubkey} $it" }
    }

    /** Not a blank, a word, one character repeated, or the hash of an empty file. */
    private fun isFileHash(x: String) =
        HEX_64_LOWER.matches(x) && x.any { it != x[0] } && !x.startsWith("e3b0c44298fc1c149afbf4c8996fb924")

    private val NOT_LETTERS = Regex("[^a-z]+")
    private val HEX_64 = Regex("[0-9a-fA-F]{64}")
    private val HEX_64_LOWER = Regex("[0-9a-f]{64}")
}

/** What a clip's event says about its video. */
data class BiteVideo(
    /** Best first. */
    val variants: List<Variant>,
    val poster: String?,
    val width: Int,
    val height: Int,
    val seconds: Double?,
) {
    /** [mime] is guessed from the address when the event doesn't say. */
    data class Variant(val url: String, val mime: String) {
        val isHls: Boolean
            get() = mime.equals("application/x-mpegurl", ignoreCase = true) ||
                mime.equals("application/vnd.apple.mpegurl", ignoreCase = true)

        internal val rank: Int
            get() = when {
                isHls -> 2
                mime.startsWith("video/mp4", ignoreCase = true) || mime.startsWith("video/quicktime", ignoreCase = true) -> 0
                mime.startsWith("video/", ignoreCase = true) -> 1
                else -> 3
            }
    }

    companion object {
        /** Null when there's no `https` address that could be a video. */
        fun of(event: NostrEvent): BiteVideo? {
            val variants = variants(event.tags).ifEmpty { return null }
            val files = event.tags.mapNotNull(::slots)
            // The length and picture go with the first file, also when it can't be played.
            val main = files.flatMap(::allVariants).sortedBy { it.rank }.first().url
            val file = files.firstOrNull { it["url"] == main }
            val tag = event.tags.firstOrNull { it.firstOrNull() == "duration" }?.getOrNull(1)?.takeIf { it.isNotBlank() }
            val said = tag ?: files.lastOrNull { it["url"] == main && positive(it["duration"]) != null }?.get("duration")
            val dim = file?.get("dim")?.let { DIM.matchEntire(it) }?.groupValues
            return BiteVideo(
                variants = variants,
                poster = (file?.get("image") ?: file?.get("thumb"))?.takeIf { it.startsWith("https://", ignoreCase = true) },
                width = dim?.get(1)?.toIntOrNull() ?: 0,
                height = dim?.get(2)?.toIntOrNull() ?: 0,
                seconds = positive(said),
            )
        }

        /** The addresses in `imeta` that could be video, best first. */
        internal fun variants(tags: List<List<String>>): List<Variant> =
            tags.mapNotNull(::slots).flatMap(::allVariants).sortedBy { it.rank }.filter {
                it.url.startsWith("https://", ignoreCase = true) &&
                    // `image/*` is the guess for an address that says nothing: still worth a try.
                    (!it.mime.startsWith("image/", ignoreCase = true) || it.mime == UNKNOWN)
            }

        private fun allVariants(file: Map<String, String>): List<Variant> {
            val url = file.getValue("url")
            val mime = file["m"] ?: guessMime(url)
            return (listOf(url) + file["fallback"].orEmpty().split('\n').filter { it.isNotEmpty() }).map { Variant(it, mime) }
        }

        /** One `imeta` tag as key and value. Null without an address. Several `fallback`s are joined by lines. */
        private fun slots(tag: List<String>): Map<String, String>? {
            if (tag.firstOrNull() != "imeta") return null
            val slots = HashMap<String, String>()
            for (slot in tag.drop(1)) {
                val key = slot.substringBefore(' ', "").lowercase()
                val value = slot.substringAfter(' ').trim()
                if (key.isEmpty() || value.isEmpty()) continue
                slots[key] = if (key == "fallback" && key in slots) "${slots[key]}\n$value" else value
            }
            return slots.takeIf { "url" in it }
        }

        private fun positive(seconds: String?) = seconds?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }

        private fun guessMime(url: String): String {
            val path = url.substringBefore('#').substringBefore('?').substringAfter("://").substringAfter('/', "")
            return when (path.substringAfterLast('.', "").lowercase()) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "avif" -> "image/avif"
                "svg" -> "image/svg+xml"
                "bmp" -> "image/bmp"
                "mp4", "m4v" -> "video/mp4"
                "webm" -> "video/webm"
                "mov" -> "video/quicktime"
                "mkv" -> "video/x-matroska"
                "avi" -> "video/*"
                else -> UNKNOWN
            }
        }

        private const val UNKNOWN = "image/*"
        private val DIM = Regex("""(\d+)\s*[xX]\s*(\d+)""")
    }
}
