package cooking.zap.app.report

import android.content.Context
import android.content.ContextWrapper
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.viewmodel.FakeSharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportedPostsTest {
    private val files = HashMap<String, FakeSharedPreferences>()
    private val context: Context = object : ContextWrapper(null) {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    }
    private val author = "cd".repeat(32)

    private fun event(id: String, kind: Int, d: String? = null, at: Long = 1_700_000_000L) = NostrEvent(
        id = id.repeat(32), pubkey = author, created_at = at, kind = kind,
        tags = listOfNotNull(d?.let { listOf("d", it) }), content = "x", sig = "0".repeat(128),
    )

    @Test
    fun `it stays hidden after the app restarts and after the account changes`() {
        val reported = ReportedPosts(context)
        val deleted = DeletedEventsRepository(context, "one", reported)
        val note = event("11", 1)
        reported.hide(note.id, null)
        assertTrue(deleted.isDeleted(note.id))
        deleted.reload("two")
        assertTrue(deleted.isDeleted(note.id))
        assertTrue(DeletedEventsRepository(context, "three", ReportedPosts(context)).isEventDeleted(note))
    }

    @Test
    fun `an edited recipe doesn't come back, and the author's others stay`() {
        val reported = ReportedPosts(context)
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
        val reported = ReportedPosts(context)
        val events = EventRepository().also {
            it.deletedEventsRepo = DeletedEventsRepository(context, "one", reported)
        }
        val soup = event("11", 30023, "soup")
        events.cacheEvent(soup)
        assertNotNull(events.findAddressableEvent(30023, author, "soup"))
        reported.hide(soup.id, ReportedPosts.addressOf(soup))
        assertNull(events.findAddressableEvent(30023, author, "soup"))
    }
}
