package cooking.zap.app.editormatrix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the case list, the differences list and the rule that compares them. */
class EditorMatrixListTest {

    @Test
    fun `cases are the locked copy`() {
        assertEquals(EditorMatrix.lock.sha256, EditorMatrix.sha256(EditorMatrix.resource("cases.json")))
        assertEquals(EditorMatrix.lock.count, EditorMatrix.cases.map { it.id }.toSet().size)
    }

    @Test
    fun `every difference names a case and says why`() {
        val ids = EditorMatrix.cases.map { it.id }.toSet()
        EditorMatrix.differences.forEach { (id, d) ->
            assertTrue("$id is not a case", id in ids)
            assertTrue("$id: unknown kind ${d.kind}", d.kind in setOf("platform", "app-bug", "cannot-build"))
            assertTrue("$id has no reason", d.reason.isNotBlank())
            assertEquals("$id: actual", d.kind != "cannot-build", d.actual != null)
        }
    }

    @Test
    fun `a new break fails`() = assertEquals("fail", judge(got = "a‸b", listed = null))

    @Test
    fun `a listed case that starts passing fails`() =
        assertEquals("fail", judge(got = "a\n‸b", listed = "a‸b"))

    @Test
    fun `a listed case that breaks another way fails`() =
        assertEquals("fail", judge(got = "‸", listed = "a‸b"))

    @Test
    fun `a pass and a known difference are told apart`() {
        assertEquals("pass", judge(got = "a\n‸b", listed = null))
        assertEquals("difference", judge(got = "a‸b", listed = "a‸b"))
    }

    private fun judge(got: String, listed: String?): String {
        val case = MatrixCase(id = "x", group = "x", steps = emptyList(), text = "a\n‸b")
        val outcome = Outcome(got.replace(CARET, ""), got, null, empty = false, focused = true, formatting = emptyList())
        return EditorMatrix.judge(case, outcome, listed?.let { Difference("platform", "because", it) }).first
    }
}
