package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.Nip02
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

class ContactRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    private var aside: SharedPreferences =
        context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _followList = MutableStateFlow<List<Nip02.FollowEntry>>(emptyList())
    val followList: StateFlow<List<Nip02.FollowEntry>> = _followList

    private var followSet = HashSet<String>()

    /** Whether the saved list came from a checked event, and its date. */
    val date = CheckedDate({ prefs }, "follows_updated", listOf("follows")) { aside }

    init {
        loadFromPrefs()
    }

    /** @param event checked by the caller. @param certain see [CheckedDate.accepts]. */
    @Synchronized
    fun updateFromEvent(event: NostrEvent, certain: Boolean = false) {
        if (event.kind != 3) return
        if (!date.accepts(event.created_at, certain)) return
        val entries = Nip02.parseFollowList(event)
        _followList.value = entries
        followSet = HashSet(entries.map { it.pubkey })
        saveToPrefs(entries, event.created_at)
    }

    /** Stop using a list saved before 1.10.2, and keep it apart. */
    @Synchronized
    fun setAside(): SetAside {
        val hadSome = _followList.value.isNotEmpty()
        if (!date.setAside()) return SetAside.FAILED
        _followList.value = emptyList()
        followSet = HashSet()
        return if (hadSome) SetAside.KEPT else SetAside.EMPTY
    }

    fun isFollowing(pubkey: String): Boolean = followSet.contains(pubkey)

    /** created_at of the kind 3 this copy was built from; 0 when none. */
    fun lastUpdatedAt(): Long = date.savedAt ?: 0

    fun getFollowList(): List<Nip02.FollowEntry> = _followList.value

    fun clear() {
        _followList.value = emptyList()
        followSet = HashSet()
        prefs.edit().clear().apply()
    }

    fun reload(pubkeyHex: String?) {
        clear()
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        aside = context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    private fun saveToPrefs(entries: List<Nip02.FollowEntry>, createdAt: Long) {
        val serializable = entries.map { SerializableFollow(it.pubkey, it.relayHint, it.petname) }
        date.save(prefs.edit(), createdAt)
            .putString("follows", json.encodeToString(serializable))
            .apply()
    }

    private fun loadFromPrefs() {
        val str = prefs.getString("follows", null) ?: return
        try {
            val serializable = json.decodeFromString<List<SerializableFollow>>(str)
            val entries = serializable.map { Nip02.FollowEntry(it.pubkey, it.relayHint, it.petname) }
            _followList.value = entries
            followSet = HashSet(entries.map { it.pubkey })
        } catch (_: Exception) {}
    }

    @Serializable
    private data class SerializableFollow(
        val pubkey: String,
        val relayHint: String? = null,
        val petname: String? = null
    )

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_contacts_$pubkeyHex" else "wisp_contacts"
    }
}
