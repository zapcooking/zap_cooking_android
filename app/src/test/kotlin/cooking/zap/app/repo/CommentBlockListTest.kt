package cooking.zap.app.repo

import cooking.zap.app.api.BlockLists
import cooking.zap.app.viewmodel.FakeSharedPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CommentBlockListTest {
    private val prefs = FakeSharedPreferences()
    private var now = 0L
    private var asked = 0
    private var answer: () -> BlockLists = { BlockLists(listOf("AB"), listOf("CD")) }
    private fun list() = CommentBlockList(prefs, { asked++; answer() }, { now })

    @Test fun `the last good copy stays when the site can't be reached, also after a restart`() = runBlocking {
        val first = list()
        first.refresh()
        val good = CommentBlockList.Blocked(setOf("ab"), setOf("cd"))
        assertEquals(good, first.blocked.value)

        answer = { throw IOException("offline") }
        now = 120_000
        first.refresh()
        assertEquals(good, first.blocked.value)
        val again = list()
        assertEquals(good, again.blocked.value)
        again.refresh()
        assertEquals(good, again.blocked.value)
    }

    @Test fun `asks at most once a minute, and again right after a failure`() = runBlocking {
        val list = list()
        answer = { throw IOException("offline") }
        list.refresh()
        answer = { BlockLists(emptyList(), emptyList()) }
        list.refresh()
        list.refresh()
        assertEquals(2, asked)
        now = 60_000
        list.refresh()
        assertEquals(3, asked)
    }

    @Test fun `an account taken off the list shows again`() = runBlocking {
        val list = list()
        list.refresh()
        now = 60_000
        answer = { BlockLists(emptyList(), emptyList()) }
        list.refresh()
        assertEquals(CommentBlockList.Blocked(), list.blocked.value)
    }

    /** Read as empty lists, it would wipe the good copy. */
    @Test fun `an answer without the lists is a failure`() {
        assertTrue(runCatching { Json.decodeFromString(BlockLists.serializer(), "{}") }.isFailure)
    }
}
