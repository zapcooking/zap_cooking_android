package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.LruCache
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.Nip65
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.RelayConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class RelayListRepository(context: Context) {
    companion object {
        /** Re-fetch all relay lists from the network after this much time has passed. */
        const val FRESHNESS_MS = 6L * 60 * 60 * 1000  // 6 hours
        private const val SYNC_TIME_KEY = "sync_time"
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences("wisp_relay_lists", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    // pubkey -> parsed relay list
    private val cache = LruCache<String, List<RelayConfig>>(5000)
    // pubkey -> event timestamp
    private val timestamps = LruCache<String, Long>(5000)

    // DM relay cache (kind 10050): pubkey -> list of relay URLs
    private val dmRelayCache = LruCache<String, List<String>>(5000)
    private val dmTimestamps = LruCache<String, Long>(5000)

    // Lists saved from an event whose signature was checked, as "rl_<pubkey>" or "dm_<pubkey>".
    // Those of earlier versions weren't: any checked list replaces them.
    private val checked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The member's own lists. An unchecked one isn't replaced by an older one, see [CheckedDate.accepts]. */
    var isOwn: (String) -> Boolean = { false }

    init {
        loadFromPrefs()
        loadDmRelaysFromPrefs()
    }

    private fun accepts(key: String, event: NostrEvent, existing: Long?, certain: Boolean): Boolean = when {
        existing == null -> true
        key in checked -> event.created_at > existing
        certain || !isOwn(event.pubkey) -> true
        else -> event.created_at >= existing
    }

    /** @param event checked by the caller. @param certain it's surely the newest one. */
    @Synchronized
    fun updateFromEvent(event: NostrEvent, certain: Boolean = false) {
        if (event.kind != 10002) return
        if (!accepts("rl_${event.pubkey}", event, timestamps.get(event.pubkey), certain)) return

        val relays = Nip65.parseRelayList(event)
        if (relays.isEmpty()) return

        checked += "rl_${event.pubkey}"
        cache.put(event.pubkey, relays)
        timestamps.put(event.pubkey, event.created_at)
        saveToPrefs(event.pubkey, relays, event.created_at)
    }

    fun getWriteRelays(pubkey: String): List<String>? {
        val relays = cache.get(pubkey) ?: return null
        return relays.filter { it.write }.map { it.url }.ifEmpty { null }
    }

    fun getReadRelays(pubkey: String): List<String>? {
        val relays = cache.get(pubkey) ?: return null
        return relays.filter { it.read }.map { it.url }.ifEmpty { null }
    }

    fun hasRelayList(pubkey: String): Boolean = cache.get(pubkey) != null

    /** The relay list of [pubkey] came from a checked event. */
    fun isChecked(pubkey: String): Boolean = "rl_$pubkey" in checked

    /** The inbox list of [pubkey] came from a checked event. */
    fun isDmListChecked(pubkey: String): Boolean = "dm_$pubkey" in checked

    /** The member's saved list isn't the newest after all, see [OwnRecord.forgetCheck]. */
    fun forgetCheck(pubkey: String, kind: Int) {
        checked -= if (kind == 10002) "rl_$pubkey" else "dm_$pubkey"
    }

    /** created_at of the kind 10002 the cached list came from, or null when none is cached. */
    fun getUpdatedAt(pubkey: String): Long? = timestamps.get(pubkey)

    /** created_at of the kind 10050 the cached DM relays came from, or null when none are cached. */
    fun getDmUpdatedAt(pubkey: String): Long? = dmTimestamps.get(pubkey)

    /** @param event checked by the caller. @param certain it's surely the newest one. */
    @Synchronized
    fun updateDmRelaysFromEvent(event: NostrEvent, certain: Boolean = false) {
        if (event.kind != Nip51.KIND_DM_RELAYS) return
        if (!accepts("dm_${event.pubkey}", event, dmTimestamps.get(event.pubkey), certain)) return

        val relays = Nip51.parseRelaySet(event)
        if (relays.isEmpty()) return

        checked += "dm_${event.pubkey}"
        dmRelayCache.put(event.pubkey, relays)
        dmTimestamps.put(event.pubkey, event.created_at)
        saveDmRelaysToPrefs(event.pubkey, relays, event.created_at)
    }

    fun getDmRelays(pubkey: String): List<String>? =
        dmRelayCache.get(pubkey)?.ifEmpty { null }

    fun hasDmRelays(pubkey: String): Boolean = dmRelayCache.get(pubkey) != null

    fun getMissingPubkeys(pubkeys: List<String>): List<String> =
        pubkeys.filter { cache.get(it) == null }

    /** True if a full relay-list sync completed within [FRESHNESS_MS]. */
    fun isSyncFresh(): Boolean {
        val last = prefs.getLong(SYNC_TIME_KEY, 0L)
        return last > 0L && System.currentTimeMillis() - last < FRESHNESS_MS
    }

    /** Record that a full relay-list network fetch just completed. */
    fun markSyncComplete() {
        prefs.edit().putLong(SYNC_TIME_KEY, System.currentTimeMillis()).apply()
    }

    fun clear() {
        cache.evictAll()
        timestamps.evictAll()
        dmRelayCache.evictAll()
        dmTimestamps.evictAll()
        checked.clear()
        prefs.edit().clear().apply()
    }

    private fun saveToPrefs(pubkey: String, relays: List<RelayConfig>, timestamp: Long) {
        val serializable = relays.map { SerializableRelay(it.url, it.read, it.write) }
        prefs.edit()
            .putString("rl_$pubkey", json.encodeToString(serializable))
            .putLong("rl_ts_$pubkey", timestamp)
            .putBoolean("ok_rl_$pubkey", true)
            .apply()
    }

    private fun loadFromPrefs() {
        val allKeys = prefs.all.keys
        val pubkeys = allKeys
            .filter { it.startsWith("rl_") && !it.startsWith("rl_ts_") }
            .map { it.removePrefix("rl_") }

        for (pubkey in pubkeys) {
            try {
                val str = prefs.getString("rl_$pubkey", null) ?: continue
                val ts = prefs.getLong("rl_ts_$pubkey", 0)
                val serializable = json.decodeFromString<List<SerializableRelay>>(str)
                val relays = serializable.map { RelayConfig(it.url, it.read, it.write) }
                cache.put(pubkey, relays)
                timestamps.put(pubkey, ts)
                if (prefs.getBoolean("ok_rl_$pubkey", false)) checked += "rl_$pubkey"
            } catch (_: Exception) {}
        }
    }

    private fun saveDmRelaysToPrefs(pubkey: String, relays: List<String>, timestamp: Long) {
        prefs.edit()
            .putString("dm_$pubkey", json.encodeToString(relays))
            .putLong("dm_ts_$pubkey", timestamp)
            .putBoolean("ok_dm_$pubkey", true)
            .apply()
    }

    private fun loadDmRelaysFromPrefs() {
        val allKeys = prefs.all.keys
        val pubkeys = allKeys
            .filter { it.startsWith("dm_") && !it.startsWith("dm_ts_") }
            .map { it.removePrefix("dm_") }

        for (pubkey in pubkeys) {
            try {
                val str = prefs.getString("dm_$pubkey", null) ?: continue
                val ts = prefs.getLong("dm_ts_$pubkey", 0)
                val relays = json.decodeFromString<List<String>>(str)
                dmRelayCache.put(pubkey, relays)
                dmTimestamps.put(pubkey, ts)
                if (prefs.getBoolean("ok_dm_$pubkey", false)) checked += "dm_$pubkey"
            } catch (_: Exception) {}
        }
    }

    @Serializable
    private data class SerializableRelay(
        val url: String,
        val read: Boolean = true,
        val write: Boolean = true
    )
}
