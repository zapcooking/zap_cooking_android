package cooking.zap.app.nostr

import cooking.zap.app.viewmodel.buildDraftReplyTags
import cooking.zap.app.viewmodel.staysComment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which NIP-37 drafts the note composer may open. */
class ArticleDraftTest {
    private val id = "c".repeat(64)

    private fun wrapper(kind: Int) =
        NostrEvent("b".repeat(64), "a".repeat(64), 1L, Nip37.KIND_DRAFT, Nip37.buildDraftTags("draft-1", kind), "", "")

    private fun draft(kind: Int, vararg tags: List<String>) =
        Nip37.parseDraft(wrapper(kind), Nip37.serializeDraftContent("a".repeat(64), kind, "text", tags.toList()))!!

    @Test fun `notes open in the composer`() {
        assertTrue(draft(1).isEditable(recipeComments = false))
        assertFalse(draft(1).isArticle)
    }

    @Test fun `articles never open in the composer`() {
        for (kind in listOf(30023, 30024)) {
            val article = draft(kind, listOf("title", "Biscuits"), listOf("summary", ""))
            assertTrue(article.isArticle)
            assertFalse(article.isEditable(recipeComments = false))
            assertEquals("Biscuits", article.tagValue("title"))
            assertNull(article.tagValue("summary"))
        }
    }

    private val root = listOf("E", id, "", "")
    private val parent = listOf("e", "d".repeat(64), "", "")

    @Test fun `a comment opens only when its parent is a comment that can be read`() {
        assertTrue(draft(1111, root, listOf("K", "1"), parent, listOf("k", "1111")).isEditable(recipeComments = false))
        assertFalse("on a note", draft(1111, root, listOf("K", "1"), listOf("e", id, "", ""), listOf("k", "1")).isEditable(recipeComments = false))
        assertFalse("doesn't say", draft(1111, root, parent).isEditable(recipeComments = false))
        assertFalse("no parent", draft(1111, root, listOf("k", "1111")).isEditable(recipeComments = false))
        assertFalse("doesn't say what it's about", draft(1111, parent, listOf("k", "1111")).isEditable(recipeComments = false))
        assertFalse("on a page", draft(1111, listOf("I", "https://example.com"), listOf("k", "web")).isEditable(recipeComments = false))
    }

    /** With the parent on the phone, that is what a draft is saved for. It must stay the same kind. */
    @Test fun `a comment that opens is saved back as a comment`() {
        fun held(kind: Int, vararg tags: List<String>) = NostrEvent("d".repeat(64), "b".repeat(64), 1L, kind, tags.toList(), "", "")

        val (kind, tags) = buildDraftReplyTags(held(1111, root, listOf("K", "1"), listOf("e", id), listOf("k", "1")))
        assertEquals(1111, kind)
        assertTrue(draft(kind, *tags.toTypedArray()).isEditable(recipeComments = false))

        for (answered in listOf(held(1), held(30023, listOf("d", "biscuits"), listOf("t", "zapcooking")))) {
            val scope = listOf(listOf("E", answered.id), listOf("K", "${answered.kind}"), listOf("e", answered.id), listOf("k", "${answered.kind}"))
            assertEquals("the composer only writes a plain reply to it", 1, buildDraftReplyTags(answered).first)
            assertFalse("${answered.kind}", draft(1111, *scope.toTypedArray()).isEditable(recipeComments = false))
        }
    }

    @Test fun `with its switch on, a comment on a recipe opens and is saved back as a comment`() {
        fun held(vararg tags: List<String>, content: String) =
            NostrEvent("d".repeat(64), "b".repeat(64), 1L, 30023, tags.toList(), content, "f".repeat(128))
        val recipe = held(listOf("d", "a:b"), listOf("title", "Biscuits"), listOf("t", "zapcooking"), content = "## Ingredients\n- flour\n\n## Directions\n1. Bake.")
        val article = held(listOf("d", "a:b"), listOf("title", "Biscuits"), content = "About biscuits.")
        val (kind, tags) = buildDraftReplyTags(recipe, recipeComments = true)
        assertEquals(1111, kind)
        val draft = draft(kind, *tags.toTypedArray())
        assertTrue(draft.isEditable(recipeComments = true))
        assertFalse("the switch is off", draft.isEditable(recipeComments = false))

        val notOnThePhone = Nip37.extractReplyTargetContext(draft)!!.stubEvent
        for (answered in listOf(recipe, notOnThePhone)) {
            assertTrue(staysComment(draft, answered, recipeComments = true))
            assertEquals(kind to tags, buildDraftReplyTags(answered, recipeComments = true))
        }
        assertFalse("it would be saved as a note", staysComment(draft, article, recipeComments = true))
        assertFalse(draft(1111, root, listOf("K", "1"), listOf("e", id, "", ""), listOf("k", "1")).isEditable(recipeComments = true))
    }

    @Test fun `other kinds don't open`() = assertFalse(draft(20).isEditable(recipeComments = false))

    @Test fun `a draft without its own kind uses the wrapper's`() {
        assertEquals(30023, Nip37.parseDraft(wrapper(30023), """{"content":"text","tags":[]}""")!!.kind)
    }
}
