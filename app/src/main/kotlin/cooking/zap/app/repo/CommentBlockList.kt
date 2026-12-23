package cooking.zap.app.repo

import android.content.SharedPreferences
import cooking.zap.app.api.BlockLists
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The site's block lists, as recipe comments use them: by comment id and by author. The
 * last good copy is kept on the phone, so what was removed stays removed when the site
 * can't be reached.
 */
class CommentBlockList(
    private val prefs: SharedPreferences,
    private val fetch: suspend () -> BlockLists,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    data class Blocked(val authors: Set<String> = emptySet(), val ids: Set<String> = emptySet()) {
        fun has(event: NostrEvent) = event.id.lowercase() in ids || event.pubkey.lowercase() in authors
    }

    private val _blocked = MutableStateFlow(
        Blocked(
            authors = prefs.getStringSet(AUTHORS, null).orEmpty().toSet(),
            ids = prefs.getStringSet(IDS, null).orEmpty().toSet(),
        )
    )
    val blocked: StateFlow<Blocked> = _blocked

    private val mutex = Mutex()
    private var fetchedAt: Long? = null

    /** Gets the lists again unless they're under a minute old. When that fails, the last good copy stays. */
    suspend fun refresh() = mutex.withLock {
        if (fetchedAt?.let { nowMs() - it < FRESH_MS } == true) return@withLock
        val lists = try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock
        }
        val fresh = Blocked(
            authors = lists.blockedPubkeys.mapTo(HashSet()) { it.lowercase() },
            ids = lists.blockedEventIds.mapTo(HashSet()) { it.lowercase() },
        )
        fetchedAt = nowMs()
        if (fresh == _blocked.value) return@withLock
        _blocked.value = fresh
        prefs.edit().putStringSet(AUTHORS, fresh.authors).putStringSet(IDS, fresh.ids).apply()
    }

    private companion object {
        const val AUTHORS = "authors"
        const val IDS = "ids"
        const val FRESH_MS = 60_000L
    }
}
