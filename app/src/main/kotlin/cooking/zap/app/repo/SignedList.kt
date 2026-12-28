package cooking.zap.app.repo

import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.OwnLists.Draft
import kotlinx.serialization.Serializable

/**
 * One of the member's lists as they last signed it, with its public and private entries apart.
 * A new version starts from this one and changes a single entry, so everything else in it stays:
 * private entries stay private, and what the app doesn't know is kept.
 *
 * Copies saved before the two were kept apart don't have this. They are read again before a change.
 */
@Serializable
data class SignedList(
    val tags: List<List<String>>,
    val content: String,
    /** Empty when there are none. Null when there is a private part that couldn't be read. */
    val privateTags: List<List<String>>?,
) {
    /** Says that a private part has to be changed that can't be read. */
    class PrivatePartUnread : Exception("the private part of this list can't be read")

    val hasPrivatePart: Boolean get() = content.isNotBlank() || privateTags.orEmpty().isNotEmpty()

    /** By type and value: the same post with another relay hint is the same entry. */
    private fun List<List<String>>.has(entry: List<String>) = any { it.size >= 2 && it[0] == entry[0] && it[1] == entry[1] }

    private fun List<List<String>>.without(entry: List<String>) = filterNot { it.size >= 2 && it[0] == entry[0] && it[1] == entry[1] }

    /**
     * This list with [entry] added, or null when it's there already, on either side.
     * @param privately where it goes. The rest of the list stays where it is.
     */
    suspend fun adding(entry: List<String>, privately: Boolean, encrypt: suspend (String) -> String): SignedList? {
        if (tags.has(entry) || privateTags.orEmpty().has(entry)) return null
        if (!privately) return withPrivate(tags + listOf(entry), privateTags, encrypt)
        return withPrivate(tags, (privateTags ?: throw PrivatePartUnread()) + listOf(entry), encrypt)
    }

    /** This list with [entry] removed from both sides, or null when it isn't there. */
    suspend fun removing(entry: List<String>, encrypt: suspend (String) -> String): SignedList? {
        if (!tags.has(entry) && !privateTags.orEmpty().has(entry)) return null
        return withPrivate(tags.without(entry), privateTags?.without(entry), encrypt)
    }

    /** The encrypted text stays as it is unless what's in it changed. An emptied one still says the list is private. */
    private suspend fun withPrivate(tags: List<List<String>>, private: List<List<String>>?, encrypt: suspend (String) -> String): SignedList {
        val isWritten = private == null || (private == privateTags && (content.isNotBlank() || private.isEmpty()))
        return SignedList(tags, if (isWritten) content else encrypt(Nip51.buildPrivateContent(private!!)), private)
    }

    /** The version to sign. [saved] gets the private part along, so a signer app isn't asked to unlock it again. */
    fun toDraft(saved: suspend (NostrEvent, privateText: String?) -> Unit) = Draft(tags, content) { event ->
        saved(event, privateTags?.takeIf { content.isNotBlank() }?.let(Nip51::buildPrivateContent))
    }

    /**
     * Whether signing [draft] in place of this list would make something private public. A private
     * part that couldn't be read can't be compared, so it has to go out again unchanged.
     */
    fun wouldOpen(draft: Draft): Boolean {
        val private = privateTags ?: return draft.content != content
        return draft.tags.any { it.size >= 2 && private.has(it) && !tags.has(it) }
    }

    companion object {
        val EMPTY = SignedList(emptyList(), "", emptyList())

        /** @param privateText the decrypted private part, or null when it couldn't be read. */
        fun of(event: NostrEvent, privateText: String?) = SignedList(
            event.tags, event.content,
            if (event.content.isBlank()) emptyList() else privateText?.let(Nip51::parsePrivateTagsOrNull),
        )
    }
}
