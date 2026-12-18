package cooking.zap.app.nostr

object Nip10 {
    /**
     * Build reply tags for a new event replying to [replyTo].
     * If the original event has a root tag, use it as root and [replyTo] as reply.
     * Otherwise, [replyTo] becomes the root.
     * Also adds p-tags for the original author.
     */
    /**
     * Returns true if the event is a reply to another event.
     * E-tags with the "mention" marker (used for quote posts) are not considered replies.
     */
    fun isReply(event: NostrEvent): Boolean =
        event.tags.any { it.size >= 2 && it[0] == "e" && it.getOrNull(3) != "mention" }

    /**
     * Returns the event ID this event directly replies to.
     * Checks "reply" marker first, then "root", then falls back to last e-tag (legacy).
     */
    fun getReplyTarget(event: NostrEvent): String? =
        getReplyTargetWithHint(event)?.first

    /**
     * Returns the reply target event ID paired with its relay hint (if present).
     */
    fun getReplyTargetWithHint(event: NostrEvent): Pair<String, String?>? {
        val eTags = event.tags.filter { it.size >= 2 && it[0] == "e" && it.getOrNull(3) != "mention" }
        // Prefer marked reply tag
        eTags.firstOrNull { it.size >= 4 && it[3] == "reply" }?.let {
            return it[1] to it.getOrNull(2)?.takeIf { url -> url.startsWith("wss://") || url.startsWith("ws://") }
        }
        // Fall back to root marker (direct reply to root)
        eTags.firstOrNull { it.size >= 4 && it[3] == "root" }?.let {
            return it[1] to it.getOrNull(2)?.takeIf { url -> url.startsWith("wss://") || url.startsWith("ws://") }
        }
        // Legacy: last e-tag is the reply target
        return eTags.lastOrNull()?.let {
            it[1] to it.getOrNull(2)?.takeIf { url -> url.startsWith("wss://") || url.startsWith("ws://") }
        }
    }

    /**
     * Returns the root event ID of the thread.
     * Checks "root" marker first, falls back to first e-tag (legacy).
     */
    fun getRootId(event: NostrEvent): String? =
        getRootIdWithHint(event)?.first

    /**
     * Returns the root event ID paired with its relay hint (if present).
     *
     * NIP-22 comments override the NIP-10 walk: their lowercase `e` names the
     * *immediate parent* (a nested comment's parent is not the root) and the
     * conversation root lives in uppercase `E`. Reading lowercase first would
     * re-root a thread opened on a comment at its parent instead of the
     * conversation.
     */
    fun getRootIdWithHint(event: NostrEvent): Pair<String, String?>? {
        if (Nip22.isComment(event)) {
            Nip22.rootEventId(event)?.let { rootId ->
                val hint = event.tags
                    .firstOrNull { it.size >= 3 && it[0] == "E" }
                    ?.getOrNull(2)
                    ?.takeIf { url -> url.startsWith("wss://") || url.startsWith("ws://") }
                return rootId to hint
            }
        }
        val eTags = event.tags.filter { it.size >= 2 && it[0] == "e" && it.getOrNull(3) != "mention" }
        eTags.firstOrNull { it.size >= 4 && it[3] == "root" }?.let {
            return it[1] to it.getOrNull(2)?.takeIf { url -> url.startsWith("wss://") || url.startsWith("ws://") }
        }
        return eTags.firstOrNull()?.let {
            it[1] to it.getOrNull(2)?.takeIf { url -> url.startsWith("wss://") || url.startsWith("ws://") }
        }
    }

    /**
     * Extracts all relay hints from e-tags of an event, keyed by event ID.
     */
    fun extractETagRelayHints(event: NostrEvent): Map<String, String> {
        val hints = mutableMapOf<String, String>()
        for (tag in event.tags) {
            if (tag.size >= 3 && tag[0] == "e") {
                val url = tag[2]
                if (url.startsWith("wss://") || url.startsWith("ws://")) {
                    hints[tag[1]] = url
                }
            }
        }
        return hints
    }

    /**
     * Returns true if the event is a standalone quote (has a `q` tag but no marked
     * `e` tags with root/reply markers). These should not appear in thread views.
     */
    fun isStandaloneQuote(event: NostrEvent): Boolean {
        val hasQTag = event.tags.any { it.size >= 2 && it[0] == "q" }
        if (!hasQTag) return false
        val hasMarkedETag = event.tags.any {
            it.size >= 4 && it[0] == "e" && (it[3] == "root" || it[3] == "reply")
        }
        return !hasMarkedETag
    }

