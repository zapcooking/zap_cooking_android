package cooking.zap.app.repo

import android.util.LruCache
import cooking.zap.app.fresh.FeedRelay
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.EventCopies.Companion.hasOwnId
import cooking.zap.app.relay.RelayConfig
import java.util.concurrent.ConcurrentHashMap

/**
 * Which posts came only from the Pantry, the members' relay. They stay there: a repost or a
 * broadcast would make them public. A post whose source isn't known isn't one of them.
 *
 * Told about every copy by [cooking.zap.app.relay.RelayPool], also the repeats it doesn't pass on:
 * the second relay a post comes from is what tells a public post apart. A copy only counts when
 * its text belongs to its id. In memory only.
 */
class PantryPosts(size: Int = 15_000) {
    private val fromPantry = ConcurrentHashMap.newKeySet<String>()
    /** Losing an old one only hides two buttons until the post comes from a public relay again. */
    private val fromElsewhere = LruCache<String, Boolean>(size)

    /** Told the id of a post that was only in the Pantry until now. */
    @Volatile var onPublic: ((String) -> Unit)? = null

    fun arrived(event: NostrEvent, relayUrl: String) {
        // Our feed relay passes on what it read elsewhere, so it says nothing about the source.
        if (FeedRelay.isFeedRelay(relayUrl)) return
        val pantry = isPantry(relayUrl)
        if (!pantry && event.kind in NOT_POSTS) return
        if (!note(event, pantry) || event.kind != 6 || event.content.isBlank()) return
        // A repost carries the whole post, so that has been where the repost was.
        val inner = runCatching { NostrEvent.fromJson(event.content) }.getOrNull() ?: return
        note(inner, pantry)
    }

    /** @return whether this is new, and genuine */
    private fun note(event: NostrEvent, pantry: Boolean): Boolean {
        val id = event.id
        // Known is asked first: the check costs time, and every relay sends its own copy.
        if (if (pantry) id in fromPantry else isElsewhere(id)) return false
        if (!event.hasOwnId()) return false
        if (pantry) return fromPantry.add(id)
        val isNew = synchronized(fromElsewhere) { fromElsewhere.put(id, true) == null }
        if (isNew && id in fromPantry) onPublic?.invoke(id)
        return isNew
    }

    private fun isElsewhere(id: String) = synchronized(fromElsewhere) { fromElsewhere.get(id) != null }

    fun holds(id: String): Boolean = id in fromPantry && !isElsewhere(id)

    /** By host, however the member wrote the address. */
    private fun isPantry(url: String) = host(url) == host(RelayConfig.MEMBERS_RELAY)

    private fun host(url: String) = url.trim().lowercase().substringAfter("://").split('/', '?', '#', ':')[0].trimEnd('.')

    private companion object {
        /** They come by the thousands and are never shown as a post. */
        val NOT_POSTS = setOf(0, 3, 5, 7, 1018, 9735)
    }
}
