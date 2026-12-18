package cooking.zap.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Nip18Test {

    private val eventId = "1".repeat(64)
    private val author = "a".repeat(64)

    private fun event(kind: Int = 1) = NostrEvent(
        id = eventId,
        pubkey = author,
        created_at = 1_700_000_000L,
        kind = kind,
        tags = emptyList(),
        content = "hello",
        sig = "0".repeat(128),
    )

    @Test
    fun `buildRepostTags for kind 1 emits validated hint on e and p without k`() {
        val tags = Nip18.buildRepostTags(event(kind = 1), "wss://relay.damus.io/")
        assertEquals(
            listOf(
                listOf("e", eventId, "wss://relay.damus.io"),
                listOf("p", author, "wss://relay.damus.io"),
            ),
            tags
        )
    }

    @Test
    fun `buildRepostTags for non-kind-1 emits k tag and strips private relay`() {
        val tags = Nip18.buildRepostTags(event(kind = 30023), "wss://pantry.zap.cooking")
        assertEquals(
            listOf(
                listOf("e", eventId, ""),
                listOf("p", author),
                listOf("k", "30023"),
            ),
            tags
        )
    }

    @Test
    fun `buildQuoteTags emits 4th-slot author pubkey on q and p relay hint`() {
        val tags = Nip18.buildQuoteTags(event(kind = 1), "wss://nos.lol/")
        assertEquals(
            listOf(
                listOf("q", eventId, "wss://nos.lol", author),
                listOf("p", author, "wss://nos.lol"),
            ),
            tags
        )
    }

    @Test
    fun `buildQuoteTags strips private relay hint while keeping 4th-slot author pubkey`() {
        val tags = Nip18.buildQuoteTags(event(kind = 1), "wss://pantry.zap.cooking")
        assertEquals(
            listOf(
                listOf("q", eventId, "", author),
                listOf("p", author),
            ),
            tags
        )
    }

    @Test
    fun `appendNoteUri strips private and invalid relay hints from nevent`() {
        val result = Nip18.appendNoteUri(
            content = "check this",
            eventIdHex = eventId,
            relayHints = listOf("wss://pantry.zap.cooking", "ws://bad.example", "wss://relay.damus.io/"),
            authorHex = author,
        )
        val uri = result.substringAfter("nostr:")
        val decoded = Nip19.decodeNostrUri("nostr:$uri") as NostrUriData.NoteRef
        assertEquals(eventId, decoded.eventId)
        assertEquals(author, decoded.author)
        assertEquals(listOf("wss://relay.damus.io"), decoded.relays)
        assertTrue(result.startsWith("check this\nnostr:nevent1"))
    }
}
