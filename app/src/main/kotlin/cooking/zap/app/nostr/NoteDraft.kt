package cooking.zap.app.nostr

import cooking.zap.app.ui.component.ComposerMedia
import cooking.zap.app.ui.component.composeNoteContent
import cooking.zap.app.ui.component.parseAttachmentTags
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * What the note composer holds, to and from the event inside a NIP-37 draft. That event is what
 * posting would publish, plus a few tags that only drafts have. Web and iOS read and write the
 * same shape, so a change here has to be made there too.
 */
data class NoteDraft(
    /** Without the attachments' links. A quoted note is a `nostr:` link in here. */
    val text: String,
    val media: List<ComposerMedia> = emptyList(),
    val poll: Poll? = null,
    val gallery: Boolean = false,
    val privateReply: Boolean = false,
    val send: SendChoices = SendChoices(),
    /** Tags the composer has no control for, kept so that saving here doesn't lose them. */
    val carried: List<List<String>> = emptyList(),
) {
    data class Poll(
        val options: List<String>,
        val multiple: Boolean = false,
        /** When it closes. The length someone picked counts from posting, so it isn't a date yet. */
        val ends: PollEnds? = null,
        /** Set for a poll that is voted on with zaps. */
        val zap: ZapLimits? = null,
    )

    data class ZapLimits(val minSats: Long? = null, val maxSats: Long? = null, val consensus: Int? = null)

    /** The kind and tags of the draft's inner event. [reply] are the kind and tags of the reply it is, if any. */
    fun toInner(reply: Pair<Int, List<List<String>>>? = null): Inner {
        val content = if (gallery) text.trim() else composeNoteContent(text, media)
        val tags = mutableListOf<List<String>>()
        val kind = when {
            gallery -> galleryKind(media)
            poll?.zap != null -> Nip69.KIND_ZAP_POLL
            poll != null -> Nip88.KIND_POLL
            else -> reply?.first ?: 1
        }
        reply?.second?.let(tags::addAll)
        val quotes = quoteTags(text)
        val people = mentionedPeople(text) + quotes.mapNotNull { it.getOrNull(3) }
        tags.addNew(people.map { listOf("p", it) })
        tags.addNew(quotes)
        tags.addNew(hashtags(text).map { listOf("t", it) })
        poll?.let { tags.addAll(pollTags(it)) }
        // In a draft every attachment has its record, described or not.
        media.forEach { tags.add(withKeptDetails(imetaTag(it), carried)) }
        val urls = media.map { it.url }.toSet()
        tags.addNew(carried.filter { it[0] != "imeta" || imetaUrl(it).let { url -> url !in urls && url.orEmpty() in text } })
        tags.addAll(send.toTags())
        if (privateReply) tags.add(listOf(Nip37.PRIVATE_REPLY_TAG, "1"))
        return Inner(kind, content, tags)
    }

    /** Nothing in it that someone wrote or attached. */
    val isEmpty: Boolean
        get() = text.isBlank() && media.isEmpty() && poll?.options.orEmpty().all { it.isBlank() }

    data class Inner(val kind: Int, val content: String, val tags: List<List<String>>)

    companion object {
        private const val ENDS_TAG = "zc-ends"
        private val GALLERY_KINDS = setOf(Nip68.KIND_PICTURE, Nip71.KIND_VIDEO_HORIZONTAL, Nip71.KIND_VIDEO_VERTICAL)
        private val POLL_KINDS = setOf(Nip88.KIND_POLL, Nip69.KIND_ZAP_POLL)

        /** Kinds the composer can open and save again as what they were. Replies depend on their parent too. */
        val KINDS: Set<Int> = GALLERY_KINDS + POLL_KINDS + 1

        /** Written again from the composer's own state on every save. */
        private val OWN_TAGS = setOf("client", "content-warning", SendChoices.SEND_TAG, SendChoices.SENSITIVE_TAG, Nip37.PRIVATE_REPLY_TAG)
        private val REPLY_TAGS = setOf("e", "a", "i", "k", "E", "A", "I", "K", "P")
        private val POLL_TAGS = setOf(
            "option", "polltype", "endsAt", ENDS_TAG, "relay",
            "poll_option", "value_minimum", "value_maximum", "consensus_threshold", "closed_at",
        )
        private val KNOWN_DETAILS = setOf("url", "m", "dim", "thumbhash", "alt")

        private val REF = Regex("nostr:((?:npub|nprofile|note|nevent|naddr)1[023456789acdefghjklmnpqrstuvwxyz]+)")
        private val HASHTAG = Regex("(?:^|(?<=\\s))#([\\p{L}\\p{M}0-9_]+)")
        private val QUOTE_LINE = Regex("^nostr:(?:nevent|note|naddr)1[023456789acdefghjklmnpqrstuvwxyz]+$")
        private val URL_LINE = Regex("^https?://\\S+$")
        private val MEDIA_URL = Regex("\\.(jpg|jpeg|png|gif|webp|svg|bmp|avif|mp4|webm|mov|m4v)(\\?.*)?$", RegexOption.IGNORE_CASE)

        fun from(draft: Nip37.Draft): NoteDraft {
            val tags = draft.tags.filter { it.isNotEmpty() }
            val (prose, media) = split(draft.content, tags)
            // Some apps name the quoted note in a tag only.
            val quoted = quoteTags(prose).map { it[1] }
            val missing = tags.filter { it[0] == "q" && it.size >= 2 && it[1] !in quoted && draft.kind !in GALLERY_KINDS }
                .mapNotNull(::quoteLink)
            val text = (listOf(prose) + missing).filter { it.isNotEmpty() }.joinToString("\n\n")

            val isPoll = draft.kind in POLL_KINDS
            val isReply = Nip37.extractReplyTargetContext(draft) != null
            val written = quoteTags(text)
            val people = mentionedPeople(text) + written.mapNotNull { it.getOrNull(3) }
            val typed = hashtags(text)
            val carried = tags.filterNot { tag ->
                val value = tag.getOrNull(1).orEmpty()
                when (tag[0]) {
                    in OWN_TAGS -> true
                    in REPLY_TAGS -> isReply
                    in POLL_TAGS -> isPoll
                    "p" -> value in people
                    "q" -> written.any { it[1] == value }
                    "t" -> value.lowercase() in typed
                    else -> false
                }
            }
            return NoteDraft(
                text = text,
                media = media,
                poll = if (isPoll) readPoll(draft.kind, tags) else null,
                gallery = draft.kind in GALLERY_KINDS,
                privateReply = Nip37.isPrivateReply(draft),
                send = SendChoices.fromTags(tags),
                carried = carried,
            )
        }

        /**
         * The words, and the attachments whose links follow them: whole paragraphs of links to
         * pictures or videos at the end, which is where [composeNoteContent] puts them. A link
         * the author wrote anywhere else stays in the words.
         */
        private fun split(content: String, tags: List<List<String>>): Pair<String, List<ComposerMedia>> {
            val described = parseAttachmentTags(tags).associateBy { it.url }
            fun isMedia(line: String) = URL_LINE.matches(line) && (line in described || MEDIA_URL.containsMatchIn(line))

            val paragraphs = content.trim().split("\n\n").toMutableList()
            val media = ArrayDeque<ComposerMedia>()
            var quote: String? = null
            while (paragraphs.isNotEmpty()) {
                val lines = paragraphs.last().split('\n')
                if (lines.all(::isMedia)) {
                    media.addAll(0, lines.map { described[it] ?: attachment(it) })
                } else if (quote == null && QUOTE_LINE.matches(paragraphs.last()) &&
                    paragraphs.dropLast(1).lastOrNull()?.split('\n')?.all(::isMedia) == true
                ) {
                    // Pictures above a quote: the quote stays with the words.
                    quote = paragraphs.last()
                } else {
                    break
                }
                paragraphs.removeAt(paragraphs.lastIndex)
            }
            val text = (paragraphs + listOfNotNull(quote)).joinToString("\n\n").trim()
            // Galleries, and drafts this app saved before, have the links in their records only.
            val listed = media.map { it.url }.toSet()
            media.addAll(described.values.filter { it.url !in listed && it.url !in text })
            return text to media.toList()
        }

        private fun attachment(url: String) =
            ComposerMedia(url = url, isVideo = Regex("\\.(mp4|webm|mov|m4v)(\\?.*)?$", RegexOption.IGNORE_CASE).containsMatchIn(url))

        private fun imetaUrl(tag: List<String>): String? =
            tag.firstOrNull { it.startsWith("url ") }?.removePrefix("url ")

        private fun imetaTag(media: ComposerMedia): List<String> = buildList {
            add("imeta")
            add("url ${media.url}")
            media.mimeType?.let { add("m $it") }
            media.dimensions?.let { add("dim $it") }
            media.thumbhash?.let { add("thumbhash $it") }
            media.alt?.let { cooking.zap.app.ui.component.sanitizeAltText(it) }?.let { add("alt $it") }
        }

        /** [tag] with the details [carried] has for the same file that this app doesn't write, such as its hash. */
        fun withKeptDetails(tag: List<String>, carried: List<List<String>>): List<String> {
            if (tag.firstOrNull() != "imeta") return tag
            val kept = carried.firstOrNull { it.firstOrNull() == "imeta" && imetaUrl(it) == imetaUrl(tag) } ?: return tag
            val has = tag.map { it.substringBefore(' ') }.toSet() + KNOWN_DETAILS
            return tag + kept.drop(1).filter { it.substringBefore(' ') !in has }
        }

        /** The [carried] tags that belong on the published note. The ones only drafts have never go out. */
        fun publishedExtras(carried: List<List<String>>, text: String): List<List<String>> = carried.filterNot { tag ->
            tag[0].startsWith("zapcooking-") || tag[0].startsWith("zc-") || tag[0] == Nip37.PRIVATE_REPLY_TAG ||
                (tag[0] == "imeta" && imetaUrl(tag).orEmpty() !in text)
        }

        /** Adds those of [more] whose name and value aren't here yet. */
        fun MutableList<List<String>>.addNew(more: List<List<String>>) {
            for (tag in more) {
                if (tag[0] == "imeta" || none { it.getOrNull(0) == tag[0] && it.getOrNull(1) == tag.getOrNull(1) }) add(tag)
            }
        }

        private fun refs(text: String): List<NostrUriData> =
            REF.findAll(text).mapNotNull { Nip19.decodeNostrUri("nostr:" + it.groupValues[1]) }.toList()

        private fun mentionedPeople(text: String): List<String> =
            refs(text).filterIsInstance<NostrUriData.ProfileRef>().map { it.pubkey }.distinct()

        private fun hashtags(text: String): List<String> =
            HASHTAG.findAll(text).map { it.groupValues[1].lowercase() }.distinct().toList()

        /** A `q` tag (NIP-18) for every note or article linked in [text]. */
        fun quoteTags(text: String): List<List<String>> = refs(text).mapNotNull { ref ->
            val (value, relays, author) = when (ref) {
                is NostrUriData.NoteRef -> Triple(ref.eventId, ref.relays, ref.author)
                is NostrUriData.AddressRef -> Triple("${ref.kind ?: return@mapNotNull null}:${ref.author ?: return@mapNotNull null}:${ref.dTag}", ref.relays, ref.author)
                is NostrUriData.ProfileRef -> return@mapNotNull null
            }
            val relay = RelayHints.sanitize(relays.firstOrNull())
            when {
                author != null -> listOf("q", value, relay, author)
                relay.isNotEmpty() -> listOf("q", value, relay)
                else -> listOf("q", value)
            }
        }.distinctBy { it[1] }

        private fun quoteLink(tag: List<String>): String? = runCatching {
            val relays = listOfNotNull(RelayHints.sanitizeOrNull(tag.getOrNull(2)))
            val author = tag.getOrNull(3)?.takeIf { it.length == 64 }?.hexToByteArray()
            require(tag[1].length == 64)
            "nostr:" + Nip19.neventEncode(tag[1].hexToByteArray(), relays, author)
        }.getOrNull()

        private fun galleryKind(media: List<ComposerMedia>): Int {
            val video = media.firstOrNull { it.isVideo || attachment(it.url).isVideo } ?: return Nip68.KIND_PICTURE
            val (width, height) = video.dimensions?.split('x')?.mapNotNull { it.toIntOrNull() }
                ?.takeIf { it.size == 2 } ?: return Nip71.KIND_VIDEO_HORIZONTAL
            return if (height > width) Nip71.KIND_VIDEO_VERTICAL else Nip71.KIND_VIDEO_HORIZONTAL
        }

        private fun pollTags(poll: Poll): List<List<String>> = buildList {
            val filled = poll.options.withIndex().filter { it.value.isNotBlank() }
            if (poll.zap != null) {
                addAll(
                    Nip69.buildZapPollTags(
                        options = filled.map { Nip69.ZapPollOption(it.index, it.value.trim()) },
                        valueMinimum = poll.zap.minSats,
                        valueMaximum = poll.zap.maxSats,
                        consensusThreshold = poll.zap.consensus,
                    )
                )
            } else {
                filled.forEach { add(listOf("option", "o${it.index + 1}", it.value.trim())) }
                add(listOf("polltype", if (poll.multiple) "multiplechoice" else "singlechoice"))
            }
            poll.ends?.let { add(listOf(ENDS_TAG, it.json)) }
        }

        private fun readPoll(kind: Int, tags: List<List<String>>): Poll {
            fun value(name: String) = tags.firstOrNull { it[0] == name }?.getOrNull(1)
            val zap = kind == Nip69.KIND_ZAP_POLL
            val options = tags.filter { it[0] == (if (zap) "poll_option" else "option") }
                .mapNotNull { it.getOrNull(2)?.takeIf(String::isNotEmpty) }
            return Poll(
                options = options + List((2 - options.size).coerceAtLeast(0)) { "" },
                multiple = value("polltype") == "multiplechoice",
                ends = value(ENDS_TAG)?.let(PollEnds::parse)
                    ?: (value("endsAt") ?: value("closed_at"))?.toLongOrNull()?.takeIf { it > 0 }?.let(PollEnds::at),
                zap = if (!zap) null else ZapLimits(
                    minSats = value("value_minimum")?.toLongOrNull(),
                    maxSats = value("value_maximum")?.toLongOrNull(),
                    consensus = value("consensus_threshold")?.toIntOrNull()?.coerceIn(0, 100),
                ),
            )
        }
    }
}

