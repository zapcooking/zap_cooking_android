package cooking.zap.app.ui.screen

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.report.withoutReported
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Gallery and Media tabs of a profile draw pictures themselves, so they leave out reported posts. */
class ProfileMediaTest {
    private fun note(id: String, at: Long, content: String) = NostrEvent(id, "pk", at, 1, emptyList(), content, "sig")

    private fun photo(id: String, url: String) =
        NostrEvent(id, "pk", 1, 20, listOf(listOf("imeta", "url $url", "m image/jpeg")), "", "sig")

    private val soup = note("n1", 1, "Soup https://example.com/soup.jpg")
    private val bread = note("n2", 2, "Bread https://example.com/bread.jpg and https://example.com/knead.mp4")
    private val soupAgain = note("n3", 3, "Again https://example.com/soup.jpg")

    @Test
    fun `the Media tab shows pictures and videos, newest first and each once`() {
        assertEquals(
            listOf(
                MediaItem("https://example.com/soup.jpg", MediaType.IMAGE),
                MediaItem("https://example.com/bread.jpg", MediaType.IMAGE),
                MediaItem("https://example.com/knead.mp4", MediaType.VIDEO),
            ),
            profileMedia(listOf(soup, bread, soupAgain), emptySet()),
        )
    }

    @Test
    fun `a reported note's pictures leave the Media tab`() {
        assertEquals(
            listOf("https://example.com/soup.jpg"),
            profileMedia(listOf(soup, bread), setOf("n2")).map { it.url },
        )
    }

    @Test
    fun `a reported photo post leaves the Gallery tab`() {
        val posts = listOf(photo("p1", "https://example.com/a.jpg"), photo("p2", "https://example.com/b.jpg"))
        assertEquals(listOf("p1", "p2"), posts.withoutReported(emptySet()).map { it.id })
        assertEquals(listOf("p2"), posts.withoutReported(setOf("p1")).map { it.id })
    }
}
