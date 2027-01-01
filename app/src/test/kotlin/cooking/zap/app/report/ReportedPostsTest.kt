package cooking.zap.app.report

import android.content.Context
import android.content.ContextWrapper
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.viewmodel.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportedPostsTest {
    private val files = HashMap<String, FakeSharedPreferences>()
    private val folder = kotlin.io.path.createTempDirectory("reported").toFile().also { it.deleteOnExit() }
    private val context: Context = object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getFilesDir() = folder
    }
    private val author = "cd".repeat(32)

    private fun event(id: String, kind: Int, d: String? = null, at: Long = 1_700_000_000L) = NostrEvent(
        id = id.repeat(32), pubkey = author, created_at = at, kind = kind,
        tags = listOfNotNull(d?.let { listOf("d", it) }), content = "x", sig = "0".repeat(128),
    )

    @Test
    fun `it stays hidden after the app restarts and after the account changes`() {
        val reported = ReportedPosts.of(context)
        val deleted = DeletedEventsRepository(context, "one", reported)
        val note = event("11", 1)
        reported.hide(note.id, null)
        assertTrue(deleted.isDeleted(note))
        deleted.reload("two")
        assertTrue(deleted.isDeleted(note))
        assertTrue(DeletedEventsRepository(context, "three", ReportedPosts.of(context)).isEventDeleted(note))
    }

    @Test
    fun `an edited recipe doesn't come back, and the author's others stay`() {
        val reported = ReportedPosts.of(context)
        val soup = event("11", 30023, "soup")
        reported.hide(soup.id, ReportedPosts.addressOf(soup))
        val edited = event("22", 30023, "soup", at = 1_800_000_000L)
        assertTrue(reported.isHidden(edited))
        assertTrue(DeletedEventsRepository(context, "one", reported).isEventDeleted(edited))
        assertFalse(reported.isHidden(event("33", 30023, "bread")))
        assertNull(ReportedPosts.addressOf(event("44", 1, "soup")))
    }

    @Test
    fun `a reported recipe can't be opened by its address`() {
        val reported = ReportedPosts.of(context)
        val events = EventRepository().also {
            it.deletedEventsRepo = DeletedEventsRepository(context, "one", reported)
        }
        val soup = event("11", 30023, "soup")
        events.cacheEvent(soup)
        assertNotNull(events.findAddressableEvent(30023, author, "soup"))
        reported.hide(soup.id, ReportedPosts.addressOf(soup))
        assertNull(events.findAddressableEvent(30023, author, "soup"))
    }

    /** The next start of the app: a new object with what was saved. */
    private fun restart() {
        val saved = files.getValue("reported_posts").values
        files["reported_posts"] = FakeSharedPreferences().also { it.values.putAll(saved) }
    }

    @Test
    fun `with the app open twice, a report in either copy hides the post in both`() {
        val first = DeletedEventsRepository(context, "one", ReportedPosts.of(context))
        val second = DeletedEventsRepository(context, "two", ReportedPosts.of(context))
        val soup = event("11", 30023, "soup")
        val note = event("22", 1)
        second.reported!!.hide(soup.id, ReportedPosts.addressOf(soup))
        assertTrue(first.isEventDeleted(soup))
        first.reported!!.hide(note.id, null)
        first.reload("two")
        second.reload("one")
        for (copy in listOf(first, second)) {
            assertTrue(copy.isEventDeleted(soup))
            assertTrue(copy.isEventDeleted(note))
            assertEquals(setOf(soup.id, ReportedPosts.addressOf(soup), note.id), copy.reported!!.hidden.value)
        }

        restart()
        val afterRestart = DeletedEventsRepository(context, "one", ReportedPosts.of(context))
        assertTrue(afterRestart.isEventDeleted(soup))
        assertTrue(afterRestart.isEventDeleted(note))
    }

    @Test
    fun `saving adds to what is stored, also from a list loaded earlier`() {
        val prefs = FakeSharedPreferences()
        val older = ReportedPosts(prefs)
        ReportedPosts(prefs).hide("a", null)
        older.hide("b", null)
        assertEquals(setOf("a", "b"), ReportedPosts(prefs).hidden.value)
    }
}
