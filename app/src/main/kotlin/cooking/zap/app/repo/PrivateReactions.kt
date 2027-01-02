package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.DmReaction
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.MessageCopy
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Sends a reaction to a private message, from the chat and from Notifications, or to a private reply
 * under a post, see [PrivateReactionPublisher]. The same one again only goes to who it failed for,
 * and to nobody when they all have it: it can't be taken back for certain, and another app may show
 * it twice.
 *
 * Someone has it once one of their relays says so. When nobody does, the reaction is taken out of
 * the chat and the member is told, see [DmRepository.reactionNotSent].
 */
internal class PrivateReactions(private val pool: RelayPool, private val messages: DmRepository) {
    /**
     * Goes on when the member leaves the screen: the reaction already shows.
     *
     * @param author who wrote the message with [rumorId].
     * @param people everyone else in the chat.
     * @param kind of the message: 1 for a reply under a post.
     * @param onSent once the first of them has it, also late, with when the member reacted. Only
     * while the account is in use.
     */
    fun send(
        signer: NostrSigner, rumorId: String, author: String, people: List<String>, emoji: String,
        emojiUrl: String? = null, kind: Int = 14, onSent: (createdAt: Long) -> Unit = {},
        relaysOf: suspend (String) -> List<String>,
    ) {
        if (rumorId.isBlank()) return
        val session = messages.session
        val reaction = messages.startReaction(signer.pubkeyHex, rumorId, emoji) ?: return
        pool.messageSends.inBackground { send(signer, session, reaction, author, people, emojiUrl, kind, onSent, relaysOf) }
    }

    private suspend fun send(
        signer: NostrSigner, session: Int, reaction: DmRepository.OwnReaction, author: String, people: List<String>,
        emojiUrl: String?, kind: Int, onSent: (Long) -> Unit, relaysOf: suspend (String) -> List<String>,
    ) {
        val me = signer.pubkeyHex
        val sends = pool.messageSends
        var followed = false
        try {
            val now = System.currentTimeMillis() / 1000
            // Nor one dated in the future, because the phone's clock was ahead.
            if (now - reaction.createdAt !in -AHEAD_S..sends.retryForMs / 1000) {
                reaction.signed.clear()
                reaction.createdAt = now
            }
            // Shown at once, and only saved once someone has it.
            messages.findByRumorId(reaction.rumorId)?.let { (chat, _) ->
                messages.addReaction(chat, reaction.rumorId, DmReaction(me, reaction.emoji, reaction.createdAt))
            }
            // Side by side: one lookup takes some seconds.
            val relays = coroutineScope {
                people.distinct().filter { it !in reaction.reached }.map { async { it to relaysOf(it) } }.awaitAll()
            }.filter { it.second.isNotEmpty() }
            if (relays.isEmpty()) return
            suspend fun copyFor(person: String) = reaction.signed[person]
                ?: Nip17.createGiftWrappedReactionRemote(signer, person, reaction.rumorId, author, kind, reaction.emoji, emojiUrl, reaction.createdAt)
                    .also { reaction.signed[person] = it }
            val copies = relays.map { (person, urls) -> MessageCopy(person, copyFor(person), urls) }
            val own = if (reaction.copied) null else ClientMessage.event(copyFor(me))
            messages.ifStill(me, session) {
                // Someone may have it after all since the last try.
                val missing = copies.filter { it.person !in reaction.reached }
                if (missing.isEmpty()) return@ifStill
                followed = true
                missing.flatMap { it.relays }.forEach(pool::markDmDeliveryTarget)
                sends.deliver("reaction:${reaction.rumorId}:${reaction.emoji}", missing, onReached = { person ->
                    messages.reactionReached(me, reaction, person)
                    if (own != null && !reaction.copied) {
                        reaction.copied = true
                        pool.sendOwnCopy(own)
                        val at = reaction.createdAt
                        sends.inBackground { messages.ifStill(me, session) { onSent(at) } }
                    }
                }, onOver = { messages.endReaction(me, reaction) })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("PrivateReactions", "Reaction failed", e)
        } finally {
            if (!followed) messages.endReaction(me, reaction)
        }
    }

    private companion object {
        /** How far a clock can be off without it mattering. */
        const val AHEAD_S = 5 * 60L
    }
}
