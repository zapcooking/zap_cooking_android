package cooking.zap.app.nostr

/**
 * The post a repost (NIP-18) is about. A repost can hold a copy of it, and names it in its `e`
 * tag. The copy is used only when its author signed it and it's the post that is named. A private
 * reply has no signature and is never inside a repost.
 */
object RepostedPost {
    /** The signed copy inside [repost], or null. */
    fun copy(repost: NostrEvent): NostrEvent? {
        if (repost.kind != 6 || repost.content.isBlank()) return null
        val post = runCatching { NostrEvent.fromJson(repost.content) }.getOrNull() ?: return null
        val named = namedIds(repost)
        return post.takeIf { (named.isEmpty() || it.id in named) && it.verifySignature() }
    }

    /** The id of the post, for when there is no good copy. */
    fun namedId(repost: NostrEvent): String? = if (repost.kind == 6) namedIds(repost).firstOrNull() else null

    private fun namedIds(repost: NostrEvent) = repost.tags.filter { it.size >= 2 && it[0] == "e" }.map { it[1] }
}
