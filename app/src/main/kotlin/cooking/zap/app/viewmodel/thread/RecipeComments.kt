package cooking.zap.app.viewmodel.thread

import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.CommentBlockList

/** Which comments show under a recipe, and in what order. */
object RecipeComments {
    /** Replies below this level aren't indented further. */
    const val MAX_INDENT = 4

    /** Relays aren't trusted to have filtered: [event] must name the recipe itself. */
    fun belongsTo(event: NostrEvent, coordinate: String): Boolean =
        Nip22.isComment(event) && event.tags.any { it.size >= 2 && it[0] == "A" && it[1] == coordinate }

    /** The comment [event] answers, or null when it answers the recipe itself. */
    fun parentId(event: NostrEvent): String? =
        if (Nip22.parentKind(event) == Nip22.KIND_COMMENT) Nip22.parentEventId(event) else null

    /**
     * Oldest first, with replies under the comment they answer, and nothing folded away.
     *
     * - [blocked] comments go, and every reply under them too, as on the website.
     * - [deleted] and [hidden] (the cook's own blocks and muted words) comments go alone.
     *   Their replies stay, under the nearest comment above that still shows.
     */
    fun arrange(
        events: Collection<NostrEvent>,
        blocked: CommentBlockList.Blocked = CommentBlockList.Blocked(),
        deleted: Set<String> = emptySet(),
        hidden: (NostrEvent) -> Boolean = { false },
    ): List<ThreadItem.Post> {
        val byId = events.associateBy { it.id }

        val removed = HashMap<String, Boolean>()
        fun isRemoved(event: NostrEvent): Boolean {
            // Up to the first comment already decided, then the same answer for all of them.
            val path = mutableListOf<String>()
            var at: NostrEvent? = event
            var answer = false
            while (at != null) {
                val known = removed[at.id]
                if (known != null) { answer = known; break }
                if (at.id in path) break
                path += at.id
                val parent = parentId(at)
                // When no relay sent the parent, the reply still says which it was, and whose.
                val parentBlocked = parent != null && parent !in byId &&
                    (parent.lowercase() in blocked.ids || Nip22.parentAuthor(at)?.lowercase() in blocked.authors)
                if (blocked.has(at) || parentBlocked) { answer = true; break }
                at = parent?.let(byId::get)
            }
            path.forEach { removed[it] = answer }
            return answer
        }

        val shown = events.filter { !isRemoved(it) && it.id !in deleted && !hidden(it) }
            .sortedWith(compareBy({ it.created_at }, { it.id }))
        val shownIds = shown.mapTo(HashSet()) { it.id }

        fun shownParent(event: NostrEvent): String {
            val passed = hashSetOf(event.id)
            var parent = parentId(event)
            while (parent != null && parent !in shownIds && passed.add(parent)) {
                parent = byId[parent]?.let(::parentId)
            }
            return parent?.takeIf { it in shownIds } ?: ROOT
        }

        return ThreadFlattener.flatten(
            rootId = ROOT,
            rootEvent = null,
            parentToChildren = shown.groupBy(::shownParent),
            maxSiblingsInline = Int.MAX_VALUE,
            depthCap = Int.MAX_VALUE,
        ).filterIsInstance<ThreadItem.Post>()
    }

    private const val ROOT = "recipe"
}
