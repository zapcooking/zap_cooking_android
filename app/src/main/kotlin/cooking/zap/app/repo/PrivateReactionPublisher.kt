package cooking.zap.app.repo

import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayPool

/**
 * Sends a gift-wrapped private reaction (kind 7 rumor inside kind 1059) to a NIP-17 private reply.
 *
 * Like the reply itself, it goes to one other person ([otherPerson]) and to our own inbox. The
 * reply's `p` tags also name people from the post it answers; they get nothing. The self-copy
 * lets our other devices that share our keypair show the reaction.
 *
 * It shows on the reply once a relay of the other person has it, see [PrivateReactions]. Without
 * that, [DmRepository.reactionNotSent] says so, and choosing it again sends the same one.
 */
object PrivateReactionPublisher {
    /**
     * @param onSent once it shows on the reply.
     * @return false when it isn't certain who it's for. Then nothing is sent.
     */
    fun send(
        signer: NostrSigner,
        relayPool: RelayPool,
        dmRepo: DmRepository,
        relayListRepo: RelayListRepository,
        eventRepo: EventRepository,
        targetEvent: NostrEvent,
        emoji: String,
        emojiUrl: String? = null,
        onSent: () -> Unit = {},
    ): Boolean {
        val me = signer.pubkeyHex
        val recipient = otherPerson(targetEvent, me, eventRepo) ?: return false
        PrivateReactions(relayPool, dmRepo).send(
            signer, targetEvent.id, targetEvent.pubkey, listOf(recipient), emoji, emojiUrl, kind = 1,
            onSent = { createdAt ->
                show(me, eventRepo, targetEvent, emoji, emojiUrl, createdAt)
                onSent()
            },
        ) { relaysOf(it, relayPool, dmRepo, relayListRepo) }
        return true
    }

    /**
     * Recipient resolution mirrors PrivateReplyPublisher: kind-10050 DM relays first, NIP-65 read
     * relays as fallback, fetch fresh from indexers as a last resort. Public write relays are never
     * used — the recipient won't poll there for kind-1059 wraps and the rumor would be silently lost.
     */
    private suspend fun relaysOf(
        recipient: String, relayPool: RelayPool, dmRepo: DmRepository, relayListRepo: RelayListRepository,
    ): List<String> {
        val dm = DmRelayLookup.fetch(recipient, relayPool, dmRepo).orEmpty()
        if (dm.isNotEmpty()) return dm
        relayListRepo.getReadRelays(recipient)?.takeIf { it.isNotEmpty() }?.let { return it }
        PeerRelayListLookup.fetch(recipient, relayPool, relayListRepo)
        return relayListRepo.getReadRelays(recipient).orEmpty()
    }

    /**
     * The synthesized kind-7 event id matches the rumor id the wrap helpers computed (same
     * pubkey/createdAt/tags/content), so when the self-copy echoes back through processGiftWrap the
     * existing countedReactionIds dedup makes the redundant call a no-op.
     */
    private fun show(me: String, eventRepo: EventRepository, targetEvent: NostrEvent, emoji: String, emojiUrl: String?, createdAt: Long) {
        val rumorTags = buildList<List<String>> {
            add(listOf("e", targetEvent.id))
            add(listOf("p", targetEvent.pubkey))
            add(listOf("k", "1"))
            if (emojiUrl != null) add(listOf("emoji", emoji.removeSurrounding(":"), emojiUrl))
        }
        val syntheticId = NostrEvent.computeId(me, createdAt, 7, rumorTags, emoji)
        eventRepo.markPrivate(syntheticId, me)
        eventRepo.addEvent(
            NostrEvent(id = syntheticId, pubkey = me, created_at = createdAt, kind = 7, tags = rumorTags, content = emoji, sig = "")
        )
    }

    /**
     * The author of a private [reply]. On the member's own one, the person it answered. If that is
     * the member too, the answered reply went to someone, and so on back: [events] has those. Null
     * when a step isn't certain.
     */
    internal fun otherPerson(reply: NostrEvent, me: String, events: EventRepository? = null): String? {
        var post = reply
        val seen = HashSet<String>()
        while (post.pubkey == me) {
            if (!seen.add(post.id)) return null
            val (id, author) = answered(post) ?: return null
            if (author != me) return author
            // The member's own public post went to nobody.
            post = events?.getEvent(id)?.takeIf { it.pubkey == me && events.isPrivate(it) } ?: return null
        }
        return post.pubkey
    }

    /** The id of the post a private [reply] answers, and its author. */
    private fun answered(reply: NostrEvent): Pair<String, String>? {
        // The author comes with the answered post's id. `p` tags don't say who is who. A comment
        // is saved as kind 1 too, so its tags tell.
        val isComment = reply.tags.any { it.firstOrNull() in setOf("E", "A", "I") }
        val found = if (isComment) {
            reply.tags.firstOrNull { it.size >= 4 && it[0] == "e" }?.let { it[1] to it[3] }
        } else {
            val id = Nip10.getReplyTarget(reply)
            reply.tags.firstOrNull { it.size >= 5 && it[0] == "e" && it[1] == id }?.let { it[1] to it[4] }
        }
        return found?.takeIf { it.second.length == 64 }
    }
}
