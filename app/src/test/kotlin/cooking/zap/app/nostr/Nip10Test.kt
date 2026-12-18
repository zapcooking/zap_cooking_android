package cooking.zap.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Nip10Test {

    private val rootId = "1".repeat(64)
    private val replyId = "2".repeat(64)
    private val rootAuthor = "a".repeat(64)
    private val replyAuthor = "b".repeat(64)

    private fun event(
        id: String,
        pubkey: String,
        tags: List<List<String>> = emptyList(),
    ) = NostrEvent(
        id = id,
        pubkey = pubkey,
        created_at = 1_700_000_000L,
        kind = 1,
        tags = tags,
        content = "note",
        sig = "0".repeat(128),
    )

    @Test
    fun `direct reply emits 5th-slot author pubkey and validated relay hint on root e and p`() {
        val root = event(id = rootId, pubkey = rootAuthor)

        val tags = Nip10.buildReplyTags(
            replyTo = root,
            relayHint = "wss://relay.damus.io/",
        )

        assertEquals(
            listOf(
                listOf("e", rootId, "wss://relay.damus.io", "root", rootAuthor),
                listOf("p", rootAuthor, "wss://relay.damus.io"),
            ),
            tags
        )
    }

    @Test
    fun `direct reply strips private relay hint and omits p relay slot when empty`() {
        val root = event(id = rootId, pubkey = rootAuthor)

        val tags = Nip10.buildReplyTags(
            replyTo = root,
            relayHint = "wss://pantry.zap.cooking",
        )

        assertEquals(
            listOf(
                listOf("e", rootId, "", "root", rootAuthor),
                listOf("p", rootAuthor),
            ),
            tags
        )
    }

    @Test
    fun `threaded reply preserves valid existing root relay hint and 5th-slot root author`() {
        val parent = event(
            id = replyId,
            pubkey = replyAuthor,
            tags = listOf(
                listOf("e", rootId, "wss://root.relay.example/", "root", rootAuthor),
                listOf("p", rootAuthor),
            ),
        )

        val tags = Nip10.buildReplyTags(
            replyTo = parent,
            relayHint = "wss://reply.relay.example",
            rootRelayHint = "wss://fallback.relay.example",
        )

        assertEquals(
            listOf(
                listOf("e", rootId, "wss://root.relay.example", "root", rootAuthor),
                listOf("e", replyId, "wss://reply.relay.example", "reply", replyAuthor),
                listOf("p", replyAuthor, "wss://reply.relay.example"),
                listOf("p", rootAuthor, "wss://root.relay.example"),
            ),
            tags
        )
    }

    @Test
    fun `threaded reply rejects invalid or private existing root hint and backfills root hint and author`() {
        val parent = event(
            id = replyId,
            pubkey = replyAuthor,
            tags = listOf(
                listOf("e", rootId, "wss://pantry.zap.cooking", "root"),
            ),
        )

        val tags = Nip10.buildReplyTags(
            replyTo = parent,
            relayHint = "wss://reply.relay.example",
            rootRelayHint = "wss://root.write.example/",
            rootAuthorPubkey = rootAuthor,
        )

        assertEquals(
            listOf(
                listOf("e", rootId, "wss://root.write.example", "root", rootAuthor),
                listOf("e", replyId, "wss://reply.relay.example", "reply", replyAuthor),
                listOf("p", replyAuthor, "wss://reply.relay.example"),
                listOf("p", rootAuthor, "wss://root.write.example"),
            ),
            tags
        )
    }

    @Test
    fun `threaded reply omits 5th slot on root e-tag only when root author is unknown`() {
        val parent = event(
            id = replyId,
            pubkey = replyAuthor,
            tags = listOf(
                listOf("e", rootId, "", "root"),
            ),
        )

        val tags = Nip10.buildReplyTags(
            replyTo = parent,
            relayHint = "wss://reply.relay.example",
            rootRelayHint = "",
            rootAuthorPubkey = null,
        )

        assertEquals(
            listOf(
                listOf("e", rootId, "wss://reply.relay.example", "root"),
                listOf("e", replyId, "wss://reply.relay.example", "reply", replyAuthor),
                listOf("p", replyAuthor, "wss://reply.relay.example"),
            ),
            tags
        )
    }

    @Test
    fun `ignores self-referential root tag on replyTo`() {
        val selfTagged = event(
            id = rootId,
            pubkey = rootAuthor,
            tags = listOf(listOf("e", rootId, "wss://relay.damus.io", "root", rootAuthor)),
        )

        val tags = Nip10.buildReplyTags(
            replyTo = selfTagged,
            relayHint = "wss://relay.damus.io",
        )

        assertEquals(
            listOf(
                listOf("e", rootId, "wss://relay.damus.io", "root", rootAuthor),
                listOf("p", rootAuthor, "wss://relay.damus.io"),
            ),
            tags
        )
    }

    @Test
    fun `getRootAuthor extracts 5th slot from marked NIP-10 root tag`() {
        val withAuthor = event(
            id = replyId,
            pubkey = replyAuthor,
            tags = listOf(listOf("e", rootId, "wss://relay.damus.io", "root", rootAuthor)),
        )
        val withoutAuthor = event(
            id = replyId,
            pubkey = replyAuthor,
            tags = listOf(listOf("e", rootId, "wss://relay.damus.io", "root")),
        )

        assertEquals(rootAuthor, Nip10.getRootAuthor(withAuthor))
        assertNull(Nip10.getRootAuthor(withoutAuthor))
    }
}
