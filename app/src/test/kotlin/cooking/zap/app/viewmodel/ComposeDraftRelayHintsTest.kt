package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ComposeDraftRelayHintsTest {

    private val rootId = "1".repeat(64)
    private val parentId = "2".repeat(64)
    private val quoteId = "3".repeat(64)
    private val rootAuthor = "a".repeat(64)
    private val parentAuthor = "b".repeat(64)
    private val quoteAuthor = "c".repeat(64)
    private val mentionedAuthor = "d".repeat(64)
    private val ourPubkey = "e".repeat(64)

    private fun event(
        id: String,
        pubkey: String,
        kind: Int = 1,
        tags: List<List<String>> = emptyList(),
    ) = NostrEvent(
        id = id,
        pubkey = pubkey,
        created_at = 1_700_000_000L,
        kind = kind,
        tags = tags,
        content = "body",
        sig = "0".repeat(128),
    )

    private fun roundTripDraft(innerKind: Int, content: String, tags: List<List<String>>): Nip37.Draft {
        val json = Nip37.serializeDraftContent(ourPubkey, innerKind, content, tags)
        val wrapper = event(
            id = "9".repeat(64),
            pubkey = ourPubkey,
            kind = Nip37.KIND_DRAFT,
            tags = Nip37.buildDraftTags("draft-1", innerKind),
        )
        return requireNotNull(Nip37.parseDraft(wrapper, json))
    }

    @Test
    fun `NIP-10 direct reply draft preserves validated relay hint and author pubkey across save and resume`() {
        val root = event(id = rootId, pubkey = rootAuthor)
        val (kind, tags) = buildDraftReplyTags(
            replyTo = root,
            replyHint = "wss://root.outbox.example/",
        )
        assertEquals(1, kind)

        val draft = roundTripDraft(kind, "my draft reply", tags)
        val ctx = Nip37.extractReplyTargetContext(draft)
        assertNotNull(ctx)
        assertEquals(rootId, ctx!!.eventId)
        assertEquals(rootAuthor, ctx.stubEvent.pubkey)
        assertEquals("wss://root.outbox.example", ctx.replyRelayHint)
        assertEquals("", ctx.rootRelayHint)
        assertNull(ctx.rootAuthorPubkey)
        assertEquals(emptyList<List<String>>(), ctx.stubEvent.tags)

        // Re-building publish tags from the resumed stub produces identical direct-reply tags
        val republished = Nip10.buildReplyTags(
            replyTo = ctx.stubEvent,
            relayHint = ctx.replyRelayHint,
            rootRelayHint = ctx.rootRelayHint,
            rootAuthorPubkey = ctx.rootAuthorPubkey,
        )
        assertEquals(
            listOf(
                listOf("e", rootId, "wss://root.outbox.example", "root", rootAuthor),
                listOf("p", rootAuthor, "wss://root.outbox.example"),
            ),
            republished
        )
    }

    @Test
    fun `NIP-10 threaded reply draft preserves root and reply hints and both author pubkeys`() {
        val parent = event(
            id = parentId,
            pubkey = parentAuthor,
            tags = listOf(listOf("e", rootId, "wss://root.outbox.example", "root", rootAuthor)),
        )
        val (kind, tags) = buildDraftReplyTags(
            replyTo = parent,
            replyHint = "wss://parent.outbox.example/",
            rootRelayHint = "wss://unused.example",
            rootAuthorPubkey = rootAuthor,
        )
        assertEquals(1, kind)

        val draft = roundTripDraft(kind, "threaded draft", tags)
        val ctx = Nip37.extractReplyTargetContext(draft)
        assertNotNull(ctx)
        assertEquals(parentId, ctx!!.eventId)
        assertEquals(parentAuthor, ctx.stubEvent.pubkey)
        assertEquals("wss://parent.outbox.example", ctx.replyRelayHint)
        assertEquals("wss://root.outbox.example", ctx.rootRelayHint)
        assertEquals(rootAuthor, ctx.rootAuthorPubkey)

        val republished = Nip10.buildReplyTags(
            replyTo = ctx.stubEvent,
            relayHint = ctx.replyRelayHint,
            rootRelayHint = ctx.rootRelayHint,
            rootAuthorPubkey = ctx.rootAuthorPubkey,
        )
        assertEquals(
            listOf(
                listOf("e", rootId, "wss://root.outbox.example", "root", rootAuthor),
                listOf("e", parentId, "wss://parent.outbox.example", "reply", parentAuthor),
                listOf("p", parentAuthor, "wss://parent.outbox.example"),
                listOf("p", rootAuthor, "wss://root.outbox.example"),
            ),
            republished
        )
    }

    @Test
    fun `NIP-10 draft strips private relays on both save and resume`() {
        val draft = roundTripDraft(
            innerKind = 1,
            content = "legacy private hint draft",
            tags = listOf(
                listOf("e", rootId, "wss://pantry.zap.cooking", "root", rootAuthor),
                listOf("e", parentId, "wss://feed.zap.cooking", "reply", parentAuthor),
                listOf("p", parentAuthor, "wss://pantry.zap.cooking"),
            ),
        )

        val ctx = Nip37.extractReplyTargetContext(draft)
        assertNotNull(ctx)
        assertEquals("", ctx!!.replyRelayHint)
        assertEquals("", ctx.rootRelayHint)
        assertEquals(rootAuthor, ctx.rootAuthorPubkey)
        assertEquals(
            listOf(listOf("e", rootId, "", "root", rootAuthor)),
            ctx.stubEvent.tags
        )
    }

    @Test
    fun `NIP-22 comment reply draft preserves uppercase root scope and validated hints`() {
        val parentComment = event(
            id = parentId,
            pubkey = parentAuthor,
            kind = Nip22.KIND_COMMENT,
            tags = listOf(
                listOf("A", "30023:$rootAuthor:pasta", "wss://root.outbox.example"),
                listOf("K", "30023"),
                listOf("P", rootAuthor, "wss://root.outbox.example"),
                listOf("a", "30023:$rootAuthor:pasta"),
                listOf("k", "30023"),
                listOf("p", rootAuthor),
            ),
        )
        val (kind, tags) = buildDraftReplyTags(
            replyTo = parentComment,
            replyHint = "wss://parent.outbox.example/",
            rootRelayHint = "wss://root.outbox.example/",
        )
        assertEquals(Nip22.KIND_COMMENT, kind)

        val draft = roundTripDraft(kind, "nice pasta", tags)
        val ctx = Nip37.extractReplyTargetContext(draft)
        assertNotNull(ctx)
        assertEquals(parentId, ctx!!.eventId)
        assertEquals(Nip22.KIND_COMMENT, ctx.stubEvent.kind)
        assertEquals(parentAuthor, ctx.stubEvent.pubkey)
        assertEquals("wss://parent.outbox.example", ctx.replyRelayHint)
        assertEquals("wss://root.outbox.example", ctx.rootRelayHint)
        assertEquals(rootAuthor, ctx.rootAuthorPubkey)

        val republished = Nip22.buildReplyTags(
            parent = ctx.stubEvent,
            relayHint = ctx.replyRelayHint,
            rootRelayHint = ctx.rootRelayHint,
        )
        assertEquals(tags, republished)
    }

    @Test
    fun `computeInboxPubkeys includes reply target, root author, quote author, and mentions`() {
        val replyTo = event(id = parentId, pubkey = parentAuthor)
        val quoteTo = event(id = quoteId, pubkey = quoteAuthor)

        val recipients = computeInboxPubkeys(
            replyTo = replyTo,
            rootAuthor = rootAuthor,
            quoteTo = quoteTo,
            mentionedPubkeys = listOf(mentionedAuthor, "", parentAuthor),
        )

        assertEquals(
            setOf(parentAuthor, rootAuthor, quoteAuthor, mentionedAuthor),
            recipients
        )
    }
}
