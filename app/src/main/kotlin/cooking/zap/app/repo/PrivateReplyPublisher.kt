package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Nip10
import cooking.zap.app.nostr.Nip13
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.MessageCopy
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Sends a NIP-17 gift-wrapped private reply (kind 1 rumor inside kind 1059 wrap).
 *
 * Shared by [cooking.zap.app.viewmodel.ComposeViewModel] (full-screen compose) and the
 * notifications quick-reply path so both apply the same recipient relay resolution,
 * PoW mining on the kind 1 rumor, self-copy, and optimistic local insert.
 */
object PrivateReplyPublisher {
    data class Result(val sentCount: Int, val rumorId: String?)

    /**
     * Who gets a private answer to [post]. On the member's own private reply that's the person
     * that one went to. Null when it isn't certain: then nothing may be sent.
     */
    fun recipientOf(post: NostrEvent, me: String, events: EventRepository?): String? {
        // One brought back with a draft has no tags.
        val known = events?.getEvent(post.id) ?: post
        if (known.pubkey != me || !events.holdsPrivately(known)) return known.pubkey
        return PrivateReactionPublisher.otherPerson(known, me, events)
    }

    suspend fun send(
        signer: NostrSigner,
        relayPool: RelayPool,
        dmRepo: DmRepository,
        relayListRepo: RelayListRepository?,
        eventRepo: EventRepository?,
        replyTo: NostrEvent,
        /** From [recipientOf]. Not always the author of [replyTo]. */
        recipient: String,
        content: String,
        baseTags: List<List<String>>,
        targetDifficulty: Int = 0,
        onPowProgress: ((Long) -> Unit)? = null,
        progress: PostProgress? = null,
    ): Result {
        val userPubkey = signer.pubkeyHex

        // Mine PoW on the kind 1 rumor first so its committed nonce + difficulty travel inside
        // the encrypted wrap. The recipient renders the rumor as a normal kind 1 reply with a
        // PoW badge when they decrypt — the wrap layer itself stays at difficulty 0.
        var rumorTags = baseTags
        var rumorCreatedAt = System.currentTimeMillis() / 1000
        if (targetDifficulty > 0) {
            val mined = withContext(Dispatchers.Default) {
                Nip13.mine(
                    pubkeyHex = userPubkey,
                    kind = 1,
                    content = content,
                    tags = baseTags,
                    targetDifficulty = targetDifficulty,
                    createdAt = rumorCreatedAt,
                    onProgress = onPowProgress
                )
            }
            rumorTags = mined.tags
            rumorCreatedAt = mined.createdAt
        }

        val recipientWrap = Nip17.createGiftWrapRemote(
            signer = signer,
            recipientPubkeyHex = recipient,
            message = content,
            replyTags = rumorTags,
            rumorKind = 1,
            createdAt = rumorCreatedAt
        )
        val selfWrap = Nip17.createGiftWrapRemote(
            signer = signer,
            recipientPubkeyHex = userPubkey,
            message = content,
            replyTags = rumorTags,
            rumorKind = 1,
            createdAt = rumorCreatedAt
        )

        // Recipient resolution: their kind 10050 DM relays, or — if none — their NIP-65
        // inbox (read) relays. The recipient never queries our write relays, so we don't
        // fall back to those: a wrap there would be silently lost.
        val recipientRelays: List<String> = run {
            val dmRelays = DmRelayLookup.fetch(recipient, relayPool, dmRepo).orEmpty()
            if (dmRelays.isNotEmpty()) return@run dmRelays
            if (relayListRepo != null) {
                relayListRepo.getReadRelays(recipient)?.takeIf { it.isNotEmpty() }?.let { return@run it }
                // Cache miss — fetch kind 10002 fresh from indexers, then re-check.
                PeerRelayListLookup.fetch(recipient, relayPool, relayListRepo)
                relayListRepo.getReadRelays(recipient)?.takeIf { it.isNotEmpty() }?.let { return@run it }
            }
            emptyList()
        }

        if (recipientRelays.isEmpty()) return Result(0, null)

        val recipientMsg = ClientMessage.event(recipientWrap)
        var sentCount = 0
        progress?.sending(recipientWrap)
        // The member's own copy goes out once a relay of the other person has the reply. Without that
        // it isn't sent any later either: [KeptPosts] tells the member.
        relayPool.messageSends.follow(recipientWrap.id, MessageCopy(recipient, recipientWrap, recipientRelays)) { _, first ->
            if (first) relayPool.sendOwnCopy(ClientMessage.event(selfWrap))
        }
        val queued = relayPool.followQueued(recipientMsg)
        for (url in recipientRelays) {
            if (relayPool.sendToRelayOrEphemeral(url, recipientMsg, skipBadCheck = true)) sentCount++
        }

        // It must not go out later once the member heard that it wasn't sent.
        if (sentCount == 0 && !queued.withdraw()) sentCount = 1
        queued.done()
        if (sentCount == 0) {
            relayPool.messageSends.forget(recipientWrap.id)
            return Result(0, null)
        }
        progress?.sent()

        val rumorId = NostrEvent.computeId(userPubkey, rumorCreatedAt, 1, rumorTags, content)
        val synthetic = NostrEvent(
            id = rumorId,
            pubkey = userPubkey,
            created_at = rumorCreatedAt,
            kind = 1,
            tags = rumorTags,
            content = content,
            sig = ""
        )
        eventRepo?.markPrivate(rumorId, userPubkey)
        eventRepo?.cacheEvent(synthetic)
        eventRepo?.addReplyCount(replyTo.id, rumorId)
        Nip10.getRootId(replyTo)?.takeIf { it != replyTo.id }?.let { rootId ->
            eventRepo?.addReplyCount(rootId, rumorId)
        }
        dmRepo.markGiftWrapSeen(selfWrap.id, rumorId)

        return Result(sentCount, rumorId)
    }
}
