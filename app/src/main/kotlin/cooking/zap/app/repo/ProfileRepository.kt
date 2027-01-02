package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.LruCache
import android.util.Log
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.ProfileData
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ProfileRepository(context: Context) {
    private companion object {
        /** Bump when ProfileData gains fields that need a cache re-parse. */
        const val SCHEMA_VERSION = 1
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences("wisp_profiles", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val cache = LruCache<String, ProfileData>(2000)
    private val timestamps = LruCache<String, Long>(2000)

    /**
     * Profiles saved by versions that didn't check signatures. They aren't used: a name can be
     * false, and a zap would pay whoever wrote the Lightning address. The app asks for them again.
     */
    private val unchecked = java.util.concurrent.ConcurrentHashMap<String, ProfileData>()

    /** The member's own profile. An unchecked one isn't replaced by an older one, see [CheckedDate.accepts]. */
    var isOwn: (String) -> Boolean = { false }

    val avatarDir = File(context.filesDir, "avatars").also { it.mkdirs() }

    init {
        migrateSchema()
        loadFromPrefs()
    }

    /**
     * Cached ProfileData is parsed JSON, so profiles stored before a new
     * field existed (e.g. clinkOffer) deserialize without it — and the
     * timestamp guard in [updateFromEvent] blocks re-parsing an unchanged
     * kind-0. On schema bump, drop the stored timestamps (keeping the
     * profiles) so the next received event re-parses with the new fields.
     */
    private fun migrateSchema() {
        if (prefs.getInt("schema_version", 0) >= SCHEMA_VERSION) return
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("p_ts_") }.forEach { editor.remove(it) }
        editor.putInt("schema_version", SCHEMA_VERSION).apply()
    }

    /** @param event checked by the caller. @param certain it's surely the newest one. */
    @Synchronized
    fun updateFromEvent(event: NostrEvent, certain: Boolean = false): ProfileData? {
        if (event.kind != 0) return null
        val existing = timestamps.get(event.pubkey)
        // Saved without the event itself, which the next version is built on.
        val readAgain = certain && isOwn(event.pubkey) && signed(event.pubkey) == null
        if (existing != null && event.created_at <= existing && !readAgain) return cache.get(event.pubkey)
        val old = unchecked[event.pubkey] ?: loadUnchecked(event.pubkey)
        if (old != null && !certain && isOwn(event.pubkey) && event.created_at < savedAt(event.pubkey)) return null

        val profile = ProfileData.fromEvent(event) ?: return null
        if (old != null && isOwn(event.pubkey) && !prefs.contains("before_check_${event.pubkey}")) {
            // Kept once. The app never uses it again.
            prefs.edit().putString("before_check_${event.pubkey}", json.encodeToString(old)).apply()
        }
        unchecked.remove(event.pubkey)
        cache.put(event.pubkey, profile)
        timestamps.put(event.pubkey, event.created_at)
        if (isOwn(event.pubkey)) prefs.edit().putString("signed_${event.pubkey}", json.encodeToString(event)).apply()
        saveToPrefs(event.pubkey, profile, event.created_at)
        return profile
    }

    /** The member's own profile as they signed it, with the fields the app doesn't know. */
    fun signed(pubkey: String): NostrEvent? = prefs.getString("signed_$pubkey", null)?.let {
        try { json.decodeFromString<NostrEvent>(it) } catch (_: Exception) { null }
    }

    /** The member's saved profile isn't the newest after all, see [OwnRecord.forgetCheck]. It's still shown. */
    fun forgetCheck(pubkey: String) = prefs.edit().remove("signed_$pubkey").apply()

    /** The saved profile is checked, and has all a new version needs. */
    fun canEdit(pubkey: String): Boolean = has(pubkey) && (savedAt(pubkey) == 0L || signed(pubkey) != null)

    fun get(pubkey: String): ProfileData? {
        cache.get(pubkey)?.let { return it }
        return loadOneFromPrefs(pubkey)
    }

    fun has(pubkey: String): Boolean = get(pubkey) != null

    /**
     * The member's own profile for showing on screen, also when it isn't checked yet. Then it
     * has no Lightning address or offer, because those could be someone else's.
     */
    fun getToShow(pubkey: String): ProfileData? =
        get(pubkey) ?: (unchecked[pubkey] ?: loadUnchecked(pubkey))?.copy(lud16 = null, clinkOffer = null)

    /** A profile is saved here that wasn't checked. */
    fun hasUnchecked(pubkey: String): Boolean = get(pubkey) == null && loadUnchecked(pubkey) != null

    /** Date of the profile saved on this phone, checked or not. */
    fun savedAt(pubkey: String): Long = prefs.getLong("p_ts_$pubkey", 0)

    /** Relays confirmed that [pubkey] has no profile: use the saved one, without its Lightning address and offer. */
    @Synchronized
    fun confirmNone(pubkey: String) {
        val saved = getToShow(pubkey)?.takeIf { get(pubkey) == null } ?: return
        unchecked.remove(pubkey)
        cache.put(pubkey, saved)
        timestamps.put(pubkey, 0)
        saveToPrefs(pubkey, saved, 0)
    }

    private fun isChecked(pubkey: String) = prefs.getBoolean("p_ok_$pubkey", false)

    private fun loadUnchecked(pubkey: String): ProfileData? {
        if (isChecked(pubkey)) return null
        val str = prefs.getString("p_$pubkey", null) ?: return null
        return try { json.decodeFromString<ProfileData>(str) } catch (_: Exception) { null }
    }

    /** created_at of the kind 0 the cached profile came from, or null when none is cached. */
    fun getUpdatedAt(pubkey: String): Long? {
        get(pubkey)
        return timestamps.get(pubkey)
    }

    fun search(query: String, limit: Int = 10): List<ProfileData> {
        if (query.isBlank()) return emptyList()
        val lowerQuery = query.lowercase()
        val snapshot = cache.snapshot()
        return snapshot.values.filter { profile ->
            profile.name?.lowercase()?.contains(lowerQuery) == true ||
            profile.displayName?.lowercase()?.contains(lowerQuery) == true ||
            profile.nip05?.lowercase()?.contains(lowerQuery) == true
        }.take(limit)
    }

    private fun loadOneFromPrefs(pubkey: String): ProfileData? {
        if (!isChecked(pubkey)) return null
        val str = prefs.getString("p_$pubkey", null) ?: return null
        return try {
            val profile = json.decodeFromString<ProfileData>(str)
            val ts = prefs.getLong("p_ts_$pubkey", 0)
            cache.put(pubkey, profile)
            timestamps.put(pubkey, ts)
            profile
        } catch (_: Exception) {
            null
        }
    }

    private fun saveToPrefs(pubkey: String, profile: ProfileData, timestamp: Long) {
        prefs.edit()
            .putString("p_$pubkey", json.encodeToString(profile))
            .putLong("p_ts_$pubkey", timestamp)
            .putBoolean("p_ok_$pubkey", true)
            .apply()
    }

    /**
     * Returns a local File for the user's cached avatar, or null if not cached.
     */
    fun getLocalAvatar(pubkey: String): File? {
        val file = File(avatarDir, pubkey)
        return if (file.exists() && file.length() > 0) file else null
    }

    /**
     * Downloads the avatar from [url] and saves it to local storage.
     * Call from a coroutine — runs on IO dispatcher.
     */
    suspend fun cacheAvatar(pubkey: String, url: String) {
        withContext(Dispatchers.IO) {
            try {
                val file = File(avatarDir, pubkey)
                val connection = java.net.URL(url).openConnection()
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.getInputStream().use { input ->
                    file.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                Log.d("ProfileRepository", "Cached avatar for ${pubkey.take(8)} (${file.length()} bytes)")
            } catch (e: Exception) {
                Log.e("ProfileRepository", "Failed to cache avatar for ${pubkey.take(8)}", e)
            }
        }
    }

    private fun loadFromPrefs() {
        val allKeys = prefs.all.keys
        val pubkeys = allKeys
            .filter { it.startsWith("p_") && !it.startsWith("p_ts_") && !it.startsWith("p_ok_") }
            .map { it.removePrefix("p_") }

        for (pubkey in pubkeys) {
            try {
                val str = prefs.getString("p_$pubkey", null) ?: continue
                val ts = prefs.getLong("p_ts_$pubkey", 0)
                val profile = json.decodeFromString<ProfileData>(str)
                if (!isChecked(pubkey)) {
                    unchecked[pubkey] = profile
                    continue
                }
                cache.put(pubkey, profile)
                timestamps.put(pubkey, ts)
            } catch (_: Exception) {}
        }
    }
}
