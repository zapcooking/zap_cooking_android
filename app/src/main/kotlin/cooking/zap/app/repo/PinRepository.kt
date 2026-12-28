package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class PinRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
    private var aside: SharedPreferences =
        context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)

    private val _pinnedIds = MutableStateFlow<Set<String>>(emptySet())
    val pinnedIds: StateFlow<Set<String>> = _pinnedIds

    private var idSet = HashSet<String>()

    /** Whether the saved list came from a checked event, and its date. */
    val date = CheckedDate({ prefs }, "pin_updated", listOf("pinned_ids")) { aside }

    init {
        loadFromPrefs()
    }

    /** @param event checked by the caller. @param certain see [CheckedDate.accepts]. */
    @Synchronized
    fun loadFromEvent(event: NostrEvent, certain: Boolean = false) {
        if (event.kind != Nip51.KIND_PIN_LIST) return
        if (!date.accepts(event.created_at, certain)) return
        idSet = HashSet(Nip51.parsePinList(event))
        _pinnedIds.value = idSet.toSet()
        date.save(prefs.edit(), event.created_at).putStringSet("pinned_ids", idSet.toSet()).apply()
    }

    /** Stop using a list saved before 1.10.2, and keep it apart. */
    @Synchronized
    fun setAside(): SetAside {
        val hadSome = idSet.isNotEmpty()
        if (!date.setAside()) return SetAside.FAILED
        clear()
        return if (hadSome) SetAside.KEPT else SetAside.EMPTY
    }

    fun isPinned(eventId: String): Boolean = idSet.contains(eventId)

    fun getPinnedIds(): Set<String> = idSet.toSet()

    fun clear() {
        _pinnedIds.value = emptySet()
        idSet = HashSet()
    }

    fun reload(pubkeyHex: String?) {
        clear()
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        aside = context.getSharedPreferences(SetAsideFile.name(pubkeyHex), Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    private fun loadFromPrefs() {
        val ids = prefs.getStringSet("pinned_ids", null)
        if (ids != null) {
            idSet = HashSet(ids)
            _pinnedIds.value = idSet.toSet()
        }
    }

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_pins_$pubkeyHex" else "wisp_pins"
    }
}
