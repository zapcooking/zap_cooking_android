package cooking.zap.app.relay

import org.junit.Assert.assertEquals
import org.junit.Test

class OutboxRouterRelayHintTest {

    @Test
    fun `prefers overlap between author write relays and seen-on relays`() {
        val hint = OutboxRouter.selectRelayHint(
            authorWriteRelays = listOf("wss://relay.damus.io", "wss://nos.lol"),
            seenOnRelays = listOf("wss://nos.lol/"),
            hintStoreRelays = listOf("wss://relay.primal.net"),
            ourOutboxRelays = listOf("wss://relay.damus.io"),
        )
        assertEquals("wss://nos.lol", hint)
    }

    @Test
    fun `prefers overlap between author write relays and our outbox when no seen-on match`() {
        val hint = OutboxRouter.selectRelayHint(
            authorWriteRelays = listOf("wss://relay.damus.io", "wss://relay.primal.net"),
            seenOnRelays = listOf("wss://relay.snort.social"),
            ourOutboxRelays = listOf("wss://relay.primal.net/"),
        )
        assertEquals("wss://relay.primal.net", hint)
    }

    @Test
    fun `uses author first valid write relay when no overlap exists`() {
        val hint = OutboxRouter.selectRelayHint(
            authorWriteRelays = listOf("wss://pantry.zap.cooking", "ws://insecure.example.com", "wss://author.outbox.example"),
            seenOnRelays = listOf("wss://seen.example.com"),
            ourOutboxRelays = listOf("wss://ours.example.com"),
        )
        assertEquals("wss://author.outbox.example", hint)
    }

    @Test
    fun `falls back to seen-on relay when author write relays are absent or excluded`() {
        val hint = OutboxRouter.selectRelayHint(
            authorWriteRelays = listOf("wss://pantry.zap.cooking", "wss://feed.zap.cooking"),
            seenOnRelays = listOf("wss://pantry.zap.cooking", "wss://relay.nostr.band/"),
            hintStoreRelays = listOf("wss://hint.example.com"),
            ourOutboxRelays = listOf("wss://ours.example.com"),
        )
        assertEquals("wss://relay.nostr.band", hint)
    }

    @Test
    fun `falls back to hint store then sanitized ourOutbox`() {
        assertEquals(
            "wss://hint.example.com",
            OutboxRouter.selectRelayHint(
                authorWriteRelays = emptyList(),
                seenOnRelays = listOf("wss://pantry.zap.cooking"),
                hintStoreRelays = listOf("wss://hint.example.com/"),
                ourOutboxRelays = listOf("wss://ours.example.com"),
            )
        )

        assertEquals(
            "wss://ours.example.com",
            OutboxRouter.selectRelayHint(
                authorWriteRelays = emptyList(),
                seenOnRelays = emptyList(),
                hintStoreRelays = emptyList(),
                ourOutboxRelays = listOf("wss://pantry.zap.cooking", "wss://ours.example.com/"),
            )
        )
    }

    @Test
    fun `returns empty string when all tiers contain only private or invalid relays`() {
        val hint = OutboxRouter.selectRelayHint(
            authorWriteRelays = listOf("wss://pantry.zap.cooking", "ws://relay.damus.io"),
            seenOnRelays = listOf("wss://feed.zap.cooking", "wss://localhost"),
            hintStoreRelays = listOf("wss://127.0.0.1"),
            ourOutboxRelays = listOf("wss://pantry.zap.cooking", "https://relay.damus.io"),
        )
        assertEquals("", hint)
    }
}
