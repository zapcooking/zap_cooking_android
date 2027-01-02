package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.InterestSet
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class InterestRepository(
    private val context: Context,
    private var pubkeyHex: String? = null,
    private val deletedEventsRepo: DeletedEventsRepository? = null
) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    private var aside: SharedPreferences =
        context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    /** Which saved sets came from a checked event. */
    private val checked = CheckedSets({ prefs }, "interest_sets_checked", listOf("interest_sets")) { aside }

    private val interestSets = mutableMapOf<String, InterestSet>()

    private val _sets = MutableStateFlow<List<InterestSet>>(emptyList())
    val sets: StateFlow<List<InterestSet>> = _sets

    init {
        loadFromPrefs()
    }

    /** @param event the member's own, checked by the caller. @param certain see [CheckedDate.accepts]. */
    @Synchronized
    fun updateFromEvent(event: NostrEvent, certain: Boolean = false) {
        val set = Nip51.parseInterestSet(event) ?: return
        val pk = pubkeyHex
        if (pk != null && deletedEventsRepo?.isAddressDeleted(Nip51.KIND_INTEREST_SET, pk, set.dTag) == true) {
            return
        }
        val existing = interestSets[set.dTag]
        if (!checked.accepts(set.dTag, existing?.createdAt, set.createdAt, certain)) return
        checked.mark(set.dTag, set.createdAt)
        interestSets[set.dTag] = set
        refreshSets()
    }

    fun getSet(dTag: String): InterestSet? = interestSets[dTag]

    fun getAllHashtags(): Set<String> =
        interestSets.values.flatMapTo(mutableSetOf()) { it.hashtags }

    fun isFollowing(hashtag: String): Boolean {
        val lower = hashtag.lowercase()
        return interestSets.values.any { lower in it.hashtags }
    }

    fun findSetsContaining(hashtag: String): List<InterestSet> {
        val lower = hashtag.lowercase()
        return interestSets.values.filter { lower in it.hashtags }
    }

    fun removeSet(dTag: String) {
        interestSets.remove(dTag)
        refreshSets()
    }

    fun clear() {
        interestSets.clear()
        _sets.value = emptyList()
    }

    fun reload(pubkeyHex: String?) {
        clear()
        this.pubkeyHex = pubkeyHex
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        aside = context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    /** Names of the sets saved by a version that didn't check them. */
    @Synchronized
    fun unchecked(): List<String> =
        interestSets.values.filter { !checked.isChecked(it.dTag, it.createdAt) }.map { it.dTag }

    /** Relays confirmed there is no such set: what's saved stays, with no date. */
    @Synchronized
    fun confirmNone(dTag: String) {
        interestSets[dTag] = interestSets[dTag]?.copy(createdAt = 0) ?: return
        checked.mark(dTag, 0)
        refreshSets()
    }

    /** Stop using a set saved before 1.10.2, and keep it apart. */
    @Synchronized
    fun setAside(dTag: String): SetAside {
        val set = interestSets[dTag] ?: return SetAside.EMPTY
        if (!SetAsideFile.keep(aside, mapOf("interest_sets" to prefs.getString("interest_sets", null)))) return SetAside.FAILED
        interestSets.remove(dTag)
        refreshSets()
        return if (set.hashtags.isNotEmpty()) SetAside.KEPT else SetAside.EMPTY
    }

    /** The saved one isn't the newest after all, see [OwnRecord.forgetCheck]. */
    @Synchronized
    fun forgetCheck(dTag: String) = checked.unmark(dTag)

    private fun refreshSets() {
        val sorted = interestSets.values.sortedBy { it.name }
        _sets.value = sorted
        saveToPrefs(sorted)
    }

    private fun saveToPrefs(sets: List<InterestSet>) {
        val serializable = sets.map {
            SerializableInterestSet(it.dTag, it.name, it.hashtags.toList(), it.createdAt)
        }
        checked.save(prefs.edit(), sets.associate { it.dTag to it.createdAt })
            .putString("interest_sets", json.encodeToString(serializable)).apply()
    }

    private fun loadFromPrefs() {
        checked.load()
        val str = prefs.getString("interest_sets", null) ?: return
        try {
            val serializable = json.decodeFromString<List<SerializableInterestSet>>(str)
            val pk = pubkeyHex
            var dropped = false
            for (s in serializable) {
                if (pk != null && deletedEventsRepo?.isAddressDeleted(Nip51.KIND_INTEREST_SET, pk, s.dTag) == true) {
                    dropped = true
                    continue
                }
                interestSets[s.dTag] = InterestSet(s.dTag, s.name, s.hashtags.toSet(), s.createdAt)
            }
            _sets.value = interestSets.values.sortedBy { it.name }
            if (dropped) saveToPrefs(_sets.value)
        } catch (_: Exception) {}
    }

    @Serializable
    private data class SerializableInterestSet(
        val dTag: String,
        val name: String,
        val hashtags: List<String>,
        val createdAt: Long
    )

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_interests_$pubkeyHex" else "wisp_interests"
    }
}
