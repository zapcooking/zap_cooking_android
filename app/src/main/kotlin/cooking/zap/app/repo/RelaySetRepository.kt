package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RelaySet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class RelaySetRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    private var aside: SharedPreferences =
        context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    /** Which saved lists came from a checked event. */
    private val checked = CheckedSets({ prefs }, "relay_sets_checked", listOf("relay_sets")) { aside }

    private val relaySets = mutableMapOf<String, RelaySet>()

    private val _ownRelaySets = MutableStateFlow<List<RelaySet>>(emptyList())
    val ownRelaySets: StateFlow<List<RelaySet>> = _ownRelaySets

    private val _favoriteRelays = MutableStateFlow<List<String>>(emptyList())
    val favoriteRelays: StateFlow<List<String>> = _favoriteRelays

    private var ownerPubkey: String? = null

    /** Whether the saved favorites came from a checked event, and their date. */
    val favoritesDate = CheckedDate({ prefs }, "favorite_relays_updated", listOf("favorite_relays")) { aside }

    init {
        loadFromPrefs()
    }

    fun setOwner(pubkey: String) {
        ownerPubkey = pubkey
        refreshOwnSets()
    }

    /** @param event checked by the caller. @param certain see [CheckedDate.accepts]. */
    @Synchronized
    fun updateRelaySetFromEvent(event: NostrEvent, certain: Boolean = false) {
        val set = Nip51.parseRelaySetNamed(event) ?: return
        val key = "${event.pubkey}:${set.dTag}"
        val existing = relaySets[key]
        val isOwn = event.pubkey == ownerPubkey
        if (isOwn) {
            if (!checked.accepts(set.dTag, existing?.createdAt, set.createdAt, certain)) return
            checked.mark(set.dTag, set.createdAt)
        } else if (existing != null && existing.createdAt >= set.createdAt) return
        relaySets[key] = set
        refreshOwnSets()
    }

    /** @param event checked by the caller. @param certain see [CheckedDate.accepts]. */
    @Synchronized
    fun updateFavoriteRelaysFromEvent(event: NostrEvent, certain: Boolean = false) {
        if (!favoritesDate.accepts(event.created_at, certain)) return
        val urls = Nip51.parseRelaySet(event)
        _favoriteRelays.value = urls
        favoritesDate.save(prefs.edit(), event.created_at)
            .putString("favorite_relays", json.encodeToString(urls)).apply()
    }

    fun getSet(pubkey: String, dTag: String): RelaySet? {
        return relaySets["$pubkey:$dTag"]
    }

    fun isFavorite(url: String): Boolean = url in _favoriteRelays.value

    /** For an account that can't sign. Its changes stay on this phone. */
    fun keepFavoritesHere(urls: List<String>) {
        _favoriteRelays.value = urls
        favoritesDate.note(prefs.edit()).putString("favorite_relays", json.encodeToString(urls)).apply()
    }

    /** Stop using favorites saved before 1.10.2, and keep them apart. */
    @Synchronized
    fun setFavoritesAside(): SetAside {
        val hadSome = _favoriteRelays.value.isNotEmpty()
        if (!favoritesDate.setAside()) return SetAside.FAILED
        _favoriteRelays.value = emptyList()
        return if (hadSome) SetAside.KEPT else SetAside.EMPTY
    }

    /** For an account that can't sign. Its changes stay on this phone. */
    fun keepSetHere(set: RelaySet) {
        relaySets["${set.pubkey}:${set.dTag}"] = set
        refreshOwnSets()
    }

    fun removeRelaySet(dTag: String) {
        val owner = ownerPubkey ?: return
        relaySets.remove("$owner:$dTag")
        refreshOwnSets()
    }

    fun clear() {
        relaySets.clear()
        _ownRelaySets.value = emptyList()
        _favoriteRelays.value = emptyList()
        ownerPubkey = null
    }

    fun reload(pubkeyHex: String?) {
        clear()
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        aside = context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    /** Names of the lists of [pubkey] saved by a version that didn't check them. */
    @Synchronized
    fun unchecked(pubkey: String): List<String> =
        relaySets.values.filter { it.pubkey == pubkey && !checked.isChecked(it.dTag, it.createdAt) }.map { it.dTag }

    /** Relays confirmed there is no such list: what's saved stays, with no date. */
    @Synchronized
    fun confirmNone(pubkey: String, dTag: String) {
        val key = "$pubkey:$dTag"
        relaySets[key] = relaySets[key]?.copy(createdAt = 0) ?: return
        checked.mark(dTag, 0)
        refreshOwnSets()
    }

    /** The saved one isn't the newest after all, see [OwnRecord.forgetCheck]. */
    @Synchronized
    fun forgetCheck(dTag: String) = checked.unmark(dTag)

    private fun refreshOwnSets() {
        val owner = ownerPubkey ?: return
        val own = relaySets.values.filter { it.pubkey == owner }.sortedBy { it.name }
        _ownRelaySets.value = own
        saveSetsToPrefs(own)
    }

    private fun saveSetsToPrefs(sets: List<RelaySet>) {
        val serializable = sets.map {
            SerializableRelaySet(it.pubkey, it.dTag, it.name, it.relays.toList(), it.createdAt)
        }
        checked.save(prefs.edit(), sets.associate { it.dTag to it.createdAt })
            .putString("relay_sets", json.encodeToString(serializable)).apply()
    }

    private fun loadFromPrefs() {
        checked.load()
        val setsStr = prefs.getString("relay_sets", null)
        if (setsStr != null) {
            try {
                val serializable = json.decodeFromString<List<SerializableRelaySet>>(setsStr)
                for (s in serializable) {
                    val rs = RelaySet(s.pubkey, s.dTag, s.name, s.relays.toSet(), s.createdAt)
                    relaySets["${s.pubkey}:${s.dTag}"] = rs
                }
            } catch (_: Exception) {}
        }
        val favsStr = prefs.getString("favorite_relays", null)
        if (favsStr != null) {
            try {
                _favoriteRelays.value = json.decodeFromString<List<String>>(favsStr)
            } catch (_: Exception) {}
        }
    }

    @Serializable
    private data class SerializableRelaySet(
        val pubkey: String,
        val dTag: String,
        val name: String,
        val relays: List<String>,
        val createdAt: Long
    )

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_relay_sets_$pubkeyHex" else "wisp_relay_sets"
    }
}
