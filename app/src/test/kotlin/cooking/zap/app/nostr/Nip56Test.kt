package cooking.zap.app.nostr

import cooking.zap.app.nostr.Nip56.ReportCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Nip56Test {
    private val author = "cd".repeat(32)

    @Test
    fun `child safety and illegal content are private and can't be made into a public report`() {
        val private = ReportCategory.entries.filter { it.isPrivate }
        assertEquals(listOf(ReportCategory.CHILD_SAFETY, ReportCategory.ILLEGAL), private)
        for (category in private) {
            assertThrows(IllegalArgumentException::class.java) { Nip56.buildReportTags(author, category) }
        }
    }

    @Test
    fun `child safety comes first and every reason is one the server knows`() {
        assertEquals(ReportCategory.CHILD_SAFETY, ReportCategory.entries.first())
        // READS_REPORT_REASONS in the website's lib/reads/reportReason.ts
        val server = setOf(
            "child_safety", "nsfw", "spam", "illegal", "harassment",
            "profanity", "impersonation", "malware", "other",
        )
        val ours = ReportCategory.entries.map { it.siteReason }
        assertTrue(server.containsAll(ours))
        assertEquals(ours.size, ours.toSet().size)
    }

    @Test
    fun `a public report reads back in the group inbox`() {
        val tags = Nip56.buildReportTags(author, ReportCategory.HARASSMENT, eventId = "ef".repeat(32), groupId = "g")
        val event = NostrEvent.createUnsigned(
            "ab".repeat(32), Nip56.KIND_REPORT, Nip56.reportContent(ReportCategory.HARASSMENT, " rude "), tags,
        )
        val read = Nip56.parseReport(event)!!
        assertEquals(author, read.reportedPubkey)
        assertEquals("ef".repeat(32), read.reportedEventId)
        assertEquals("Harassment", read.categoryLabel)
        assertEquals("rude", read.reason)
        assertEquals("g", read.groupId)
    }
}
