package cooking.zap.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Test

class Nip25Test {

    private val eventId = "3".repeat(64)
    private val author = "c".repeat(64)

    private fun event(kind: Int = 1, tags: List<List<String>> = emptyList()) = NostrEvent(
        id = eventId,
        pubkey = author,
        created_at = 1_700_000_000L,
        kind = kind,
        tags = tags,
        content = "yum",
        sig = "0".repeat(128),
    )

    @Test
    fun `reaction to kind 1 emits e with hint and author pubkey plus p with hint`() {
        val tags = Nip25.buildReactionTags(event(kind = 1), "wss://relay.damus.io/")
        assertEquals(
            listOf(
                listOf("e", eventId, "wss://relay.damus.io", author),
                listOf("p", author, "wss://relay.damus.io"),
                listOf("k", "1"),
            ),
            tags
        )
    }

    @Test
    fun `reaction without valid hint emits empty e hint, 4th-slot pubkey, and 2-element p`() {
        val tags = Nip25.buildReactionTags(event(kind = 1), "wss://pantry.zap.cooking")
        assertEquals(
            listOf(
                listOf("e", eventId, "", author),
                listOf("p", author),
                listOf("k", "1"),
            ),
            tags
        )
    }

    @Test
    fun `reaction to addressable recipe event emits a tag with hint`() {
        val recipe = event(kind = 30023, tags = listOf(listOf("d", "sourdough-bread")))

        val withHint = Nip25.buildReactionTags(recipe, "wss://relay.primal.net/")
        assertEquals(
            listOf(
                listOf("e", eventId, "wss://relay.primal.net", author),
                listOf("p", author, "wss://relay.primal.net"),
                listOf("a", "30023:$author:sourdough-bread", "wss://relay.primal.net"),
                listOf("k", "30023"),
            ),
            withHint
        )

        val withoutHint = Nip25.buildReactionTags(recipe, "")
        assertEquals(
            listOf(
                listOf("e", eventId, "", author),
                listOf("p", author),
                listOf("a", "30023:$author:sourdough-bread"),
                listOf("k", "30023"),
            ),
            withoutHint
        )
    }

    @Test
    fun `reaction with custom emoji preserves hint, author pubkey, and emoji tag`() {
        val emoji = CustomEmoji(shortcode = "chef", url = "https://cdn.example.com/chef.png")
        val tags = Nip25.buildReactionTagsWithEmoji(event(kind = 1), emoji, "wss://nos.lol")
        assertEquals(
            listOf(
                listOf("e", eventId, "wss://nos.lol", author),
                listOf("p", author, "wss://nos.lol"),
                listOf("k", "1"),
                listOf("emoji", "chef", "https://cdn.example.com/chef.png"),
            ),
            tags
        )
    }
}