    /**
     * Returns the thread root author's pubkey when carried in the 5th slot of a marked
     * NIP-10 `root` e-tag (or in NIP-22 uppercase `P` / `E` / `A` tags for comments).
     */
    fun getRootAuthor(event: NostrEvent): String? {
        if (Nip22.isComment(event)) {
            Nip22.rootAuthor(event)?.let { return it }
            (Nip22.eventRoot(event) as? Nip22.EventRootRef.ById)?.authorPubkey?.let { return it }
            (Nip22.eventRoot(event) as? Nip22.EventRootRef.Addressable)?.pubkey?.let { return it }
        }
        val rootTag = event.tags.firstOrNull {
            it.size >= 4 && it[0] == "e" && it[3] == "root" && it[1].isNotBlank()
        }
        return rootTag?.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Build NIP-10 reply tags for a new kind-1 event replying to [replyTo].
     *
     * - Emits `["e", id, relay, "root"|"reply", author]` (omitting the 5th slot
     *   only when the root author is unknown).
     * - Validates existing root relay hints (`existingRoot[2]`) as public `wss://`
     *   URLs via [RelayHints.sanitize], backfilling empty/invalid/excluded hints
     *   with [rootRelayHint] (or [relayHint] as last resort).
     * - Preserves `existingRoot[4]` (or falls back to [rootAuthorPubkey]).
     * - Emits `p` tags with validated relay hints when non-empty.
     */
    fun buildReplyTags(
        replyTo: NostrEvent,
        relayHint: String = "",
        rootRelayHint: String = "",
        rootAuthorPubkey: String? = null,
    ): List<List<String>> {
        val tags = mutableListOf<List<String>>()
        val cleanReplyHint = RelayHints.sanitize(relayHint)
        val cleanRootFallback = RelayHints.sanitize(rootRelayHint)

        // Find existing root tag in the event we're replying to
        val existingRoot = replyTo.tags.firstOrNull {
            it.size >= 4 && it[0] == "e" && it[3] == "root" && it[1].isNotBlank() && it[1] != replyTo.id
        }

        val resolvedRootAuthor: String?
        val resolvedRootHint: String
        if (existingRoot != null) {
            val rootId = existingRoot[1]
            resolvedRootHint = RelayHints.sanitize(existingRoot.getOrNull(2))
                .ifEmpty { cleanRootFallback.ifEmpty { cleanReplyHint } }
            resolvedRootAuthor = existingRoot.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() }
                ?: rootAuthorPubkey?.trim()?.takeIf { it.isNotEmpty() }

            // Thread reply: preserve/backfill root hint and author pubkey, mark replyTo as reply
            tags.add(
                if (resolvedRootAuthor != null) {
                    listOf("e", rootId, resolvedRootHint, "root", resolvedRootAuthor)
                } else {
                    listOf("e", rootId, resolvedRootHint, "root")
                }
            )
            tags.add(
                if (replyTo.pubkey.isNotBlank()) {
                    listOf("e", replyTo.id, cleanReplyHint, "reply", replyTo.pubkey)
                } else {
                    listOf("e", replyTo.id, cleanReplyHint, "reply")
                }
            )
        } else {
            resolvedRootAuthor = null
            resolvedRootHint = cleanReplyHint
            // Direct reply: replyTo is the root
            tags.add(
                if (replyTo.pubkey.isNotBlank()) {
                    listOf("e", replyTo.id, cleanReplyHint, "root", replyTo.pubkey)
                } else {
                    listOf("e", replyTo.id, cleanReplyHint, "root")
                }
            )
        }

        // Add p-tag for the author we're replying to
        if (replyTo.pubkey.isNotBlank()) {
            tags.add(
                if (cleanReplyHint.isNotEmpty()) listOf("p", replyTo.pubkey, cleanReplyHint)
                else listOf("p", replyTo.pubkey)
            )
        }
        // Also p-tag the thread root author when known and distinct
        if (resolvedRootAuthor != null && resolvedRootAuthor != replyTo.pubkey) {
            tags.add(
                if (resolvedRootHint.isNotEmpty()) listOf("p", resolvedRootAuthor, resolvedRootHint)
                else listOf("p", resolvedRootAuthor)
            )
        }

        return tags
    }
}
