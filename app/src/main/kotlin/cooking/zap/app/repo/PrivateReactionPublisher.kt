package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayPool

/**
 * Sends a gift-wrapped private reaction (kind 7 rumor inside kind 1059) to a NIP-17 private reply.
 *
 * Like the reply itself, it goes to one other person ([otherPerson]) and to our own inbox. The
 * reply's `p` tags also name people from the post it answers; they get nothing. The self-copy
 * lets our other devices that share our keypair show the reaction.
 */
object PrivateReactionPublisher {
    data class Result(val sentCount: Int, val rumorId: String?)

    suspend fun send(
        signer: NostrSigner,
        relayPool: RelayPool,
        dmRepo: DmRepository,
        relayListRepo: RelayListRepository,
        eventRepo: EventRepository,
        targetEvent: NostrEvent,
        emoji: String,
        emojiUrl: String? = null
    ): Result {
        val myPubkey = signer.pubkeyHex

        val recipient = otherPerson(targetEvent, myPubkey, eventRepo) ?: return Result(0, null)

        // Pin the rumor timestamp so both wraps and the optimistic synthetic event share the
        // same deterministic rumor id. That lets the relay-echoed self-copy dedup naturally
        // via countedReactionIds.
        val rumorCreatedAt = System.currentTimeMillis() / 1000

        val recipientWrap = Nip17.createGiftWrappedReactionRemote(
            signer = signer,
            recipientPubkeyHex = recipient,
            targetRumorId = targetEvent.id,
            targetAuthor = targetEvent.pubkey,
            targetKind = 1,
            emoji = emoji,
            emojiUrl = emojiUrl,
            createdAt = rumorCreatedAt
        )

        // Recipient resolution mirrors PrivateReplyPublisher: kind-10050 DM relays
        // first, NIP-65 read relays as fallback, fetch fresh from indexers as a
        // last resort. Public write relays are never used — the recipient won't
        // poll there for kind-1059 wraps and the rumor would be silently lost.
        val recipientRelays: List<String> = run {
            val dm = DmRelayLookup.fetch(recipient, relayPool, dmRepo).orEmpty()
            if (dm.isNotEmpty()) return@run dm
            relayListRepo.getReadRelays(recipient)?.takeIf { it.isNotEmpty() }?.let { return@run it }
            PeerRelayListLookup.fetch(recipient, relayPool, relayListRepo)
            relayListRepo.getReadRelays(recipient)?.takeIf { it.isNotEmpty() } ?: emptyList()
        }

        val msg = ClientMessage.event(recipientWrap)
        var sentCount = 0
        val queued = relayPool.followQueued(msg)
        for (url in recipientRelays) {
            if (relayPool.sendToRelayOrEphemeral(url, msg, skipBadCheck = true)) sentCount++
        }
        // It must not go out later once the member heard that it was removed.
        if (sentCount == 0 && !queued.withdraw()) sentCount = 1
        queued.done()
        if (sentCount == 0) return Result(0, null)

        // Self-copy: also gift-wrap to ourselves so other devices on the same key
        // see the reaction via their own kind-1059 subscription.
        val selfWrap = Nip17.createGiftWrappedReactionRemote(
            signer = signer,
            recipientPubkeyHex = myPubkey,
            targetRumorId = targetEvent.id,
            targetAuthor = targetEvent.pubkey,
            targetKind = 1,
            emoji = emoji,
            emojiUrl = emojiUrl,
            createdAt = rumorCreatedAt
        )
        val selfMsg = ClientMessage.event(selfWrap)
        if (relayPool.hasDmRelays()) relayPool.sendToDmRelays(selfMsg)
        else relayPool.sendToWriteRelays(selfMsg)

        // Optimistic local insert. The synthesized kind-7 event id matches the
        // rumor id the wrap helpers computed (same pubkey/createdAt/tags/content),
        // so when the self-copy echoes back through processGiftWrap the existing
        // countedReactionIds dedup makes the redundant call a no-op.
        val rumorTags = buildList<List<String>> {
            add(listOf("e", targetEvent.id))
            add(listOf("p", targetEvent.pubkey))
            add(listOf("k", "1"))
            if (emojiUrl != null) add(listOf("emoji", emoji.removeSurrounding(":"), emojiUrl))
        }
        val syntheticId = NostrEvent.computeId(myPubkey, rumorCreatedAt, 7, rumorTags, emoji)
        val synthetic = NostrEvent(
            id = syntheticId,
            pubkey = myPubkey,
            created_at = rumorCreatedAt,
            kind = 7,
            tags = rumorTags,
            content = emoji,
            sig = ""
        )
        eventRepo.markPrivate(syntheticId, myPubkey)
        eventRepo.addEvent(synthetic)

        return Result(sentCount, recipientWrap.id)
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