/** When a poll in a draft closes, as web's poll editor stores it. [json] is kept as it came. */
data class PollEnds(val json: String, private val kind: String, private val secs: Long?, private val at: Long?) {

    /** How long it stays open once posted, in seconds, for one that was given a length. */
    val length: Long? get() = secs?.takeIf { kind == "in" && it > 0 }

    /** The closing time of a poll posted at [now], or null when it stays open. */
    fun closesAt(now: Long): Long? = when (kind) {
        "in" -> length?.let { now + it }
        "at" -> at?.takeIf { it > 0 }
        else -> null
    }

    companion object {
        fun at(time: Long): PollEnds = parse(
            buildJsonObject {
                put("kind", JsonPrimitive("at"))
                put("at", JsonPrimitive(time))
            }.toString()
        )!!

        fun parse(json: String): PollEnds? = runCatching {
            val obj = Json.parseToJsonElement(json).jsonObject
            fun number(name: String) = obj[name]?.jsonPrimitive?.longOrNull
            PollEnds(json, obj["kind"]?.jsonPrimitive?.contentOrNull ?: return null, number("secs"), number("at"))
        }.getOrNull()
    }
}

/**
 * How a draft is to be sent, where that isn't the usual way. The times (in milliseconds) say when
 * each was chosen: of two devices' choices, the later one stands.
 */
