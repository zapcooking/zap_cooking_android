package cooking.zap.app.bites

import cooking.zap.app.fresh.FreshReaderRules
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.hexToByteArray

/** What the Bites screen works out about its list. Pure. */
object BitesList {
    /** The website's address for a clip, with up to three relays to find it on. */
    fun shareUrl(bite: Bite): String {
        val event = bite.event
        val hints = bite.relays.filter { it.startsWith("wss://") }.take(3)
        // A kind 22 event can carry a `d` too, but relays only replace by it for 34236.
        val dTag = if (event.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO) Nip71.dTagOf(event) else ""
        val code = if (dTag.isNotEmpty()) Nip19.naddrEncode(event.kind, event.pubkey, dTag, hints)
        else Nip19.neventEncode(event.id.hexToByteArray(), hints, event.pubkey.hexToByteArray(), event.kind)
        return "https://zap.cooking/$code"
    }

    /** Whether the cook's own mutes hide this clip. */
    fun isMuted(event: NostrEvent, rules: FreshReaderRules): Boolean {
        if (rules.isUserBlocked(event.pubkey) || rules.isThreadMuted(event.id)) return true
        if (event.tags.any { it.size >= 2 && it[0] == "t" && it[1].lowercase() in rules.mutedHashtags }) return true
        // The title is what a viewer reads, so word mutes cover it too.
        val title = event.tags.firstOrNull { it.firstOrNull() == "title" }?.getOrNull(1).orEmpty()
        return rules.containsMutedWord("$title\n${event.content}")
    }

    /**
     * Where to go when the clip on page [from] has left the list, or when [from] was the page
     * after the last one: the next clip still there, or else what follows the last one before.
     */
    fun pageAfter(before: List<String>, now: List<String>, from: Int): Int {
        val at = now.withIndex().associate { (i, key) -> key to i }
        before.drop(from).firstNotNullOfOrNull(at::get)?.let { return it }
        return before.take(from).asReversed().firstNotNullOfOrNull(at::get)?.plus(1) ?: 0
    }
}
