package cooking.zap.app.viewmodel.thread

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.CommentBlockList.Blocked
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which comments show under a recipe, and in what order. All comments are made up. */
class RecipeCommentsTest {
    private val cook = "c".repeat(64)
    private val ann = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val recipe = "30023:$cook:pasta"

    private fun comment(text: String, at: Long, by: String = ann, parent: NostrEvent? = null, root: String = recipe) =
        NostrEvent.createUnsigned(
            by, 1111, text,
            listOf(listOf("A", root), listOf("K", "30023"), listOf("P", cook)) +
                if (parent == null) listOf(listOf("a", root), listOf("k", "30023"), listOf("p", cook), listOf("e", "e".repeat(64)))
                else listOf(listOf("e", parent.id), listOf("k", "1111"), listOf("p", parent.pubkey)),
            at,
        ).withSignature("0".repeat(128))

    private fun shown(items: List<ThreadItem.Post>) = items.map { "${it.depth} ${it.event.content}" }

    private val first = comment("first", 10)
    private val reply = comment("reply", 40, bob, first)
    private val under = comment("under reply", 50, ann, reply)
    private val second = comment("second", 20)
    private val all = listOf(under, second, reply, first)

    @Test fun `oldest first, with replies under what they answer`() {
        val items = RecipeComments.arrange(all)
        assertEquals(listOf("0 first", "1 reply", "2 under reply", "0 second"), shown(items))
        assertEquals(2, items[0].descendantCount)
    }

    @Test fun `long threads aren't folded away`() {
        val many = (1L..30).map { comment("$it", 100 + it, bob, first) }
        val deep = (1L..12).runningFold(second) { parent, i -> comment("deep $i", 200 + i, ann, parent) }
        // 30 replies to one comment, a chain of 12 under another, and those two.
        assertEquals(30 + 12 + 2, RecipeComments.arrange(many + deep + first).size)
    }

    @Test fun `a comment belongs only to the recipe it names`() {
        assertTrue(RecipeComments.belongsTo(first, recipe))
        assertFalse(RecipeComments.belongsTo(comment("x", 1, root = "30023:$cook:pasta-2"), recipe))
        assertFalse(RecipeComments.belongsTo(comment("x", 1, root = "30023:$bob:pasta"), recipe))
        val url = "30023:$cook:https://example.com/pasta?a=b"
        assertTrue(RecipeComments.belongsTo(comment("x", 1, root = url), url))
    }

    @Test fun `a blocked author's comment goes with every reply under it`() {
        assertEquals(listOf("0 first", "0 second"), shown(RecipeComments.arrange(all, Blocked(authors = setOf(bob)))))
        assertEquals(listOf("0 second"), shown(RecipeComments.arrange(all, Blocked(ids = setOf(first.id)))))
    }

    @Test fun `replies to a blocked comment go also when no relay sent it`() {
        val without = listOf(under, second, first)
        assertEquals(listOf("0 first", "0 second"), shown(RecipeComments.arrange(without, Blocked(ids = setOf(reply.id)))))
        assertEquals(listOf("0 first", "0 second"), shown(RecipeComments.arrange(without, Blocked(authors = setOf(bob)))))
        assertEquals(listOf("0 first", "0 second", "0 under reply"), shown(RecipeComments.arrange(without)))
    }

    @Test fun `replies to a deleted or hidden comment stay, under the nearest one above`() {
        val expected = listOf("0 first", "1 under reply", "0 second")
        assertEquals(expected, shown(RecipeComments.arrange(all, deleted = setOf(reply.id))))
        assertEquals(expected, shown(RecipeComments.arrange(all, hidden = { it.pubkey == bob })))
    }

    @Test fun `comments that answer each other can't hang the screen`() {
        fun made(id: String, parent: String) = NostrEvent(
            id, ann, 1, 1111, listOf(listOf("A", recipe), listOf("e", parent), listOf("k", "1111")), id.take(1), "",
        )
        val a = made("1".repeat(64), "2".repeat(64))
        val b = made("2".repeat(64), "1".repeat(64))
        RecipeComments.arrange(listOf(a, b, first), Blocked(ids = setOf("3".repeat(64))))
    }

    @Test fun `the request names the recipe with a capital A`() {
        assertEquals("""{"kinds":[1111],"#A":["$recipe"]}""",
            Filter(kinds = listOf(1111), capitalATags = listOf(recipe)).toJsonObject().toString())
    }
}
