package cooking.zap.app.bites

import android.content.SharedPreferences
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Clips the website has taken out of Bites (`GET /api/bites/hidden`). No defaults on purpose:
 * an answer without these lists is a failure, not an empty list.
 */
@Serializable
data class HiddenBites(
    val version: Int,
    val pubkeys: Set<String>,
    val addresses: Set<String>,
    val ids: Set<String>,
) {
    fun has(event: NostrEvent): Boolean =
        event.pubkey in pubkeys || event.id in ids || BiteRules.clipKey(event) in addresses

    companion object {
        /** Goes up only if an older app would misread the new format. */
        const val VERSION = 1
        val NONE = HiddenBites(VERSION, emptySet(), emptySet(), emptySet())
    }
}

/**
 * The hidden list, with the last good copy kept on the phone so a clip that was taken out
 * stays out when the website can't be reached. The same for every account.
 */
class HiddenBitesList(
    private val prefs: SharedPreferences,
    private val fetch: suspend () -> HiddenBites,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val saved = prefs.getString(LIST, null)
        ?.let { runCatching { json.decodeFromString(HiddenBites.serializer(), it) }.getOrNull() }
    private var hasCopy = saved != null
    private val _hidden = MutableStateFlow(saved ?: HiddenBites.NONE)
    val hidden: StateFlow<HiddenBites> = _hidden

    private val mutex = Mutex()

    /** Call when Bites opens. Asks at most once an hour, counted from the last good copy. */
    suspend fun refresh() = mutex.withLock {
        // Below zero when the phone's clock was set back.
        val age = nowMs() - prefs.getLong(FETCHED_AT, Long.MIN_VALUE / 2)
        if (hasCopy && age in 0 until FRESH_MS) return@withLock
        val fresh = try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock
        }
        if (fresh.version != HiddenBites.VERSION) return@withLock
        prefs.edit()
            .putString(LIST, json.encodeToString(HiddenBites.serializer(), fresh))
            .putLong(FETCHED_AT, nowMs())
            .apply()
        hasCopy = true
        _hidden.value = fresh
    }

    private companion object {
        const val LIST = "list"
        const val FETCHED_AT = "fetched_at"
        const val FRESH_MS = 60 * 60 * 1000L
        val json = Json { ignoreUnknownKeys = true }
    }
}