data class SendChoices(
    val audience: Audience = Audience.ALL,
    /** The relays picked, for [Audience.RELAYS]. */
    val relays: List<String> = emptyList(),
    val audienceAt: Long = 0,
    val sensitive: Boolean = false,
    val sensitiveReason: String = "",
    val sensitiveAt: Long = 0,
) {
    enum class Audience(val wire: String) { ALL("all"), PANTRY("pantry"), RELAYS("relays") }

    val isNarrowed: Boolean get() = audience != Audience.ALL

    fun toTags(): List<List<String>> = buildList {
        if (isNarrowed || audienceAt > 0) add(listOf(SEND_TAG, audience.wire, audienceAt.toString()) + relays)
        if (sensitive) add(listOf("content-warning", sensitiveReason))
        if (sensitiveAt > 0) add(listOf(SENSITIVE_TAG, if (sensitive) "on" else "off", sensitiveAt.toString()))
    }

    companion object {
        const val SEND_TAG = "zapcooking-send"
        const val SENSITIVE_TAG = "zapcooking-sensitive"
        private val RELAY_URL = Regex("^wss?://.*", RegexOption.IGNORE_CASE)

        fun fromTags(tags: List<List<String>>): SendChoices {
            val chosen = tags.firstOrNull { it.firstOrNull() == SEND_TAG }
            val relays = chosen.orEmpty().drop(3).filter(RELAY_URL::matches)
            val audience = when (chosen?.getOrNull(1)) {
                Audience.PANTRY.wire -> Audience.PANTRY
                Audience.RELAYS.wire -> if (relays.isEmpty()) Audience.ALL else Audience.RELAYS
                else -> Audience.ALL
            }
            val warning = tags.firstOrNull { it.firstOrNull() == "content-warning" }
            return SendChoices(
                audience = audience,
                relays = if (audience == Audience.RELAYS) relays else emptyList(),
                audienceAt = chosen?.getOrNull(2)?.toLongOrNull()
                    ?.takeUnless { chosen[1] == Audience.RELAYS.wire && relays.isEmpty() } ?: 0,
                sensitive = warning != null,
                sensitiveReason = warning?.getOrNull(1).orEmpty(),
                sensitiveAt = tags.firstOrNull { it.firstOrNull() == SENSITIVE_TAG }?.getOrNull(2)?.toLongOrNull() ?: 0,
            )
        }
    }
}
