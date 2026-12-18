package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.Nip53
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.hexToByteArray
import cooking.zap.app.repo.LiveChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class LiveStreamViewModelRelayHintsTest {

    private val hostPubkey = "a".repeat(64)
    private val chatterPubkey = "b".repeat(64)
    private val mentionedPubkey = "c".repeat(64)
    private val msgId = "4".repeat(64)
    private val aTagValue = "30311:$hostPubkey:cooking-live"

    @Test
    fun `resolveChatRelays validates and deduplicates naddr, activity, and NIP-65 relays`() {
        val relays = LiveStreamViewModel.resolveChatRelays(
            naddrRelayHints = listOf("wss://pantry.zap.cooking", "ws://insecure.example", "wss://stream.relay.example/"),
            activityHints = listOf("wss://stream.relay.example", "wss://feed.zap.cooking", "wss://relay.damus.io"),
            inboxRelays = listOf("wss://localhost", "wss://nos.lol/"),
            outboxRelays = listOf("wss://relay.primal.net"),
            fallbackReadRelays = listOf("wss://fallback.example"),
        )
        assertEquals(
            listOf(
                "wss://stream.relay.example",
                "wss://relay.damus.io",
                "wss://nos.lol",
                "wss://relay.primal.net",
            ),
            relays
        )
    }

    @Test
    fun `resolveChatRelays falls back to sanitized read relays when stream hints are empty or private`() {
        val relays = LiveStreamViewModel.resolveChatRelays(
            naddrRelayHints = listOf("wss://pantry.zap.cooking"),
            activityHints = listOf("http://bad.example"),
            inboxRelays = emptyList(),
            outboxRelays = emptyList(),
            fallbackReadRelays = listOf("wss://pantry.zap.cooking", "wss://relay.damus.io/"),
        )
        assertEquals(listOf("wss://relay.damus.io"), relays)
    }

    @Test
    fun `buildChatMessageTags attaches validated stream hint, reply author pubkey, and mention p hints`() {
        val mentionNpub = Nip19.npubEncode(mentionedPubkey.hexToByteArray())
        val replyTarget = LiveChatMessage(
            id = msgId,
            senderPubkey = chatterPubkey,
            content = "what temperature?",
            createdAt = 1_700_000_000L,
        )

        val tags = LiveStreamViewModel.buildChatMessageTags(
            aTagValue = aTagValue,
            hostPubkey = hostPubkey,
            text = "375F nostr:$mentionNpub",
            chatRelays = listOf("wss://pantry.zap.cooking", "wss://stream.relay.example/"),
            replyTarget = replyTarget,
            authorHintLookup = { pk ->
                when (pk) {
                    mentionedPubkey -> "wss://mentioned.outbox.example/"
                    else -> ""
                }
            },
        )

        assertEquals(
            listOf(
                listOf("a", aTagValue, "wss://stream.relay.example"),
                listOf("p", hostPubkey, "wss://stream.relay.example"),
                listOf("e", msgId, "wss://stream.relay.example", "reply", chatterPubkey),
                listOf("p", chatterPubkey, "wss://stream.relay.example"),
                listOf("p", mentionedPubkey, "wss://mentioned.outbox.example"),
            ),
            tags
        )
    }

    @Test
    fun `buildChatMessageTags omits empty relay hint on a and p when no public relay exists`() {
        val replyTarget = LiveChatMessage(
            id = msgId,
            senderPubkey = chatterPubkey,
            content = "hi",
            createdAt = 1_700_000_000L,
        )

        val tags = LiveStreamViewModel.buildChatMessageTags(
            aTagValue = aTagValue,
            hostPubkey = hostPubkey,
            text = "hello",
            chatRelays = listOf("wss://pantry.zap.cooking"),
            replyTarget = replyTarget,
            authorHintLookup = { "wss://pantry.zap.cooking" },
        )

        assertEquals(
            listOf(
                listOf("a", aTagValue),
                listOf("p", hostPubkey),
                listOf("e", msgId, "", "reply", chatterPubkey),
                listOf("p", chatterPubkey),
            ),
            tags
        )
    }

    @Test
    fun `buildChatReactionTags emits stream hint and target author pubkey on e, p, a, k`() {
        val tags = LiveStreamViewModel.buildChatReactionTags(
            aTagValue = aTagValue,
            messageId = msgId,
            targetPubkey = chatterPubkey,
            chatRelays = listOf("wss://stream.relay.example/"),
            emoji = ":fire:",
            emojiUrl = "https://cdn.example.com/fire.png",
        )

        assertEquals(
            listOf(
                listOf("e", msgId, "wss://stream.relay.example", chatterPubkey),
                listOf("p", chatterPubkey, "wss://stream.relay.example"),
                listOf("a", aTagValue, "wss://stream.relay.example"),
                listOf("k", "1311"),
                listOf("emoji", "fire", "https://cdn.example.com/fire.png"),
            ),
            tags
        )
    }

    @Test
    fun `buildChatReactionTags omits private relay hint while preserving e author pubkey`() {
        val tags = LiveStreamViewModel.buildChatReactionTags(
            aTagValue = aTagValue,
            messageId = msgId,
            targetPubkey = chatterPubkey,
            chatRelays = listOf("wss://pantry.zap.cooking"),
        )

        assertEquals(
            listOf(
                listOf("e", msgId, "", chatterPubkey),
                listOf("p", chatterPubkey),
                listOf("a", aTagValue),
                listOf("k", "1311"),
            ),
            tags
        )
    }

    @Test
    fun `Nip53 parseLiveActivity filters non-public relay hints`() {
        val event = NostrEvent(
            id = "9".repeat(64),
            pubkey = hostPubkey,
            created_at = 1_700_000_000L,
            kind = Nip53.KIND_LIVE_ACTIVITY,
            tags = listOf(
                listOf("d", "cooking-live"),
                listOf("relay", "wss://pantry.zap.cooking"),
                listOf("relay", "ws://plain.example"),
                listOf("r", "wss://stream.relay.example/"),
                listOf("relay", "wss://stream.relay.example"),
            ),
            content = "",
            sig = "0".repeat(128),
        )
        val parsed = Nip53.parseLiveActivity(event)
        assertNotNull(parsed)
        assertEquals(listOf("wss://stream.relay.example"), parsed!!.relayHints)
    }
}
