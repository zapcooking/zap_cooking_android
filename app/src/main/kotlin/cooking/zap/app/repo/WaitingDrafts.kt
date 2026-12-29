package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * Where a draft waits on the phone until a relay has it, so it isn't lost without a
 * connection. Only signed events are kept, whose text is encrypted to the author, each under
 * its own account. A draft's delete (an empty copy, NIP-37) waits here in the same way.
 */
class WaitingDrafts(context: Context, private val keyRepo: KeyRepository) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    enum class Kept { YES, NO, DELETED }

    /**
     * Keeps [event] in place of an older version of the same draft. Not when [isDeleted],
     * which is asked here so that a delete can't come between the question and the write.
     * Not for the main thread: it is on the phone's storage when this returns.
     */
    fun keep(event: NostrEvent, isDeleted: () -> Boolean = { false }): Kept = synchronized(lock) {
        val dTag = dTag(event) ?: return Kept.NO
        if (isDeleted()) return Kept.DELETED
        // Logged out while the signer was asked. The logout clears what is here after it removes
        // the account, so nothing can be written behind it.
        if (!keyRepo.hasAccount(event.pubkey)) return Kept.NO
        val key = key(event.pubkey, dTag)
        val held = read(key)
        if (held != null && held.created_at > event.created_at) return Kept.YES
        val written = runCatching { prefs.edit().putString(key, event.toJson()).commit() }.getOrDefault(false)
        if (written) Kept.YES else Kept.NO.also { Log.w(TAG, "Couldn't keep a draft") }
    }

    fun of(author: String): List<NostrEvent> = synchronized(lock) {
        prefs.all.keys.filter { it.startsWith(key(author, "")) }.mapNotNull(::read)
    }

    fun remove(author: String, dTag: String): Unit = synchronized(lock) {
        prefs.edit().remove(key(author, dTag)).apply()
    }

    /** The draft became a post: its text needn't wait. A delete still has to reach the relays, which may have the text. */
    fun removeText(author: String, dTag: String): Unit = synchronized(lock) {
        val key = key(author, dTag)
        if (read(key)?.content != "") prefs.edit().remove(key).apply()
    }

    /** A relay has [event]: neither it nor an older version of that draft needs to wait. */
    fun relayHas(event: NostrEvent): Unit = synchronized(lock) {
        val key = key(event.pubkey, dTag(event) ?: return)
        val held = read(key) ?: return
        if (held.id == event.id || held.created_at < event.created_at) prefs.edit().remove(key).apply()
    }

    /**
     * A relay of the open account said OK to the event [id]. A version saved since then has
     * another id, and stays. So does another account's draft: its own relays may not have it.
     */
    fun confirmed(id: String): Unit = synchronized(lock) {
        val open = keyRepo.getPubkeyHex() ?: return
        val key = prefs.all.keys.firstOrNull { it.startsWith(key(open, "")) && read(it)?.id == id } ?: return
        prefs.edit().remove(key).apply()
    }

    fun clear(author: String): Unit = synchronized(lock) {
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith(key(author, "")) }.forEach { edit.remove(it) }
        edit.apply()
    }

    fun clearAll(): Unit = synchronized(lock) { prefs.edit().clear().apply() }

    /**
     * Sends a draft that was just saved or deleted. With no relay connected, a [kept] one is
     * left to [WaitingDraftSender]; otherwise the pool holds it in memory, the best it can do.
     * Not once another account is open: the relays are that account's.
     */
    suspend fun send(relayPool: RelayPool, event: NostrEvent, kept: Boolean) {
        val message = ClientMessage.event(event)
        // They may not be connected yet, such as right after launch.
        val writes = relayPool.ensureWriteRelaysConnected(2_000) > 0
        // Deleted, replaced or already sent in those seconds.
        if (kept && of(event.pubkey).none { it.id == event.id }) return
        if (keyRepo.getPubkeyHex() != event.pubkey) return
        if (writes) {
            relayPool.sendToWriteRelays(message)
        } else if (!kept || relayPool.getRelayUrls().any(relayPool::isRelayConnected)) {
            // Some accounts have no write relay that can be reached.
            relayPool.sendToAllRelays(message)
        }
    }

    private fun read(key: String): NostrEvent? =
        prefs.getString(key, null)?.let { runCatching { NostrEvent.fromJson(it) }.getOrNull() }

    private fun key(author: String, dTag: String) = "$author:$dTag"

    private fun dTag(event: NostrEvent) = event.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)

    companion object {
        private const val TAG = "WaitingDrafts"
        const val PREFS_NAME = "waiting_drafts"

        /** One for the app: the composer, the Drafts list and the sender each have their own instance. */
        private val lock = Any()
    }
}

/** Sends waiting drafts again when a relay connects, and lets go of one once a relay has it. */
class WaitingDraftSender(
    private val waiting: WaitingDrafts,
    private val relayPool: RelayPool,
    private val scope: CoroutineScope,
    private val context: CoroutineContext,
    /** The account whose relays the pool holds. Only its drafts are sent. */
    private val author: () -> String?,
) {
    /** Where the Drafts list looks: the write relays, or every relay for an account without any. */
    private fun draftRelays(): List<String> = relayPool.getWriteRelayUrls().ifEmpty { relayPool.getRelayUrls() }

    /** Call once. */
    fun start() {
        scope.launch(context) {
            relayPool.publishResults.collect { result ->
                val url = RelayConfig.normalizeForCompare(result.relayUrl)
                if (result.accepted && draftRelays().any { RelayConfig.normalizeForCompare(it) == url }) {
                    waiting.confirmed(result.eventId)
                }
            }
        }
        scope.launch(context) {
            var connected = 0
            var sending: Job? = null
            relayPool.connectedCount.collect {
                val now = draftRelays().count(relayPool::isRelayConnected)
                if (now > connected) {
                    // They tend to connect together. What was just sent gets time for its answer.
                    sending?.cancel()
                    sending = launch {
                        delay(CONNECTED_MS)
                        sendAll()
                    }
                }
                connected = now
            }
        }
    }

    /** For an account that was just opened, whose relays may be connected already. */
    fun resume() {
        scope.launch(context) { sendAll() }
    }

    private fun sendAll() {
        val open = author() ?: return
        val events = waiting.of(open)
        for (url in draftRelays().filter(relayPool::isRelayConnected)) {
            if (author() != open) return
            for (event in events) relayPool.sendToRelay(url, ClientMessage.event(event))
        }
    }

    private companion object {
        const val CONNECTED_MS = 1_500L
    }
}
