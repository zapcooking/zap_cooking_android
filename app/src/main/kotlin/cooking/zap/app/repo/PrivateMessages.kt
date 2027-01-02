package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.DmMessage
import cooking.zap.app.nostr.EncryptedMedia
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.MessageCopy
import cooking.zap.app.relay.RelayPool

/**
 * Where [pubkey] gets private messages: the relays they chose for that, or else the ones they
 * read, or else the ones they write to, or else the member's own. Without an answer, the ones
 * this phone already knew they chose still count before any of the others.
 *
 * The member's own only count when relays answered that there are no others. Empty when no relay
 * answered and nothing was known: then a message isn't sent, and can be tried again.
 *
 * @param savedIsEnough looks up only what this phone doesn't know yet.
 */
internal suspend fun messageRelaysOf(
    pubkey: String, pool: RelayPool, messages: DmRepository, lists: RelayListRepository?,
    savedIsEnough: Boolean = false,
): List<String> {
    val chosen = DmRelayLookup.fetch(pubkey, pool, messages, forceRefresh = !savedIsEnough)
    if (!chosen.isNullOrEmpty()) return chosen
    messages.getCachedDmRelays(pubkey)?.let { return it }
    val answered = lists == null || savedIsEnough && lists.hasRelayList(pubkey) || PeerRelayListLookup.fetch(pubkey, pool, lists)
    return lists?.getReadRelays(pubkey)?.takeIf { it.isNotEmpty() }
        ?: lists?.getWriteRelays(pubkey)?.takeIf { it.isNotEmpty() }
        ?: if (chosen != null && answered) pool.getWriteRelayUrls() else emptyList()
}

/** The member's own copy goes to their message relays, or to the ones they write to. */
internal fun RelayPool.sendOwnCopy(message: String) {
    if (hasDmRelays()) sendToDmRelays(message) else sendToWriteRelays(message)
}

/**
 * A private message for everyone in a chat. It's signed for all of them first, then shown in the
 * chat, and then sent. [RelayPool.messageSends] says how that goes.
 *
 * It's saved on the phone, and the member's own copy goes out, once a relay of one of them has it.
 */
internal class PrivateMessages(
    private val pool: RelayPool,
    private val messages: DmRepository,
    private val lists: RelayListRepository?,
) {
    /**
     * @param people with their relays. The first one is named in the message, and [tags] has the others.
     * @param difficulty of the proof of work, for the first person and the member's own copy.
     * @return false when the member changed accounts while it was signed. Nothing was sent then.
     */
    suspend fun send(
        signer: NostrSigner,
        people: Map<String, List<String>>,
        content: String,
        tags: List<List<String>> = emptyList(),
        kind: Int = 14,
        difficulty: Int = 0,
        onProgress: ((Long) -> Unit)? = null,
        replyToId: String? = null,
        emojiMap: Map<String, String> = emptyMap(),
        file: EncryptedMedia.EncryptedFileMetadata? = null,
    ): Boolean {
        val me = signer.pubkeyHex
        val session = messages.session
        val first = people.keys.first()
        // The same for everyone, so they all get the same message id.
        val createdAt = System.currentTimeMillis() / 1000
        suspend fun copyFor(pubkey: String) = Nip17.createGiftWrapRemote(
            signer = signer,
            recipientPubkeyHex = pubkey,
            message = content,
            replyTags = tags,
            rumorPTag = first,
            rumorKind = kind,
            targetDifficulty = if (pubkey == first || pubkey == me) difficulty else 0,
            onProgress = onProgress.takeIf { pubkey == first },
            createdAt = createdAt,
        )
        val copies = people.map { (person, relays) -> MessageCopy(person, copyFor(person), relays) }
        val own = copyFor(me)

        val key = DmRepository.conversationKey(people.keys.toList() + me)
        val message = DmMessage(
            id = "${own.id}:$createdAt",
            senderPubkey = me,
            content = content,
            createdAt = createdAt,
            giftWrapId = own.id,
            rumorId = Nip17.computeRumorId(Nip17.buildRumor(me, content, first, tags, kind, createdAt)),
            replyToId = replyToId,
            participants = people.keys.toList(),
            emojiMap = emojiMap,
            encryptedFileMetadata = file,
        )
        return messages.ifStill(me, session) {
            messages.addMessage(message, key, unsent = true)
            // So the pool knows who may ask for a login.
            people.values.flatten().forEach(pool::markDmDeliveryTarget)
            pool.messageSends.send(message.id, copies, relaysNow = { person ->
                messageRelaysOf(person, pool, messages, lists).onEach(pool::markDmDeliveryTarget)
            }) { url, isFirst ->
                messages.markSent(key, message.id, url)
                if (isFirst) pool.sendOwnCopy(ClientMessage.event(own))
            }
        }
    }
}
