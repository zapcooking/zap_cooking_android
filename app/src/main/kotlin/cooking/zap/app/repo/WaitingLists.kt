package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/** Which signed version of a list. [id] is null when only its date is known. */
@Serializable
data class SignedVersion(val at: Long, val id: String? = null) {
    fun isOf(event: NostrEvent) = if (id != null) id == event.id else at == event.created_at
}

/** A new version of one of the member's lists that no relay is known to have. */
@Serializable
data class WaitingList(
    val event: NostrEvent,
    val name: String,
    /** What the member calls it. */
    val title: String,
    /** The version the first waiting change was made from. Null when there was none. */
    val base: SignedVersion?,
    /** Date of the member's newest deletion of it that was known then. */
    val deletedAt: Long = 0,
    /** Ids of the versions this one took the place of, which a relay may have got after all. */
    val earlier: List<String> = emptyList(),
    /** Relays it goes to besides the member's own. */
    val alsoTo: List<String> = emptyList(),
    /** Something in it was changed by the member, and not just by the app. */
    val byMember: Boolean = true,
)

/** A change that wasn't sent, because the list was changed or deleted somewhere else. */
@Serializable
data class ReplacedList(val kind: Int, val name: String, val title: String, val deleted: Boolean)

/**
 * The member's own lists that were signed here and that no relay is known to have, so closing the
 * app doesn't lose them. [OwnLists] says when one may be sent. Kept encrypted, for each account.
 *
 * When the phone can't keep them, they are only known until the app is closed.
 */
class WaitingLists(
    private val store: UnsentGroceryStore,
    /** Reads and writes the files, one after the other. Never the main thread. */
    disk: CoroutineDispatcher = DISK,
) {
    @Serializable
    private data class Stored(
        val waiting: List<WaitingList> = emptyList(),
        val replaced: List<ReplacedList> = emptyList(),
        /** The newest version of each list this phone has, by kind and name. */
        val versions: Map<String, SignedVersion> = emptyMap(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val files = CoroutineScope(SupervisorJob() + disk)
    private val accounts = HashMap<String, Account>()
    /** Event to account, for every waiting one. */
    private val owners = ConcurrentHashMap<String, String>()

    /** One account's lists. Everything here is used with the lock on [WaitingLists] held. */
    private inner class Account(val author: String) {
        var saved = Stored()
        var isRead = false
        /** The account was removed from the phone. */
        var gone = false
        val reading: Job = files.launch { read(this@Account) }
    }

    private fun account(author: String) = accounts.getOrPut(author) { Account(author) }

    /** Waits until what was saved for this account has been read. */
    suspend fun ready(author: String) = synchronized(this) { account(author) }.reading.join()

    @Synchronized fun of(author: String): List<WaitingList> = account(author).saved.waiting

    fun find(author: String, kind: Int, name: String): WaitingList? = of(author).firstOrNull { it.isAt(kind, name) }

    /** What the member wasn't told about yet. */
    @Synchronized fun replaced(author: String): List<ReplacedList> = account(author).saved.replaced

    /** The id of the version with this date that the phone has of a list, when it's known. */
    @Synchronized
    fun version(author: String, kind: Int, name: String, at: Long) =
        account(author).saved.versions["$kind:$name"]?.takeIf { it.at == at } ?: SignedVersion(at)

    /** The phone has this version of a list now. @param certain it took the place of the one that was there. */
    @Synchronized
    fun has(event: NostrEvent, name: String, certain: Boolean) {
        val key = "${event.kind}:$name"
        // Otherwise another one with the same date isn't used, so it isn't the one that's here.
        if (!certain && account(event.pubkey).saved.versions[key]?.at == event.created_at) return
        change(event.pubkey) { it.copy(versions = it.versions + (key to SignedVersion(event.created_at, event.id))) }
    }

    /** Keep [list] in place of the one that waits. Returns once it's written, or couldn't be. */
    suspend fun keep(list: WaitingList) {
        val author = list.event.pubkey
        synchronized(this) {
            change(author) { s ->
                s.copy(
                    waiting = s.waiting.filterNot { it.isAt(list.event.kind, list.name) } + list,
                    versions = s.versions + ("${list.event.kind}:${list.name}" to SignedVersion(list.event.created_at, list.event.id)),
                )
            }
        }
        written(author)
    }

    /** Whose waiting list this event is. Null when it isn't one. */
    fun ownerOf(eventId: String): String? = owners[eventId]

    /** A relay has this event, by its own answer or by sending it to us. Returns the list if it waited. */
    fun confirmed(eventId: String): WaitingList? {
        val author = owners[eventId] ?: return null
        return synchronized(this) {
            of(author).firstOrNull { it.event.id == eventId }?.also { list -> change(author) { s -> s.copy(waiting = s.waiting - list) } }
        }
    }

    /** [list] won't be sent. The member is told [replaced]. */
    suspend fun drop(list: WaitingList, replaced: ReplacedList?) {
        synchronized(this) {
            change(list.event.pubkey) { s ->
                s.copy(waiting = s.waiting - list, replaced = s.replaced.filterNot { it == replaced } + listOfNotNull(replaced))
            }
        }
        written(list.event.pubkey)
    }

    /** The member deleted a list at this time. */
    @Synchronized
    fun deleted(author: String, kind: Int, name: String, at: Long) = change(author) { s ->
        s.copy(waiting = s.waiting.filterNot { it.isAt(kind, name) && it.event.created_at <= at })
    }

    @Synchronized
    fun told(author: String, what: List<ReplacedList>) = change(author) { it.copy(replaced = it.replaced - what.toSet()) }

    /** Erase what is kept for an account that is removed from the phone. */
    @Synchronized
    fun forget(author: String) {
        accounts.remove(author)?.gone = true
        owners.values.removeAll { it == author }
        files.launch {
            try {
                store.write(author, null)
            } catch (e: Exception) {
                Log.w(TAG, "not erased: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun WaitingList.isAt(kind: Int, name: String) = event.kind == kind && this.name == name

    private fun change(author: String, change: (Stored) -> Stored) {
        val account = account(author)
        val changed = change(account.saved)
        if (changed == account.saved) return
        account.saved = changed
        watch(account)
        files.launch { write(account) }
    }

    private fun watch(account: Account) {
        val ids = account.saved.waiting.map { it.event.id }
        owners.entries.removeAll { it.value == account.author && it.key !in ids }
        ids.forEach { owners[it] = account.author }
    }

    private fun read(account: Account) {
        val found = try {
            store.read(account.author)?.let { json.decodeFromString<Stored>(it) } ?: Stored()
        } catch (e: Exception) {
            // Left as it is, and nothing is written over it.
            Log.w(TAG, "not read: ${e.javaClass.simpleName}")
            return
        }
        synchronized(this) {
            if (account.gone) return
            // Only versions are noted before this is over: every change waits for it.
            account.saved = account.saved.copy(
                waiting = found.waiting, replaced = found.replaced, versions = found.versions + account.saved.versions,
            )
            account.isRead = true
            watch(account)
        }
    }

    private suspend fun written(author: String) {
        val account = synchronized(this) { accounts[author] } ?: return
        files.launch { write(account) }.join()
    }

    /** Runs after [read], as files are used one after the other. */
    private fun write(account: Account) {
        val saved = synchronized(this) { if (account.gone || !account.isRead) return else account.saved }
        try {
            store.write(account.author, json.encodeToString(saved))
        } catch (e: Exception) {
            Log.w(TAG, "not written: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "WaitingLists"
        val DISK = Dispatchers.IO.limitedParallelism(1)
    }
}
