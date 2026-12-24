package cooking.zap.app.viewmodel

/**
 * Author spread in the Recipes grid: no author takes more than [PER_AUTHOR] of
 * any block of [BLOCK] cards, from the top down.
 *
 * Port of web's `arrangeFeed` (`src/lib/discovery/authorCap.ts`,
 * zapcooking/frontend #1082). It covers every author, by pubkey, and only
 * reorders: a recipe over the limit for its block moves to the next one, ahead
 * of anything it outranks. Only the Recipes grid uses it. Search, tag feeds,
 * profiles, onboarding and links don't.
 */
internal object RecipeFeedSpread {
    const val PER_AUTHOR = 4
    const val BLOCK = 20

    class Arranged<T>(val cards: List<T>, val held: List<T>)

    /**
     * [shown] stays exactly where it is, and [ranked] is arranged after it.
     *
     * The last block may be short: recipes over the limit for it are held until
     * more arrive. With [releaseHeld] they follow in ranking order instead.
     */
    fun <T> arrange(
        ranked: List<T>,
        shown: List<T> = emptyList(),
        releaseHeld: Boolean = false,
        author: (T) -> String,
    ): Arranged<T> {
        val cards = ArrayList<T>(shown.size + ranked.size).apply { addAll(shown) }
        val counts = HashMap<String, Int>()
        for (item in shown.takeLast(shown.size % BLOCK)) counts.merge(author(item), 1, Int::plus)
        var room = BLOCK - shown.size % BLOCK
        var waiting: List<T> = emptyList()
        var next = 0

        while (true) {
            val stillWaiting = ArrayList<T>()
            fun place(item: T) {
                val pubkey = author(item)
                val already = counts[pubkey] ?: 0
                if (already < PER_AUTHOR) {
                    counts[pubkey] = already + 1
                    cards.add(item)
                    room--
                } else {
                    stillWaiting.add(item)
                }
            }
            var index = 0
            while (index < waiting.size && room > 0) place(waiting[index++])
            stillWaiting.addAll(waiting.subList(index, waiting.size))
            while (next < ranked.size && room > 0) place(ranked[next++])
            waiting = stillWaiting
            // A short block: everything left is over the limit for it.
            if (room > 0) break
            if (waiting.isEmpty() && next == ranked.size) break
            room = BLOCK
            counts.clear()
        }
        return if (releaseHeld) Arranged(cards + waiting, emptyList()) else Arranged(cards, waiting)
    }
}

/** The grid's order as it changes: what is on screen, and what is held back. */
internal class RecipeFeedOrder<T>(
    private val key: (T) -> String,
    private val author: (T) -> String,
) {
    var cards: List<T> = emptyList()
        private set
    var held: List<T> = emptyList()
        private set

    /** First load and pull-to-refresh: start again from the top of the ranking. */
    fun arrangeFromTop(ranked: List<T>) = set(RecipeFeedSpread.arrange(ranked, author = author))

    /**
     * A fill finished while someone was reading further down. Cards up to [last]
     * stay where they are, and everything else is arranged again below them.
     */
    fun arrangeBelow(last: Int, ranked: List<T>) {
        cards = cards.take(last + 1)
        keepShown(ranked)
    }

    /**
     * Anything else: cards already shown keep their order, and only what is new
     * is arranged, after them. A card whose recipe changed is updated in place.
     *
     * When a card has gone (deleted) the gap closes up, so the limit is applied
     * again to the same order. That moves a card down only if it is now over the
     * limit for its block.
     */
    fun keepShown(ranked: List<T>, releaseHeld: Boolean = false) {
        val current = ranked.associateBy(key)
        val kept = cards.mapNotNull { current[key(it)] }
        val shownKeys = kept.mapTo(HashSet(), key)
        val rest = ranked.filter { key(it) !in shownKeys }
        set(
            if (kept.size < cards.size) {
                RecipeFeedSpread.arrange(kept + rest, releaseHeld = releaseHeld || rest.isEmpty(), author = author)
            } else {
                RecipeFeedSpread.arrange(rest, shown = kept, releaseHeld = releaseHeld, author = author)
            },
        )
    }

    /** True when [ranked] has a recipe that is neither shown nor held. */
    fun hasNew(ranked: List<T>): Boolean {
        val known = HashSet<String>()
        cards.mapTo(known, key)
        held.mapTo(known, key)
        return ranked.any { key(it) !in known }
    }

    private fun set(arranged: RecipeFeedSpread.Arranged<T>) {
        cards = arranged.cards
        held = arranged.held
    }
}
