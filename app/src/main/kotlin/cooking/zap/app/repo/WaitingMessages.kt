package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.EncryptedMedia
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.MessageCopy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A message of the member's own that isn't known to have reached everyone: in a [room], or in a [chat]. */
@Serializable
data class WaitingMessage(
    /** Its id in the room or chat. */
    val id: String,
    /** The signed copies, also of who has it by now. */
    val copies: List<MessageCopy>,
    /** In milliseconds. After that it can't be sent again. */
    val retryUntil: Long,
    val reached: Set<String> = emptySet(),
    val room: Room? = null,
    val chat: Chat? = null,
) {
    @Serializable
    data class Room(val relayUrl: String, val groupId: String, val replyToId: String? = null)

    /** What only the member can read, so the chat can show it again. */
    @Serializable
    data class Chat(
        /** The member's own copy, for when someone has the message. */
        val own: NostrEvent,
        val content: String,
        val createdAt: Long,
        val rumorId: String,
        val replyToId: String? = null,
        val emojiMap: Map<String, String> = emptyMap(),
        val file: EncryptedMedia.EncryptedFileMetadata? = null,
    )
}

/**
 * The member's own messages that aren't known to have reached everyone, so closing the app doesn't
 * lose them. Kept encrypted, for each account. [cooking.zap.app.relay.MessageSends] says when one
 * is sent, and takes it out once it arrived or is deleted.
 *
 * When the phone can't keep them, they are only known until the app is closed.
 */
class WaitingMessages(
    private val store: UnsentGroceryStore,
    /** Reads and writes the files, one after the other. Never the main thread. */
    disk: CoroutineDispatcher = DISK,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val files = CoroutineScope(SupervisorJob() + disk)
    private val accounts = HashMap<String, Account>()

    /** One account's messages. Everything here is used with the lock on [WaitingMessages] held. */
    private inner class Account(val author: String) {
        var messages = emptyList<WaitingMessage>()
        var isRead = false
        /** The account was removed from the phone. */
        var gone = false
        val reading: Job = files.launch { read(this@Account) }
    }

    private fun account(author: String) = accounts.getOrPut(author) { Account(author) }

    private fun accountWith(id: String) = accounts.values.firstOrNull { a -> a.messages.any { it.id == id } }

    /** Waits until what was saved for this account has been read. */
    suspend fun ready(author: String) = synchronized(this) { account(author) }.reading.join()

    @Synchronized fun of(author: String): List<WaitingMessage> = account(author).messages

    @Synchronized fun add(author: String, message: WaitingMessage) =
        change(account(author)) { it.filterNot { m -> m.id == message.id } + message }

    /** Waits until this message is written, or couldn't be. */
    suspend fun written(id: String) {
        val account = synchronized(this) { accountWith(id) } ?: return
        files.launch { write(account) }.join()
    }

    /** [person] has it now. */
    @Synchronized fun reached(id: String, person: String) {
        change(accountWith(id) ?: return) { all -> all.map { if (it.id == id) it.copy(reached = it.reached + person) else it } }
    }

    @Synchronized fun remove(id: String) {
        change(accountWith(id) ?: return) { all -> all.filterNot { it.id == id } }
    }

    /** Erase what is kept for an account that is removed from the phone. */
    @Synchronized fun forget(author: String) {
        accounts.remove(author)?.gone = true
        files.launch {
            try {
                store.write(author, null)
            } catch (e: Exception) {
                Log.w(TAG, "not erased: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun change(account: Account, change: (List<WaitingMessage>) -> List<WaitingMessage>) {
        account.messages = change(account.messages)
        files.launch { write(account) }
    }

    private fun read(account: Account) {
        val found = try {
            store.read(account.author)?.let { json.decodeFromString<List<WaitingMessage>>(it) }.orEmpty()
        } catch (e: Exception) {
            // Left as it is, and nothing is written over it.
            Log.w(TAG, "not read: ${e.javaClass.simpleName}")
            return
        }
        synchronized(this) {
            account.messages = found + account.messages
            account.isRead = true
        }
    }

    /** Runs after [read], as files are used one after the other. */
    private fun write(account: Account) {
        val messages = synchronized(this) { if (account.gone || !account.isRead) return else account.messages }
        try {
            store.write(account.author, if (messages.isEmpty()) null else json.encodeToString(messages))
        } catch (e: Exception) {
            Log.w(TAG, "not written: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "WaitingMessages"
        val DISK = Dispatchers.IO.limitedParallelism(1)
    }
}
