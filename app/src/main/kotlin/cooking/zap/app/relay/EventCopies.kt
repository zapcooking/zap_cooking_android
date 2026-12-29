package cooking.zap.app.relay

import android.util.LruCache
import cooking.zap.app.nostr.NostrEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Which events have already arrived. A copy counts as seen when its content belongs to its id,
 * and one with a bad signature never keeps the genuine one out. [CHECKED_KINDS] are checked
 * before they are passed on. See [Copy] for the rest.
 */
class EventCopies(size: Int = 10_000) {
    enum class Copy(val passOn: Boolean) {
        /** Genuine. */
        CHECKED(true),
        /** Its content belongs to its id. Its signature is checked next. */
        UNCHECKED(true),
        /** Seen before. */
        REPEAT(false),
        /** Not what its id or signature says. */
        BAD(false),
    }

    private class Seen(val sig: String, val checked: Boolean)

    private val seen = LruCache<String, Seen>(size)
    /** Bad copies of events already seen, by relay. */
    private val badCopies = ConcurrentHashMap<String, AtomicInteger>()

    /** @param again pass it on even if it was seen before: a screen that opens again needs it again. */
    fun take(event: NostrEvent, relayUrl: String, again: Boolean): Copy {
        val before = synchronized(seen) { seen.get(event.id) }
        if (before != null && !again && (before.checked || before.sig == event.sig)) return Copy.REPEAT
        // The same signature over the same content was checked before.
        if (before?.checked == true && before.sig == event.sig) return if (event.hasOwnId()) Copy.CHECKED else Copy.BAD
        if (event.kind !in CHECKED_KINDS && (before == null || before.sig == event.sig)) {
            if (!event.hasOwnId()) return Copy.BAD
            synchronized(seen) { if (seen.get(event.id) == null) seen.put(event.id, Seen(event.sig, checked = false)) }
            return Copy.UNCHECKED
        }
        // A different copy of a known event. Checking costs time, so one relay can't ask for it endlessly.
        val bad = badCopies[relayUrl]?.get() ?: 0
        if (before != null && bad >= MAX_BAD_COPIES) return Copy.REPEAT
        if (!event.verifySignature()) {
            if (before != null) badCopies.getOrPut(relayUrl) { AtomicInteger() }.incrementAndGet()
            return Copy.BAD
        }
        return synchronized(seen) {
            // Two relays can send the same event at once.
            val now = seen.get(event.id)
            seen.put(event.id, Seen(event.sig, checked = true))
            if (now?.checked == true && !again) Copy.REPEAT else Copy.CHECKED
        }
    }

    /** The signature of a copy passed on as [Copy.UNCHECKED] turned out to be good. */
    fun checked(event: NostrEvent) = synchronized(seen) {
        if (seen.get(event.id)?.sig == event.sig) seen.put(event.id, Seen(event.sig, checked = true))
    }

    fun clear() {
        synchronized(seen) { seen.evictAll() }
        badCopies.clear()
    }

    companion object {
        const val MAX_BAD_COPIES = 20

        /** Profiles, follow lists, deletions, and every list that belongs to one account. */
        val CHECKED_KINDS = setOf(
            0, 3, 5, 10000, 10001, 10002, 10003, 10006, 10007, 10009, 10012, 10030, 10050, 10063,
            30000, 30001, 30002, 30003, 30015, 30030,
        )

        private fun NostrEvent.hasOwnId() = id == NostrEvent.computeId(pubkey, created_at, kind, tags, content)
    }
}
