package cooking.zap.app.nostr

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
        assertTrue(draft(1).isEditable)
        assertFalse(draft(1).isArticle)
    }

    @Test fun `articles never open in the composer`() {
        for (kind in listOf(30023, 30024)) {
            val article = draft(kind, listOf("title", "Biscuits"), listOf("summary", ""))
            assertTrue(article.isArticle)
            assertFalse(article.isEditable)
            assertEquals("Biscuits", article.tagValue("title"))
            assertNull(article.tagValue("summary"))
        }
    }

    @Test fun `a comment opens only when its parent can be read`() {
        assertTrue(draft(1111, listOf("E", id, "", ""), listOf("e", id, "", "")).isEditable)
        assertFalse(draft(1111, listOf("I", "https://example.com")).isEditable)
    }

    @Test fun `polls and galleries open`() {
        for (kind in listOf(1068, 6969, 20, 21, 22)) assertTrue("$kind", draft(kind).isEditable)
    }

    @Test fun `other kinds don't open`() = assertFalse(draft(1311).isEditable)

    @Test fun `a reply whose parent can't be read doesn't open as a new note`() =
        assertFalse(draft(1, listOf("e", id)).isEditable)

    @Test fun `a draft without its own kind uses the wrapper's`() {
        assertEquals(30023, Nip37.parseDraft(wrapper(30023), """{"content":"text","tags":[]}""")!!.kind)
    }
}
