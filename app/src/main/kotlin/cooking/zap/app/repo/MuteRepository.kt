package cooking.zap.app.repo

import android.content.Context
import cooking.zap.app.nostr.MuteList
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.Nip53
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * The signed-in member's mutes, as one open copy of the app uses them. Every copy with the
 * same account shares its [AccountMutes], so a block in one counts in all of them.
 *
 * A change here shows and is saved at once. [MuteListPublisher] publishes it.
 */
class MuteRepository(private val context: Context, pubkeyHex: String? = null) {
    private val accounts = MutableStateFlow(AccountMutes.of(context, pubkeyHex))
    internal val account: AccountMutes get() = accounts.value

    // Read off the main thread too. Each is a set that never changes, so a reader always
    // sees a whole one.
    val blockedPubkeys: StateFlow<Set<String>> = Shown(accounts) { it.pubkeys }
    val mutedWords: StateFlow<Set<String>> = Shown(accounts) { it.words }
    val mutedThreads: StateFlow<Set<String>> = Shown(accounts) { it.threads }
    val mutedHashtags: StateFlow<Set<String>> = Shown(accounts) { it.hashtags }

    /** For when nobody can decrypt it, as on a watch-only account. Its public entries count. */
    fun loadFromEvent(event: NostrEvent) {
        if (event.kind != Nip51.KIND_MUTE_LIST || !account.isNew(event)) return
        if (event.content.isBlank()) account.accept(event, MuteListContents(event.tags, emptyList()))
        else account.keepUnread(event)
    }

    suspend fun loadFromEvent(event: NostrEvent, signer: NostrSigner) {
        val account = account
        if (event.kind != Nip51.KIND_MUTE_LIST || !account.isNew(event)) return
        val contents = try {
            MuteListContents.read(event, signer)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (contents != null) account.accept(event, contents) else account.keepUnread(event)
    }

    /**
     * Apply a mute list whose private items the caller already decrypted (a
     * Lazarus restore decrypts them for its review), so this copy covers
     * them without asking the signer again.
     */
    fun loadFromEvent(event: NostrEvent, privateTags: List<List<String>>) {
        if (event.kind != Nip51.KIND_MUTE_LIST || !account.isNew(event)) return
        account.accept(event, MuteListContents(event.tags, privateTags.map { tag -> JsonArray(tag.map { JsonPrimitive(it) }) }))
    }

    /** created_at of the mute list this copy was built from; 0 when none. */
    fun lastUpdatedAt(): Long = account.date

    fun blockUser(pubkey: String) = account.change(MuteItem.of(MuteItem.ACCOUNT, pubkey), add = true)

    fun unblockUser(pubkey: String) = account.change(MuteItem.of(MuteItem.ACCOUNT, pubkey), add = false)

    /** Blocked by the member, or for everyone by the app ([APP_BLOCKED_PUBKEYS]). */
    fun isBlocked(pubkey: String): Boolean = pubkey in blockedPubkeys.value || isAppBlocked(pubkey)

    fun addMutedWord(word: String) = account.change(MuteItem.of(MuteItem.WORD, word), add = true)

    fun removeMutedWord(word: String) = account.change(MuteItem.of(MuteItem.WORD, word), add = false)

    fun containsMutedWord(content: String): Boolean {
        val words = mutedWords.value
        if (words.isEmpty()) return false
        val lower = content.lowercase()
        return words.any { lower.contains(it) }
    }

    fun muteThread(rootEventId: String) = account.change(MuteItem.of(MuteItem.THREAD, rootEventId), add = true)

    fun unmuteThread(rootEventId: String) = account.change(MuteItem.of(MuteItem.THREAD, rootEventId), add = false)

    fun isThreadMuted(rootEventId: String): Boolean = rootEventId in mutedThreads.value

    fun getBlockedPubkeys(): Set<String> = blockedPubkeys.value

    fun getMutedWords(): Set<String> = mutedWords.value

    fun getMutedThreads(): Set<String> = mutedThreads.value

    fun getMutedHashtags(): Set<String> = mutedHashtags.value

    /** Nobody is signed in here. The account's own mutes stay saved, for when it's back. */
    fun clear() {
        accounts.value = AccountMutes(pubkey = null, prefs = null)
    }

    fun reload(pubkeyHex: String?) {
        accounts.value = AccountMutes.of(context, pubkeyHex)
    }

    /** [pubkeyHex] was removed from this phone, so its mutes go too. */
    fun forget(pubkeyHex: String) = AccountMutes.of(context, pubkeyHex).forget()

    companion object {
        /**
         * Accounts blocked everywhere in the app, for every member. Kept apart from the
         * member's own [blockedPubkeys]: that one is saved, published as their mute list and
         * shown on the Safety screen, and these must never be.
         */
        internal val APP_BLOCKED_PUBKEYS: Set<String> = setOf(
            // Three spam accounts, blocked 2026-12-21
            "3c0102537468870c595b65aac0e15869d18e268c055ad044c0aa40db5222b903",
            "22cdf49c0c0b39ab4d7eafb500e1ca69efa7a0c91edf418d9a848b6f18997a67",
            "e859f7912433cf3d3551e07dc31f9c964d4b464e3ff1449ddf0c2fbf8abc8d7f",
        )

        /** Keys are hex, so letter case doesn't matter. */
        fun isAppBlocked(pubkey: String): Boolean = pubkey.lowercase() in APP_BLOCKED_PUBKEYS

        /**
         * Whether [event] is by one of these accounts, or is a live stream that names one as
         * its host. A streaming service signs the stream, so its author says nothing.
         */
        fun isAppBlocked(event: NostrEvent): Boolean = isAppBlocked(event.pubkey) ||
            (event.kind == Nip53.KIND_LIVE_ACTIVITY && event.tags.any {
                it.size >= 4 && it[0] == "p" && it[3].equals("Host", ignoreCase = true) && isAppBlocked(it[1])
            })
    }
}

/** One part of what the account in use has muted. Follows it when the account changes. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalForInheritanceCoroutinesApi::class)
private class Shown(
    private val accounts: StateFlow<AccountMutes>,
    private val part: (MuteList) -> Set<String>,
) : StateFlow<Set<String>> {
    override val value: Set<String> get() = part(accounts.value.shown.value)
    override val replayCache: List<Set<String>> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<Set<String>>): Nothing {
        accounts.flatMapLatest { it.shown }.map { part(it) }.distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}
