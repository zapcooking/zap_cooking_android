package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.BookmarkSet
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class BookmarkSetRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    private var aside: SharedPreferences =
        context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    /** Which saved lists came from a checked event. */
    private val checked = CheckedSets({ prefs }, "bookmark_sets_checked", listOf("bookmark_sets", "signed_bookmark_sets")) { aside }

    private val bookmarkSets = mutableMapOf<String, BookmarkSet>()

    /** The member's own lists as they signed them, by name. */
    private val signedLists = HashMap<String, SignedList>()

    private val _ownSets = MutableStateFlow<List<BookmarkSet>>(emptyList())
    val ownSets: StateFlow<List<BookmarkSet>> = _ownSets

    private val _allListedEventIds = MutableStateFlow<Set<String>>(emptySet())
    val allListedEventIds: StateFlow<Set<String>> = _allListedEventIds

    private var ownerPubkey: String? = null

    init {
        loadFromPrefs()
    }

    fun setOwner(pubkey: String) {
        ownerPubkey = pubkey
        refreshOwnSets()
    }

    /**
     * @param event checked by the caller. @param certain see [CheckedDate.accepts].
     * @param complete false when its private part couldn't be read, so it's read again before a change.
     */
    @Synchronized
    fun updateFromEvent(event: NostrEvent, decryptedContent: String? = null, certain: Boolean = false, complete: Boolean = true) {
        val set = Nip51.parseBookmarkSet(event, decryptedContent) ?: return
        val key = "${event.pubkey}:${set.dTag}"
        val existing = bookmarkSets[key]
        val isOwn = event.pubkey == ownerPubkey
        if (isOwn) {
            if (!checked.accepts(set.dTag, existing?.createdAt, set.createdAt, certain)) return
            if (complete) checked.mark(set.dTag, set.createdAt) else checked.unmark(set.dTag)
            signedLists[set.dTag] = SignedList.of(event, decryptedContent)
        } else if (existing != null && existing.createdAt >= set.createdAt) return
        // An earlier version signs an emptied private set without a private part. Only the copy
        // here says that it's private, and it stays so for what's added next.
        val isEmptied = isOwn && existing?.isPrivate == true && event.content.isBlank() &&
            set.eventIds.isEmpty() && set.coordinates.isEmpty() && set.hashtags.isEmpty()
        bookmarkSets[key] = if (isEmptied) set.copy(isPrivate = true) else set
        refreshOwnSets()
    }

    fun getSet(pubkey: String, dTag: String): BookmarkSet? {
        return bookmarkSets["$pubkey:$dTag"]
    }

    /** Remove a set from local state (after sending deletion event to relays). */
    fun removeSet(pubkey: String, dTag: String) {
        bookmarkSets.remove("$pubkey:$dTag")
        if (pubkey == ownerPubkey) signedLists.remove(dTag)
        refreshOwnSets()
    }

    fun getAllSetsForUser(pubkey: String): List<BookmarkSet> {
        return bookmarkSets.values.filter { it.pubkey == pubkey }
    }

    fun clear() {
        bookmarkSets.clear()
        signedLists.clear()
        _ownSets.value = emptyList()
        _allListedEventIds.value = emptySet()
        ownerPubkey = null
    }

    fun reload(pubkeyHex: String?) {
        clear()
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        aside = context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    /**
     * The list as they signed it, or null when there is none, or when an earlier version saved it:
     * that didn't say what was private, so it's read again before a change.
     */
    @Synchronized
    fun signed(pubkey: String, dTag: String): SignedList? = if ("$pubkey:$dTag" in bookmarkSets) signedLists[dTag] else null

    /** Names of the lists of [pubkey] saved by a version that didn't check them, or didn't keep private entries apart. */
    @Synchronized
    fun unchecked(pubkey: String): List<String> =
        bookmarkSets.values.filter { it.pubkey == pubkey && !checked.isChecked(it.dTag, it.createdAt) }.map { it.dTag }

    /**
     * Relays confirmed there is no such list: what's saved stays, with no date. When it isn't known
     * which entries were private, all of them are from now on, and the title.
     */
    @Synchronized
    fun confirmNone(pubkey: String, dTag: String) {
        val key = "$pubkey:$dTag"
        val list = bookmarkSets[key] ?: return
        bookmarkSets[key] = list.copy(createdAt = 0, isPrivate = list.isPrivate || dTag !in signedLists)
        signedLists.getOrPut(dTag) {
            val title = list.name.takeIf { it != dTag }?.let { listOf("title", it) }
            SignedList(listOf(listOf("d", dTag)), "", listOfNotNull(title) + list.eventIds.map { e -> listOf("e", e) } + list.coordinates.map { a -> listOf("a", a) } + list.hashtags.map { t -> listOf("t", t) })
        }
        checked.mark(dTag, 0)
        refreshOwnSets()
    }

    /** The saved one isn't the newest after all, see [OwnRecord.forgetCheck]. */
    @Synchronized
    fun forgetCheck(dTag: String) = checked.unmark(dTag)

    private fun refreshOwnSets() {
        val owner = ownerPubkey ?: return
        val own = bookmarkSets.values.filter { it.pubkey == owner }.sortedBy { it.name }
        _ownSets.value = own
        _allListedEventIds.value = own.flatMapTo(mutableSetOf()) { it.eventIds }
        saveToPrefs(own)
    }

    private fun saveToPrefs(sets: List<BookmarkSet>) {
        val serializable = sets.map {
            SerializableBookmarkSet(
                it.pubkey, it.dTag, it.name,
                it.eventIds.toList(), it.coordinates.toList(), it.hashtags.toList(),
                it.createdAt, it.isPrivate
            )
        }
        checked.save(prefs.edit(), sets.associate { it.dTag to it.createdAt })
            .putString("bookmark_sets", json.encodeToString(serializable))
            .putString("signed_bookmark_sets", json.encodeToString(signedLists.toMap())).apply()
    }

    private fun loadFromPrefs() {
        checked.load()
        try {
            prefs.getString("signed_bookmark_sets", null)?.let { signedLists += json.decodeFromString<Map<String, SignedList>>(it) }
        } catch (_: Exception) {}
        val str = prefs.getString("bookmark_sets", null) ?: return
        try {
            val serializable = json.decodeFromString<List<SerializableBookmarkSet>>(str)
            for (s in serializable) {
                val bs = BookmarkSet(
                    s.pubkey, s.dTag, s.name,
                    s.eventIds.toSet(), s.coordinates.toSet(), s.hashtags.toSet(),
                    s.createdAt, s.isPrivate
                )
                bookmarkSets["${s.pubkey}:${s.dTag}"] = bs
                // Its private entries weren't kept apart, so it's read again before a change.
                if (s.dTag !in signedLists) checked.unmark(s.dTag)
            }
        } catch (_: Exception) {}
    }

    @Serializable
    private data class SerializableBookmarkSet(
        val pubkey: String,
        val dTag: String,
        val name: String,
        val eventIds: List<String>,
        val coordinates: List<String>,
        val hashtags: List<String>,
        val createdAt: Long,
        val isPrivate: Boolean = false
    )

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_bookmark_sets_$pubkeyHex" else "wisp_bookmark_sets"
    }
}
