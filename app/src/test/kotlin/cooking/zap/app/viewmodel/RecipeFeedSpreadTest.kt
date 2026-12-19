package cooking.zap.app.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The author limit in the Recipes grid: the order itself. */
class RecipeFeedSpreadTest {

    private data class Card(val id: Int, val author: String)

    /** Newest first; [who] names each card's author. */
    private fun cards(count: Int, who: (Int) -> String) = List(count) { Card(it, who(it)) }

    /** 230 of 500 by one author, in runs, the rest by 61 others. */
    private val archiveHeavy = cards(500) { if (it % 50 < 23) "archive" else "cook-${it % 61}" }

    private fun arrange(ranked: List<Card>, release: Boolean = false) =
        RecipeFeedSpread.arrange(ranked, releaseHeld = release) { it.author }

    private fun order() = RecipeFeedOrder<Card>(key = { "${it.id}" }, author = { it.author })

    private fun worst(cards: List<Card>) =
        cards.chunked(20).map { block -> block.groupingBy { it.author }.eachCount().values.max() }

    @Test
    fun limitIsFourPerTwenty() {
        assertEquals(4, RecipeFeedSpread.PER_AUTHOR)
        assertEquals(20, RecipeFeedSpread.BLOCK)
    }

    @Test
    fun archiveHeavyBatch_keepsTheLimitInEveryBlock() {
        val result = arrange(archiveHeavy)
        assertTrue(result.cards.size > 200)
        assertTrue(worst(result.cards).all { it <= 4 })
        assertTrue(worst(result.cards).take(10).all { it == 4 })
        assertEquals(archiveHeavy, (result.cards + result.held).sortedBy { it.id })
    }

    @Test
    fun mixedBatch_isLeftInRankingOrder() {
        val mixed = cards(120) { "cook-${it % 12}" }
        assertEquals(mixed, arrange(mixed).cards)
        assertTrue(arrange(mixed).held.isEmpty())
    }

    @Test
    fun overTheLimit_movesToTheNextBlockAheadOfWhatItOutranks() {
        val result = arrange(cards(40) { if (it < 6) "a" else "cook-$it" })
        assertEquals(listOf(0, 1, 2, 3) + (6..21), result.cards.take(20).map { it.id })
        assertEquals(listOf(4, 5) + (22..39), result.cards.drop(20).map { it.id })
    }

    @Test
    fun release_addsTheHeldInRankingOrder() {
        val ranked = cards(12) { if (it < 10) "a" else "b" }
        assertEquals(listOf(0, 1, 2, 3, 10, 11), arrange(ranked).cards.map { it.id })
        assertEquals((4..9).toList(), arrange(ranked).held.map { it.id })
        assertEquals(listOf(0, 1, 2, 3, 10, 11) + (4..9), arrange(ranked, release = true).cards.map { it.id })
    }

    @Test
    fun anyPageSize_givesTheSameOrder() {
        for (size in listOf(1, 5, 7, 20, 50)) {
            val order = order()
            var loaded = 0
            while (loaded < archiveHeavy.size) {
                loaded = minOf(loaded + size, archiveHeavy.size)
                val before = order.cards
                order.keepShown(archiveHeavy.take(loaded))
                assertEquals("page size $size", before, order.cards.take(before.size))
            }
            order.keepShown(archiveHeavy, releaseHeld = true)
            assertEquals("page size $size", arrange(archiveHeavy, release = true).cards, order.cards)
            assertEquals(500, order.cards.toSet().size)
        }
    }

    @Test
    fun keepShown_doesNotInsertAbove() {
        val all = cards(30) { "cook-$it" }
        val first = all.filter { it.id != 3 }
        val order = order()
        order.arrangeFromTop(first)
        order.keepShown(all)
        assertEquals(first + all[3], order.cards)
    }

    @Test
    fun removedCard_closesTheGapWithinTheLimit() {
        // "a" ends the first block and starts the second.
        val ranked = cards(60) { if (it in 16..23) "a" else "cook-$it" }
        val order = order()
        order.arrangeFromTop(ranked)
        assertEquals(ranked, order.cards)
        order.keepShown(ranked.drop(2))
        assertTrue(worst(order.cards).all { it <= 4 })
        assertEquals(ranked.drop(2), order.cards.sortedBy { it.id })
        assertTrue(order.held.isEmpty())
    }
}
