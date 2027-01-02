package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.DmReaction
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CancellationException

/**
 * Sends a reaction to a private message, from the chat and from Notifications. The same one again
 * only goes to who it failed for, and to nobody when they all have it: it can't be taken back for
 * certain, and another app may show it twice.
 */
internal class PrivateReactions(private val pool: RelayPool, private val messages: DmRepository) {
    /**
     * @param author who wrote the message with [rumorId].
     * @param people everyone else in the chat.
     */
    suspend fun send(
        signer: NostrSigner, rumorId: String, author: String, people: List<String>, emoji: String,
        emojiUrl: String? = null, relaysOf: suspend (String) -> List<String>,
    ) {
        if (rumorId.isBlank()) return
        val me = signer.pubkeyHex
        val reaction = messages.startReaction(me, rumorId, emoji) ?: return
        try {
            // Shown at once, and only saved once it has reached someone.
            messages.findByRumorId(rumorId)?.let { (chat, _) ->
                messages.addReaction(chat, rumorId, DmReaction(me, emoji, System.currentTimeMillis() / 1000))
            }
            for (person in people) if (person !in reaction.reached) {
                val wrap = Nip17.createDmReactionRemote(signer, person, rumorId, author, emoji, emojiUrl)
                val relays = relaysOf(person)
                relays.forEach(pool::markDmDeliveryTarget)
                // Every one of them, also after the first that takes it.
                val sent = relays.count { pool.sendToRelayOrEphemeral(it, ClientMessage.event(wrap), skipBadCheck = true) }
                if (sent > 0) reaction.reached += person
            }
            if (reaction.reached.isNotEmpty() && !reaction.copied) {
                pool.sendOwnCopy(ClientMessage.event(Nip17.createDmReactionRemote(signer, me, rumorId, author, emoji, emojiUrl)))
                reaction.copied = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("PrivateReactions", "Reaction failed", e)
        } finally {
            messages.endReaction(reaction)
        }
    }
}
