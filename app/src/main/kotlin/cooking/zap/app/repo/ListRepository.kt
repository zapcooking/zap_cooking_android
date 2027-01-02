package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.FollowSet
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class ListRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    private var aside: SharedPreferences =
        context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    /** Which saved lists came from a checked event. */
    private val checked = CheckedSets({ prefs }, "follow_sets_checked", listOf("follow_sets", "signed_follow_sets")) { aside }

    private val followSets = mutableMapOf<String, FollowSet>()

    /** The member's own lists as they signed them, by name. */
    private val signedLists = HashMap<String, SignedList>()

    private val _ownLists = MutableStateFlow<List<FollowSet>>(emptyList())
    val ownLists: StateFlow<List<FollowSet>> = _ownLists

    private val _selectedList = MutableStateFlow<FollowSet?>(null)
    val selectedList: StateFlow<FollowSet?> = _selectedList

    private var ownerPubkey: String? = null

    init {
        loadFromPrefs()
    }

    fun setOwner(pubkey: String) {
        ownerPubkey = pubkey
        refreshOwnLists()
    }

    /**
     * @param event checked by the caller. @param certain see [CheckedDate.accepts].
     * @param complete false when its private part couldn't be read, so it's read again before a change.
     */
    @Synchronized
    fun updateFromEvent(event: NostrEvent, decryptedContent: String? = null, certain: Boolean = false, complete: Boolean = true) {
        val followSet = Nip51.parseFollowSet(event, decryptedContent) ?: return
        val key = "${event.pubkey}:${followSet.dTag}"
        val existing = followSets[key]
        val isOwn = event.pubkey == ownerPubkey
        if (isOwn) {
            if (!checked.accepts(followSet.dTag, existing?.createdAt, followSet.createdAt, certain)) return
            if (complete) checked.mark(followSet.dTag, followSet.createdAt) else checked.unmark(followSet.dTag)
            signedLists[followSet.dTag] = SignedList.of(event, decryptedContent)
        } else if (existing != null && existing.createdAt >= followSet.createdAt) return
        followSets[key] = followSet
        refreshOwnLists()
        // Update selected list if it matches
        val sel = _selectedList.value
        if (sel != null && sel.pubkey == followSet.pubkey && sel.dTag == followSet.dTag) {
            _selectedList.value = followSet
        }
    }

    fun selectList(followSet: FollowSet?) {
        _selectedList.value = followSet
    }

    fun getListMembers(pubkey: String, dTag: String): Set<String> {
        return followSets["$pubkey:$dTag"]?.members ?: emptySet()
    }

    fun getList(pubkey: String, dTag: String): FollowSet? {
        return followSets["$pubkey:$dTag"]
    }

    /** Remove a list from local state (after sending deletion event to relays). */
    fun removeList(pubkey: String, dTag: String) {
        followSets.remove("$pubkey:$dTag")
        if (pubkey == ownerPubkey) signedLists.remove(dTag)
        val sel = _selectedList.value
        if (sel != null && sel.pubkey == pubkey && sel.dTag == dTag) {
            _selectedList.value = null
        }
        refreshOwnLists()
    }

    fun getAllListsForUser(pubkey: String): List<FollowSet> {
        return followSets.values.filter { it.pubkey == pubkey }
    }

    fun clear() {
        followSets.clear()
        signedLists.clear()
        _ownLists.value = emptyList()
        _selectedList.value = null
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
    fun signed(pubkey: String, dTag: String): SignedList? = if ("$pubkey:$dTag" in followSets) signedLists[dTag] else null

    /** Names of the lists of [pubkey] saved by a version that didn't check them, or didn't keep private entries apart. */
    @Synchronized
    fun unchecked(pubkey: String): List<String> =
        followSets.values.filter { it.pubkey == pubkey && !checked.isChecked(it.dTag, it.createdAt) }.map { it.dTag }

    /**
     * Relays confirmed there is no such list: what's saved stays, with no date. When it isn't known
     * which entries were private, all of them are from now on, and the title.
     */
    @Synchronized
    fun confirmNone(pubkey: String, dTag: String) {
        val key = "$pubkey:$dTag"
        val list = followSets[key] ?: return
        followSets[key] = list.copy(createdAt = 0, isPrivate = list.isPrivate || dTag !in signedLists)
        signedLists.getOrPut(dTag) {
            val title = list.name.takeIf { it != dTag }?.let { listOf("title", it) }
            SignedList(listOf(listOf("d", dTag)), "", listOfNotNull(title) + list.members.map { m -> listOf("p", m) })
        }
        checked.mark(dTag, 0)
        refreshOwnLists()
    }

    /** The saved one isn't the newest after all, see [OwnRecord.forgetCheck]. */
    @Synchronized
    fun forgetCheck(dTag: String) = checked.unmark(dTag)

    private fun refreshOwnLists() {
        val owner = ownerPubkey ?: return
        val own = followSets.values.filter { it.pubkey == owner }.sortedBy { it.name }
        _ownLists.value = own
        saveToPrefs(own)
    }

    private fun saveToPrefs(lists: List<FollowSet>) {
        val serializable = lists.map {
            SerializableFollowSet(it.pubkey, it.dTag, it.name, it.members.toList(), it.createdAt, it.isPrivate)
        }
        checked.save(prefs.edit(), lists.associate { it.dTag to it.createdAt })
            .putString("follow_sets", json.encodeToString(serializable))
            .putString("signed_follow_sets", json.encodeToString(signedLists.toMap())).apply()
    }

    private fun loadFromPrefs() {
        checked.load()
        try {
            prefs.getString("signed_follow_sets", null)?.let { signedLists += json.decodeFromString<Map<String, SignedList>>(it) }
        } catch (_: Exception) {}
        val str = prefs.getString("follow_sets", null) ?: return
        try {
            val serializable = json.decodeFromString<List<SerializableFollowSet>>(str)
            for (s in serializable) {
                val fs = FollowSet(s.pubkey, s.dTag, s.name, s.members.toSet(), s.createdAt, s.isPrivate)
                followSets["${s.pubkey}:${s.dTag}"] = fs
                // Its private entries weren't kept apart, so it's read again before a change.
                if (s.dTag !in signedLists) checked.unmark(s.dTag)
            }
        } catch (_: Exception) {}
    }

    @Serializable
    private data class SerializableFollowSet(
        val pubkey: String,
        val dTag: String,
        val name: String,
        val members: List<String>,
        val createdAt: Long,
        val isPrivate: Boolean = false
    )

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_lists_$pubkeyHex" else "wisp_lists"
    }
}
