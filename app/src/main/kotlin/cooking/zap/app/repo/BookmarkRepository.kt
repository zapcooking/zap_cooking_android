package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class BookmarkRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    private var aside: SharedPreferences =
        context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)

    private val _bookmarkedIds = MutableStateFlow<Set<String>>(emptySet())
    val bookmarkedIds: StateFlow<Set<String>> = _bookmarkedIds

    private var idSet = HashSet<String>()
    private var coordinateSet = HashSet<String>()
    private var hashtagSet = HashSet<String>()

    /** Whether the saved list came from a checked event, and its date. */
    val date = CheckedDate({ prefs }, "bookmark_updated", listOf("bookmark_ids", "bookmark_coords", "bookmark_hashtags")) { aside }

    /** Told after the list changed. */
    @Volatile var onChange: (() -> Unit)? = null

    /** The list as they signed it. Declared before it's loaded below. */
    private var signedList: SignedList? = null

    init {
        loadFromPrefs()
    }

    /**
     * The list as they signed it, or null when there is none, or when an earlier version saved it:
     * that didn't say what was private, so it's read again before a change.
     */
    @Synchronized
    fun signed(): SignedList? = signedList

    /** Stop using a list saved before 1.10.2, and keep it apart. */
    @Synchronized
    fun setAside(): SetAside {
        val hadSome = idSet.isNotEmpty() || coordinateSet.isNotEmpty() || hashtagSet.isNotEmpty() ||
            signedList?.content?.isNotBlank() == true
        if (!date.setAside(more = listOf("signed_bookmarks"))) return SetAside.FAILED
        clear()
        return if (hadSome) SetAside.KEPT else SetAside.EMPTY
    }

    /**
     * Relays confirmed there is no such list: what's saved stays, with no date. When it isn't known
     * which entries were private, all of them are from now on.
     */
    @Synchronized
    fun confirmNone() {
        date.confirmNone()
        if (signedList != null || date.savedAt == null) return
        signedList = SignedList(
            emptyList(), "",
            idSet.map { listOf("e", it) } + coordinateSet.map { listOf("a", it) } + hashtagSet.map { listOf("t", it) },
        )
        saveToPrefs(0)
    }

    /**
     * @param event checked by the caller. @param certain see [CheckedDate.accepts].
     * @param privateText its decrypted private part, or null when that couldn't be read. Then it
     *   stays in the list, but isn't shown.
     */
    @Synchronized
    fun loadFromEvent(event: NostrEvent, privateText: String? = null, certain: Boolean = false) {
        if (event.kind != Nip51.KIND_BOOKMARK_LIST) return
        if (!date.accepts(event.created_at, certain)) return
        val bookmarkList = Nip51.parseBookmarkList(event)
        val signed = SignedList.of(event, privateText).also { signedList = it }
        val privateTags = signed.privateTags.orEmpty()
        idSet = HashSet(bookmarkList.eventIds + privateTags.filter { it.size >= 2 && it[0] == "e" }.map { it[1] })
        coordinateSet = HashSet(bookmarkList.coordinates + privateTags.filter { it.size >= 2 && it[0] == "a" }.map { it[1] })
        hashtagSet = HashSet(bookmarkList.hashtags + privateTags.filter { it.size >= 2 && it[0] == "t" }.map { it[1] })
        _bookmarkedIds.value = idSet.toSet()
        saveToPrefs(event.created_at)
    }

    fun isBookmarked(eventId: String): Boolean = idSet.contains(eventId)

    /** created_at of the bookmark list this copy was built from; 0 when none. */
    fun lastUpdatedAt(): Long = date.savedAt ?: 0

    fun getBookmarkedIds(): Set<String> = idSet.toSet()
    fun getCoordinates(): Set<String> = coordinateSet.toSet()
    fun getHashtags(): Set<String> = hashtagSet.toSet()

    /** The private part of this version could be read after all. */
    @Synchronized
    fun privatePartRead(list: SignedList, privateText: String) {
        val tags = Nip51.parsePrivateTagsOrNull(privateText) ?: return
        if (list != signedList) return
        signedList = list.copy(privateTags = tags)
        fun values(type: String) = tags.filter { it.size >= 2 && it[0] == type }.map { it[1] }
        idSet = HashSet(idSet + values("e"))
        coordinateSet = HashSet(coordinateSet + values("a"))
        hashtagSet = HashSet(hashtagSet + values("t"))
        _bookmarkedIds.value = idSet.toSet()
        saveToPrefs(date.savedAt ?: 0)
    }

    fun clear() {
        signedList = null
        _bookmarkedIds.value = emptySet()
        idSet = HashSet()
        coordinateSet = HashSet()
        hashtagSet = HashSet()
    }

    fun reload(pubkeyHex: String?) {
        clear()
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        aside = context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    private fun saveToPrefs(createdAt: Long) {
        date.save(prefs.edit(), createdAt)
            .putStringSet("bookmark_ids", idSet.toSet())
            .putStringSet("bookmark_coords", coordinateSet.toSet())
            .putStringSet("bookmark_hashtags", hashtagSet.toSet())
            .putString("signed_bookmarks", signedList?.let { Json.encodeToString(it) })
            .apply()
        onChange?.invoke()
    }

    private fun loadFromPrefs() {
        val ids = prefs.getStringSet("bookmark_ids", null)
        if (ids != null) {
            idSet = HashSet(ids)
            _bookmarkedIds.value = idSet.toSet()
        }
        val coords = prefs.getStringSet("bookmark_coords", null)
        if (coords != null) coordinateSet = HashSet(coords)
        val tags = prefs.getStringSet("bookmark_hashtags", null)
        if (tags != null) hashtagSet = HashSet(tags)
        signedList = try {
            prefs.getString("signed_bookmarks", null)?.let { Json.decodeFromString<SignedList>(it) }
        } catch (_: Exception) {
            null
        }
        // Its private entries weren't kept apart, so it's read again before a change.
        if (signedList == null && date.savedAt != null) date.forgetCheck()
    }

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_bookmarks_$pubkeyHex" else "wisp_bookmarks"
    }
}
