package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.MuteList
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.Nip53
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.lazarus.LazarusEncryption
import cooking.zap.app.lazarus.getContentEncryption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

class MuteRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    private var aside: SharedPreferences =
        context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)

    private val _blockedPubkeys = MutableStateFlow<Set<String>>(emptySet())
    val blockedPubkeys: StateFlow<Set<String>> = _blockedPubkeys

    private val _mutedWords = MutableStateFlow<Set<String>>(emptySet())
    val mutedWords: StateFlow<Set<String>> = _mutedWords

    private val _mutedThreads = MutableStateFlow<Set<String>>(emptySet())
    val mutedThreads: StateFlow<Set<String>> = _mutedThreads

    private val _mutedHashtags = MutableStateFlow<Set<String>>(emptySet())
    val mutedHashtags: StateFlow<Set<String>> = _mutedHashtags

    // Copy-on-write + @Volatile. These are read OFF the main thread — OnlyFood's
    // confined collector calls isBlocked()/containsMutedWord(), and the main feed's
    // background processing calls isThreadMuted(). Every mutation assigns a FRESH
    // set instead of mutating in place, so a reader always iterates an immutable
    // snapshot: no torn reads, no ConcurrentModificationException. @Volatile
    // publishes the new reference to those reader threads.
    @Volatile
    private var blockedSet: Set<String> = emptySet()
    @Volatile
    private var wordSet: Set<String> = emptySet()
    @Volatile
    private var threadSet: Set<String> = emptySet()
    @Volatile
    private var hashtagSet: Set<String> = emptySet()

    /** Whether the saved list came from a checked event, and its date. */
    val date = CheckedDate({ prefs }, "mute_updated", CONTENT) { aside }

    /**
     * What this phone added and removed that the published list may not have, as "p:<pubkey>",
     * "word:<word>", "e:<thread>" or "t:<hashtag>". Blocking someone works here at once;
     * publishing waits until the list is known. So a list that arrives in between, or an old one,
     * doesn't bring back someone unblocked here or drop someone blocked here.
     */
    private var added: Set<String> = emptySet()
    private var removed: Set<String> = emptySet()
    private var changed = false

    /**
     * What nobody is known to have added here: a version before 1.10.1 saved the whole list, and
     * which of it was published can't be told. Part of [added] until [dropGuessed], and
     * kept after that until the published list says which of it goes.
     */
    private var guessed: Set<String> = emptySet()

    /**
     * [added] and [removed] were compared with the newest published list. Until then the list
     * isn't ready to be published, even if some checked list arrived: it may be an old one.
     */
    var isCompared = false
        private set

    /** The member changed something here that isn't published yet. */
    val hasUnpublished: Boolean @Synchronized get() = changed

    /** See [guessed]. */
    val hasGuessed: Boolean @Synchronized get() = guessed.isNotEmpty()

    init {
        loadFromPrefs()
    }

    /**
     * For an account without a signer, which can't read private items. A list that has some
     * isn't marked as checked, so it's read again once there is a signer.
     *
     * @param event checked by the caller. @param certain see [CheckedDate.accepts].
     */
    fun loadFromEvent(event: NostrEvent, certain: Boolean = false) {
        if (!accepts(event, certain)) return
        applyMutes(event.created_at, Nip51.parseMuteList(event), MuteList(), certain, complete = event.content.isBlank())
    }

    /** @param event checked by the caller. @param certain see [CheckedDate.accepts]. */
    suspend fun loadFromEvent(event: NostrEvent, signer: NostrSigner, certain: Boolean = false) {
        if (!accepts(event, certain)) return
        val file = prefs
        val privateMutes = if (event.content.isNotBlank()) {
            try {
                val decrypted = when (getContentEncryption(event.content)) {
                    LazarusEncryption.NIP04 -> signer.nip04Decrypt(event.content, signer.pubkeyHex)
                    else -> signer.nip44Decrypt(event.content, signer.pubkeyHex)
                }
                Json.parseToJsonElement(decrypted).jsonArray // or it isn't a list
                Nip51.parsePrivateTags(decrypted)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Without them the list would lose its private items, here and at the next edit.
                return
            }
        } else MuteList()
        if (file !== prefs) return // another account, while a signer app was asked
        applyMutes(event.created_at, Nip51.parseMuteList(event), privateMutes, certain)
    }

    private fun accepts(event: NostrEvent, certain: Boolean): Boolean {
        if (event.kind != Nip51.KIND_MUTE_LIST) return false
        // The certain read may bring the one that's here already. It still says what is published.
        return date.accepts(event.created_at, certain) || (certain && event.created_at == date.savedAt)
    }

    /**
     * Apply a mute list whose private items the caller already decrypted (a
     * Lazarus restore decrypts them for its review), so this copy covers
     * them without asking the signer again — the next mute edit rebuilds the
     * whole list from it. Threads and hashtags count too: dropping them here
     * would silently remove them on the next publish.
     */
    fun loadFromEvent(event: NostrEvent, privateTags: List<List<String>>) {
        if (!accepts(event, certain = true)) return
        // The member chose this version, so what waited here goes.
        synchronized(this) {
            added = emptySet()
            removed = emptySet()
            changed = false
            guessed = emptySet()
        }
        applyMutes(event.created_at, Nip51.parseMuteList(event), privateTags.toMuteList(), certain = true)
    }

    @Synchronized
    private fun applyMutes(createdAt: Long, publicMutes: MuteList, privateMutes: MuteList, certain: Boolean, complete: Boolean = true) {
        val listed = publicMutes.entries() + privateMutes.entries()
        use(listed + added - removed)
        if (certain && complete) {
            // One of these may be a block of their own that was never published, so they're told.
            // Written first: if the app is closed in between, the list is read again.
            if ((guessed - listed - added).isNotEmpty()) SetAsideFile.tellLater(aside, SetAsideFile.SOME_BLOCKS)
            // Only the newest list says what is published. An old one may lack a block or still have it.
            added = added - listed
            removed = removed intersect listed
            isCompared = true
            guessed = emptySet()
        }
        val editor = date.save(prefs.edit(), createdAt)
        if (!complete) date.uncheck(editor)
        save(editor)
    }

    /** What the list to publish holds. */
    @Synchronized
    fun current(): MuteList = MuteList(blockedSet, wordSet, threadSet, hashtagSet)

    /** Relays confirmed there is no published list. */
    @Synchronized
    fun confirmNone() {
        isCompared = true
        date.confirmNone()
        prefs.edit().putBoolean(COMPARED, true).apply()
    }

    /** Don't add what a version before 1.10.1 saved to the member's published list. */
    @Synchronized
    fun dropGuessed(): Boolean {
        if ((guessed intersect added).isEmpty()) return true
        if (!date.keepAside()) return false
        added = added - guessed
        save(date.note(prefs.edit()))
        return true
    }

    /**
     * Stop using a list saved before 1.10.2, and keep it apart. What the member added and
     * removed here, and isn't published yet, stays.
     */
    @Synchronized
    fun setAside(): SetAside {
        val own = added - guessed
        val hadSome = (current().entries() - own).isNotEmpty()
        if (!date.keepAside()) return SetAside.FAILED
        added = own
        guessed = emptySet()
        isCompared = true
        use(own)
        save(date.checkedWithoutDate(prefs.edit()))
        return if (hadSome) SetAside.KEPT else SetAside.EMPTY
    }

    /** [event] was signed with exactly [list]. */
    @Synchronized
    fun published(event: NostrEvent, list: MuteList) {
        if (!date.accepts(event.created_at, certain = true)) return
        if (current() == list) {
            added = emptySet()
            removed = emptySet()
            changed = false
        }
        isCompared = true
        guessed = emptySet()
        save(date.save(prefs.edit(), event.created_at))
    }

    /** created_at of the mute list this copy was built from; 0 when none. */
    fun lastUpdatedAt(): Long = date.savedAt ?: 0

    private fun MuteList.entries(): Set<String> =
        (pubkeys.map { "p:$it" } + words.map { "word:$it" } + threads.map { "e:$it" } + hashtags.map { "t:$it" }).toSet()

    private fun use(entries: Set<String>) {
        fun of(name: String) = entries.filter { it.startsWith("$name:") }.mapTo(HashSet()) { it.substringAfter(':') }
        blockedSet = of("p")
        wordSet = of("word")
        threadSet = of("e")
        hashtagSet = of("t")
        _blockedPubkeys.value = blockedSet
        _mutedWords.value = wordSet
        _mutedThreads.value = threadSet
        _mutedHashtags.value = hashtagSet
    }

    @Synchronized
    private fun change(entry: String, add: Boolean, publish: Boolean = true) {
        added = if (add) added + entry else added - entry
        guessed = guessed - entry
        removed = if (add) removed - entry else removed + entry
        if (publish) changed = true
        use(if (add) current().entries() + entry else current().entries() - entry)
        save(date.note(prefs.edit()))
    }

    fun blockUser(pubkey: String) = change("p:$pubkey", add = true)

    fun unblockUser(pubkey: String) = change("p:$pubkey", add = false)

    /** Blocked by the member, or for everyone by the app ([APP_BLOCKED_PUBKEYS]). */
    fun isBlocked(pubkey: String): Boolean = blockedSet.contains(pubkey) || isAppBlocked(pubkey)

    fun addMutedWord(word: String) = change("word:${word.lowercase()}", add = true)

    fun removeMutedWord(word: String) = change("word:${word.lowercase()}", add = false)

    fun containsMutedWord(content: String): Boolean {
        // Snapshot the volatile reference once: the set is never mutated in place,
        // so iterating this local can't observe a concurrent write.
        val words = wordSet
        if (words.isEmpty()) return false
        val lower = content.lowercase()
        return words.any { lower.contains(it) }
    }

    /** Muted threads are published with the next block or word, not by themselves. */
    fun muteThread(rootEventId: String) = change("e:$rootEventId", add = true, publish = false)

    fun unmuteThread(rootEventId: String) = change("e:$rootEventId", add = false, publish = false)

    fun isThreadMuted(rootEventId: String): Boolean = threadSet.contains(rootEventId)

    fun getBlockedPubkeys(): Set<String> = blockedSet.toSet()

    fun getMutedWords(): Set<String> = wordSet.toSet()

    fun getMutedThreads(): Set<String> = threadSet.toSet()

    fun getMutedHashtags(): Set<String> = hashtagSet.toSet()

    /**
     * Memory only. The file keeps blocks that still have to be published, for when this account
     * is back. Logging out erases it ([forget]), and a list that is still being read then is
     * not saved in it any more.
     */
    @Synchronized
    fun clear() {
        _blockedPubkeys.value = emptySet()
        _mutedWords.value = emptySet()
        _mutedThreads.value = emptySet()
        _mutedHashtags.value = emptySet()
        blockedSet = emptySet()
        wordSet = emptySet()
        threadSet = emptySet()
        hashtagSet = emptySet()
        added = emptySet()
        removed = emptySet()
        changed = false
        guessed = emptySet()
        isCompared = false
        prefs = context.getSharedPreferences(prefsName(null), Context.MODE_PRIVATE)
    }

    fun reload(pubkeyHex: String?) {
        clear()
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        aside = context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    private fun save(editor: SharedPreferences.Editor) {
        editor
            .putStringSet("blocked_pubkeys", blockedSet.toSet())
            .putStringSet("muted_words", wordSet.toSet())
            .putStringSet("muted_threads", threadSet.toSet())
            .putStringSet("muted_hashtags", hashtagSet.toSet())
            .putStringSet("unpublished_added", added.toMutableSet())
            .putStringSet("unpublished_removed", removed.toMutableSet())
            .putBoolean("unpublished_changed", changed)
            .putStringSet("unpublished_guessed", guessed.toMutableSet())
            .putBoolean(COMPARED, isCompared)
            .apply()
    }

    private fun loadFromPrefs() {
        val pubkeys = prefs.getStringSet("blocked_pubkeys", null)
        if (pubkeys != null) {
            blockedSet = pubkeys.toSet()
            _blockedPubkeys.value = blockedSet
        }
        val words = prefs.getStringSet("muted_words", null)
        if (words != null) {
            wordSet = words.toSet()
            _mutedWords.value = wordSet
        }
        val threads = prefs.getStringSet("muted_threads", null)
        if (threads != null) {
            threadSet = threads.toSet()
            _mutedThreads.value = threadSet
        }
        val hashtags = prefs.getStringSet("muted_hashtags", null)
        if (hashtags != null) {
            hashtagSet = hashtags.toSet()
            _mutedHashtags.value = hashtagSet
        }
        changed = prefs.getBoolean("unpublished_changed", false)
        isCompared = prefs.getBoolean(COMPARED, false)
        removed = prefs.getStringSet("unpublished_removed", null)?.toSet().orEmpty()
        // Saved by an earlier version, it can hold blocks the published list never got, so they
        // all stay until the member removes them or the published list has them.
        val savedAdded = prefs.getStringSet("unpublished_added", null)?.toSet()
        added = savedAdded ?: current().entries()
        guessed = if (savedAdded == null) added else prefs.getStringSet("unpublished_guessed", null)?.toSet().orEmpty()
    }

    companion object {
        private val CONTENT = listOf("blocked_pubkeys", "muted_words", "muted_threads", "muted_hashtags")

        /** Versions before 1.10.2 used "unpublished_compared", which doesn't count any more. */
        private const val COMPARED = "unpublished_compared_2"

        /**
         * Accounts blocked everywhere in the app, for every member. Kept apart from the
         * member's own [blockedSet]: that one is saved, published as their mute list and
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

        /** Erase what the phone has of [pubkeyHex]'s block list, when that account is removed. */
        fun forget(pubkeyHex: String, openPrefs: (String) -> SharedPreferences) {
            openPrefs(prefsName(pubkeyHex)).edit().clear().apply()
            // Also what was set aside of it, under these names or with a number after them.
            val aside = openPrefs(SetAsideFile.name(pubkeyHex))
            val theirs = aside.all.keys.filter { it.substringBefore(' ') in CONTENT }
            if (theirs.isNotEmpty()) aside.edit().also { theirs.forEach(it::remove) }.apply()
        }

        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_mutes_$pubkeyHex" else "wisp_mutes"
    }
}

/** Decrypted mute items a caller already holds (a Lazarus restore), as a [MuteList]. */
private fun List<List<String>>.toMuteList(): MuteList {
    val pubkeys = mutableSetOf<String>()
    val words = mutableSetOf<String>()
    val threads = mutableSetOf<String>()
    val hashtags = mutableSetOf<String>()
    for (tag in this) {
        if (tag.size < 2) continue
        when (tag[0]) {
            "p" -> pubkeys.add(tag[1])
            "word" -> words.add(tag[1])
            "e" -> threads.add(tag[1])
            "t" -> hashtags.add(tag[1])
        }
    }
    return MuteList(pubkeys, words, threads, hashtags)
}
