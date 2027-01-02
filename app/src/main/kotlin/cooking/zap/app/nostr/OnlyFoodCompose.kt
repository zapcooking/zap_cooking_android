package cooking.zap.app.nostr

/**
 * The composer's food tags when a post is written from Fresh, ported from iOS `wisp/OnlyFoodCompose.swift`
 * (which mirrors web `hashtagPills.ts`): the suggested pill set, the body-edit
 * pair that keeps the note text the single source of truth for selected tags,
 * and the limit the suggestion row shows. Pure functions — the composer state lives in `ComposeViewModel`.
 */
object OnlyFoodCompose {

    /** The pills, in order — the same set in the same order on web, iOS and
     *  Android: with a scrolling row the order is the design, and the same
     *  person should not see a different menu per device. Every entry is in
     *  [FoodHashtags.ALL_SET] (tested). Usage-ranked per the iOS file's 60-day kind-1 relay
     *  count; `food` goes last because next to `foodstr` it reads as the
     *  same choice twice. */
    val SUGGESTED_TAGS = listOf(
        "foodstr", "coffee", "cooking", "breakfast", "dinner", "lunch", "cookstr", "food"
    )

    /** Fresh's own limit (feed-relay `MaxHashtags`): it leaves out a post with
     *  more, so the pills stop offering them. Typing more stays possible. */
    const val MAX_TAGS = 5

    /** The row's candidate order: every food tag already in the body comes
     *  first, so a tag picked from the full set or typed by hand is never
     *  hidden behind the "+"; then the suggested tags that are not yet
     *  selected, in their fixed order. */
    fun rowOrder(bodyTags: List<String>, suggested: List<String> = SUGGESTED_TAGS): List<String> {
        val selected = bodyTags.filter { FoodHashtags.ALL_SET.contains(it.lowercase()) }
        val chosen = selected.map { it.lowercase() }.toSet()
        return selected.map { it.lowercase() } + suggested.filter { it !in chosen }
    }

    /** The count Fresh makes (feed-relay `HashtagCount`): every `#tag` in the
     *  text, repeats included, or the post's tag list if that is longer. */
    fun tagCount(content: String, hashtags: List<String>): Int =
        maxOf(COUNTED_TAG.findAll(content).count(), hashtags.size)

    fun atCap(content: String, hashtags: List<String>): Boolean =
        tagCount(content, hashtags) >= MAX_TAGS

    fun overCap(content: String, hashtags: List<String>): Boolean =
        tagCount(content, hashtags) > MAX_TAGS

    /** Put `#tag` and a space at the end of the note, so what's typed next is
     *  a new word, and leave the rest as typed. One space goes before it, also
     *  after a space the member typed, so that [removing] takes out exactly
     *  what was added. An empty note, or one that ends in a line break, needs
     *  none, and after another tag its space does for both. */
    fun appending(tag: String, content: String): String {
        val startsWord = content.isEmpty() || content.endsWith('\n') || ENDS_IN_TAG_AND_SPACE.containsMatchIn(content)
        return if (startsWord) "$content#$tag " else "$content #$tag "
    }

    /** Take out every `#tag` (any case, whole tag only), each with at most
     *  one space next to it: the one before, or the one after when no space
     *  comes before. Only where the composer counts a tag: at the start of the
     *  note or after a space or line break, so `#soup` inside a link or in
     *  `(#soup)` stays. So does the rest of the note. At the end of the note
     *  the space [appending] put after it goes too, unless what's left ends in
     *  another tag, which still needs it. */
    fun removing(tag: String, content: String): String =
        removals(tag, content).asReversed().fold(content) { text, range -> text.removeRange(range) }

    /** What [removing] takes out: ranges of [content], in order, none overlapping. */
    fun removals(tag: String, content: String): List<IntRange> {
        val token = "#${Regex.escape(tag)}"
        val pattern = Regex(
            " $token(?![^\\s\\p{Z}])" +
                "|(?<!\\S)$token " +
                "|(?<!\\S)$token(?![\\p{L}\\p{N}_])",
            RegexOption.IGNORE_CASE
        )
        val found = pattern.findAll(content).map { it.range }.toList()
        val last = found.lastOrNull() ?: return found
        val spaceIsLeft = content[last.first] == ' ' && content.substring(last.last + 1) == " "
        if (!spaceIsLeft) return found
        val left = found.asReversed().fold(content) { text, range -> text.removeRange(range) }
        return if (ENDS_IN_TAG_AND_SPACE.containsMatchIn(left)) found else found.dropLast(1) + listOf(last.first..last.last + 1)
    }

    /** One space after something the composer counts as a tag. */
    private val ENDS_IN_TAG_AND_SPACE = Regex("(?:^|(?<=\\s))#[\\p{L}\\p{M}0-9_]+ $")

    /** Web's and Fresh's pattern: anything after a `#` that starts a word. */
    private val COUNTED_TAG = Regex("(?:^|[\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff])#([^\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff#]+)")
}
