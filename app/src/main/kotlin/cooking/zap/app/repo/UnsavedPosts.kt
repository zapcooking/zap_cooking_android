package cooking.zap.app.repo

import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.Nip69
import cooking.zap.app.nostr.Nip88
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Posts that were only seen in the Pantry. They aren't saved, because what is saved doesn't
 * say where it came from. Until the app closes they are here, and
 * [cooking.zap.app.db.EventPersistence] reads them along with the saved ones. Each is saved
 * after all when it also comes from another relay, or when the member keeps it.
 *
 * @param onlyInPantry by id, see [PantryPosts.holds]
 * @param isKept whether it's saved wherever it came from, or null while that can't be told
 * @param findOut makes [isKept] able to tell, if it can. What still can't be told then is saved.
 * @param mayBeSaved false for one that was deleted or muted since it came
 */
class UnsavedPosts(
    private val onlyInPantry: (String) -> Boolean,
    private val isKept: (NostrEvent) -> Boolean?,
    private val findOut: suspend () -> Unit,
    private val mayBeSaved: (NostrEvent) -> Boolean,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val save: (NostrEvent) -> Unit,
) {
    private val posts = ConcurrentHashMap<String, NostrEvent>()
    private val finding = AtomicBoolean()
    /** After [findOut] didn't help, it isn't asked again until then. */
    @Volatile private var askAgainAt = 0L

    /** @return true when [event] isn't to be saved now. It's kept here instead. */
    fun holdBack(event: NostrEvent): Boolean {
        // Without a signature it's a private reply, which is always saved.
        if (event.kind !in KINDS || event.sig.isEmpty() || !onlyInPantry(event.id)) return false
        val kept = isKept(event)
        if (kept == true || (kept == null && now() < askAgainAt)) return false
        posts[event.id] = event
        if (kept == null) askWhatIsKept()
        recheck(event.id) // it may have come from another relay, or been kept, just now
        return true
    }

    private fun askWhatIsKept() {
        if (!finding.compareAndSet(false, true)) return
        scope.launch {
            try {
                findOut()
            } finally {
                if (posts.values.any { isKept(it) == null }) askAgainAt = now() + ASK_AGAIN_MS
                finding.set(false)
                for (id in posts.keys) recheck(id, saveIfUnknown = true)
            }
        }
    }

    /** One of them came from another relay. */
    fun recheck(id: String) = recheck(id, saveIfUnknown = false)

    /** What the member keeps has changed. */
    fun recheckAll() {
        for (id in posts.keys) recheck(id)
    }

    private fun recheck(id: String, saveIfUnknown: Boolean) {
        val event = posts[id] ?: return
        if (!onlyInPantry(id) || (isKept(event) ?: saveIfUnknown)) keep(event)
    }

    /** Save it if it's one of these: the member uses it for something that has to work offline. */
    fun keep(event: NostrEvent) {
        // The copy from here, which was passed on by the pool. Not one that only now arrived.
        val held = posts.remove(event.id) ?: return
        if (mayBeSaved(held)) save(held)
    }

    fun remove(id: String) {
        posts.remove(id)
    }

    operator fun get(id: String): NostrEvent? = posts[id]

    /** [saved], newest first, with the ones from here that belong with them. */
    fun addTo(saved: List<NostrEvent>, limit: Int, belongs: (NostrEvent) -> Boolean): List<NostrEvent> {
        val more = posts.values.filter(belongs)
        if (more.isEmpty()) return saved
        return (saved + more).distinctBy { it.id }.sortedByDescending { it.created_at }.take(limit)
    }

    /** The date of the oldest one from [since] on by one of [authors]. A feed has to ask from there again. */
    fun oldest(since: Long, authors: Set<String>): Long? =
        posts.values.filter { it.created_at >= since && it.pubkey in authors }.minOfOrNull { it.created_at }

    /** The dates of the ones of [kinds]. What was fetched has to be fetched there again. */
    fun dates(kinds: Set<Int>): List<Long> = posts.values.filter { it.kind in kinds }.map { it.created_at }

    companion object {
        private const val ASK_AGAIN_MS = 60_000L

        /** What is shown with Repost or Broadcast, of the kinds that are saved. */
        val KINDS = setOf(1, 6, 20, 21, 22, 30023, Nip22.KIND_COMMENT, Nip88.KIND_POLL, Nip69.KIND_ZAP_POLL)
    }
}

/**
 * What stays on this phone wherever it came from: the member's own posts, what is in their
 * bookmarks and lists, and their saved recipes.
 */
class SavedByMember(
    private val isOwn: (pubkey: String) -> Boolean,
    private val bookmarks: BookmarkRepository,
    private val bookmarkSets: BookmarkSetRepository,
    private val recipeCoordinates: () -> Set<String>,
    /** Whether [recipeCoordinates] can be relied on, see [RecipeBookmarkRepository.listsKnown]. */
    private val recipesKnown: () -> Boolean,
) {
    /** Null when it can't be told yet. */
    fun has(event: NostrEvent): Boolean? {
        if (isOwn(event.pubkey) || bookmarks.isBookmarked(event.id)) return true
        val sets = bookmarkSets.ownSets.value
        if (sets.any { event.id in it.eventIds }) return true
        val address = event.address()
        if (address != null) {
            if (address in bookmarks.getCoordinates() || sets.any { address in it.coordinates }) return true
            if (address in recipeCoordinates()) return true
        }
        // It may be in a private part that couldn't be read.
        if (bookmarks.signed().isUnread() || sets.any { bookmarkSets.signed(it.pubkey, it.dTag).isUnread() }) return true
        return if (address != null && !recipesKnown()) null else false
    }

    private fun SignedList?.isUnread() = this != null && privateTags == null

    private fun NostrEvent.address(): String? {
        if (kind !in 30000..39999) return null
        val name = tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)?.trim() ?: return null
        return "$kind:$pubkey:$name"
    }
}
