package cooking.zap.app.bites

import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.text.BreakIterator
import kotlin.math.roundToLong

/**
 * The Bite someone is working on. It's kept in the folder with its shots, so for one account on
 * this phone only, until a relay has it or it's discarded.
 */
@Serializable
data class BiteDraft(
    /** Made once, so that every retry and change is the same Bite. */
    val d: String = newD(),
    val caption: String = "",
    val recipe: Recipe? = null,
    val video: Video? = null,
    /** The event as last signed. A retry sends this one again. */
    val signed: NostrEvent? = null,
) {
    /** @param address `30023:<author>:<name>` */
    @Serializable
    data class Recipe(val address: String, val title: String)

    /** The video on its server. */
    @Serializable
    data class Video(
        val url: String,
        val mime: String,
        val size: Long,
        val seconds: Double,
        val width: Int? = null,
        val height: Int? = null,
        /** Only when the server says it serves this exact file. */
        val hash: String? = null,
        val poster: String? = null,
    )

    val isBlank: Boolean get() = caption.isBlank() && recipe == null && video == null && signed == null

    /**
     * The draft after its Bite was deleted. It can outlive a live Bite when a relay's answer was
     * lost, and sending it again would bring the Bite back. What was changed since it was signed
     * becomes a new Bite. Null when nothing was.
     */
    fun afterDeletion(owner: String, client: List<String>?): BiteDraft? =
        if (BiteTemplate.isUpToDate(this, owner, client)) null else copy(d = newD(), signed = null)

    /** Never makes the folder: [BiteShots] does, and it's gone once the account leaves this phone. */
    fun save(folder: File) {
        val half = File(folder, "$NAME.new")
        half.writeText(json.encodeToString(this))
        if (!half.renameTo(File(folder, NAME))) {
            half.delete()
            throw IOException("Couldn't save the draft")
        }
    }

    companion object {
        const val NAME = "draft.json"
        const val LONGEST_CAPTION = 500

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private fun newD(): String = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

        fun load(folder: File): BiteDraft? = runCatching { json.decodeFromString<BiteDraft>(File(folder, NAME).readText()) }.getOrNull()

        fun delete(folder: File) {
            File(folder, NAME).delete()
        }
    }
}

/**
 * The event a Bite is published as, before it's signed. The rules are "Publishing" in the
 * website's `docs/bites-contract.md`.
 */
data class BiteTemplate(val createdAt: Long, val content: String, val tags: List<List<String>>) {
    companion object {
        private const val RECIPE_RELAY = "wss://nos.lol"
        /** Zap Cooking's own entry in the list of Nostr apps (NIP-89). */
        const val HANDLER = "31990:319ad3e790634dbe86f14db9c2995b26ee3c6228be55f89c4c7fea9acc01d50a:zap-cooking"
        private const val LONGEST_TITLE = 100

        /**
         * Null when the video isn't on a server yet.
         *
         * @param client the tag naming the app, or null when the cook turned that off.
         */
        fun of(draft: BiteDraft, now: Long, client: List<String>?): BiteTemplate? {
            val video = draft.video ?: return null
            val signed = draft.signed
            val title = title(draft)
            val seconds = text(video.seconds)
            val file = buildList {
                add("imeta")
                add("url ${video.url}")
                add("m ${video.mime}")
                if (video.width != null && video.height != null) add("dim ${video.width}x${video.height}")
                if (video.hash != null) add("x ${video.hash}")
                add("size ${video.size}")
                if (video.poster != null) add("image ${video.poster}")
                add("duration $seconds")
            }
            val tags = buildList {
                add(listOf("d", draft.d))
                if (title.isNotEmpty()) add(listOf("title", title))
                add(listOf("published_at", signed?.let { value("published_at", it) } ?: now.toString()))
                add(listOf("alt", alt(title)))
                add(listOf("duration", seconds))
                add(file)
                add(listOf("t", "zapcooking"))
                add(listOf("t", "foodstr"))
                if (draft.recipe != null) add(listOf("a", draft.recipe.address, RECIPE_RELAY))
                if (client != null) add(client + HANDLER)
            }
            // Later than the version it replaces, even if this phone's clock went back.
            return BiteTemplate(maxOf(now, (signed?.created_at ?: -1L) + 1), draft.caption.trim(), tags)
        }

        /** What apps that can't show a Bite say instead. */
        fun alt(title: String): String = if (title.isEmpty()) "Cooking video" else "Cooking video: $title"

        /** The caption's first line, or the recipe's name. Cut at a word if it's long. */
        fun title(draft: BiteDraft): String {
            val text = draft.caption.trim().ifEmpty { draft.recipe?.title.orEmpty().trim() }
            val line = text.takeWhile { it !in NEWLINES }.trim()
            if (line.firstCharacters(LONGEST_TITLE) == line) return line
            val start = line.firstCharacters(LONGEST_TITLE + 1)
            val space = start.indexOfLast { it.isWhitespace() }
            return if (space < 0) line.firstCharacters(LONGEST_TITLE) else start.substring(0, space).trim()
        }

        /** Whether the signed event still says what the draft says. */
        fun isUpToDate(draft: BiteDraft, owner: String, client: List<String>?): Boolean {
            val signed = draft.signed?.takeIf { it.pubkey == owner && it.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO } ?: return false
            val now = of(draft, signed.created_at, client) ?: return false
            return now.content == signed.content && now.tags == signed.tags
        }

        private fun value(name: String, event: NostrEvent): String? =
            event.tags.firstOrNull { it.firstOrNull() == name }?.getOrNull(1)

        /** One decimal at most, and none for a whole number. */
        private fun text(seconds: Double): String {
            val tenths = (seconds * 10).roundToLong()
            return if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"
        }

        private const val NEWLINES = "\n\r\u000B\u000C\u0085\u2028\u2029"
    }
}

/** At most this many characters as people count them: an emoji made of several parts is one. */
internal fun String.firstCharacters(most: Int): String {
    if (length <= most) return this
    val at = BreakIterator.getCharacterInstance()
    at.setText(this)
    repeat(most) { if (at.next() == BreakIterator.DONE) return this }
    return substring(0, at.current())
}
