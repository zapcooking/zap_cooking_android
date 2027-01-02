package cooking.zap.app.repo

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.MessageCopy
import cooking.zap.app.relay.RelayPool

/** The member's own messages in chat rooms. [RelayPool.messageSends] says how it goes with each. */
internal class RoomMessages(private val pool: RelayPool, private val rooms: GroupRepository) {
    private val sends get() = pool.messageSends

    /** @return false when the member changed accounts while [event] was signed. Nothing was sent then. */
    fun send(relayUrl: String, groupId: String, event: NostrEvent, replyToId: String?): Boolean {
        val message = WaitingMessage(
            event.id, listOf(MessageCopy(groupId, event, listOf(relayUrl))), sends.retryUntil(),
            room = WaitingMessage.Room(relayUrl, groupId, replyToId),
        )
        return rooms.ifListOf(event.pubkey) {
            show(message, message.room!!)
            sends.kept?.add(event.pubkey, message)
            sends.send(message.id, message.copies, message.retryUntil) { _, _ -> rooms.markSent(relayUrl, groupId, event.id) }
        }
    }

    /** Shows what still waited for [me] when the app was closed, as not sent. */
    suspend fun restore(me: String) {
        val kept = sends.kept ?: return
        kept.ready(me)
        rooms.ifListOf(me) {
            for (message in kept.of(me)) {
                val (relayUrl, groupId) = message.room ?: continue
                if (sends.isFollowed(message.id)) continue
                val room = rooms.getRoom(relayUrl, groupId)
                // They left the room, or its relay has the message: only those it has are saved with the room.
                if (room == null || room.messages.any { it.id == message.id }) {
                    kept.remove(message.id)
                    continue
                }
                show(message, message.room)
                sends.restore(message) { _, _ -> rooms.markSent(relayUrl, groupId, message.id) }
            }
        }
    }

    private fun show(message: WaitingMessage, room: WaitingMessage.Room) {
        val event = message.copies.single().event
        rooms.addMessage(room.relayUrl, room.groupId, GroupMessage(
            id = event.id,
            senderPubkey = event.pubkey,
            content = event.content,
            createdAt = event.created_at,
            replyToId = room.replyToId,
        ), unsent = true)
    }
}
