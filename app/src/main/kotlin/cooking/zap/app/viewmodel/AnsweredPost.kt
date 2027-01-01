package cooking.zap.app.viewmodel

import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.SavedStateHandle
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RecipeParser

/**
 * What the composer's text belongs to: the post it answers or quotes, and whether the answer is
 * private. Kept with the text, because Android rebuilds the screen (dark mode, font size) and closes
 * the app in the background.
 */
internal class AnsweredPost(private val saved: SavedStateHandle) {
    private val reply = mutableStateOf(read(REPLY_TO))
    private val quote = mutableStateOf(read(QUOTE_TO))

    var replyTo: NostrEvent?
        get() = reply.value
        set(value) {
            reply.value = value
            write(REPLY_TO, value)
        }

    var quoteTo: NostrEvent?
        get() = quote.value
        set(value) {
            quote.value = value
            write(QUOTE_TO, value)
        }

    /** The private reply switch. */
    var isPrivate: Boolean
        get() = saved.get<Boolean>(PRIVATE) == true
        set(value) { saved[PRIVATE] = value }

    /**
     * What the opened draft says about the private post it answers, with that post's id. It counts
     * for that post only.
     */
    private var privateAnswer: Pair<String, Nip37.PrivateAnswer>?
        get() = saved.get<String>(PRIVATE_POST)?.let { it to Nip37.PrivateAnswer(saved.get<String>(RECIPIENT)) }
        set(value) {
            if (value == null) saved.remove<String>(PRIVATE_POST) else saved[PRIVATE_POST] = value.first
            val recipient = value?.second?.recipient
            if (recipient == null) saved.remove<String>(RECIPIENT) else saved[RECIPIENT] = recipient
        }

    fun privateAnswerTo(post: NostrEvent?): Nip37.PrivateAnswer? =
        privateAnswer?.takeIf { it.first == post?.id }?.second

    /** @param answer null, or without [postId], forgets the last one. */
    fun markPrivate(postId: String?, answer: Nip37.PrivateAnswer?) {
        privateAnswer = if (postId != null && answer != null) postId to answer else null
    }

    /** The text was an answer or a quote, and the post couldn't be brought back. */
    private val isLost: Boolean
        get() = (REPLY_TO in saved && replyTo == null) || (QUOTE_TO in saved && quoteTo == null)

    val isEmpty: Boolean get() = REPLY_TO !in saved && QUOTE_TO !in saved && !isPrivate

    /** With [replyTo] and [quoteTo], the text would go out as something the member didn't write. */
    fun isMissing(replyTo: NostrEvent?, quoteTo: NostrEvent?): Boolean =
        replyTo == null && (isPrivate || (quoteTo == null && isLost))

    private fun read(key: String): NostrEvent? =
        saved.get<String>(key)?.let { runCatching { NostrEvent.fromJson(it) }.getOrNull() }

    private fun write(key: String, event: NostrEvent?) {
        if (event == null) {
            saved.remove<String>(key)
            return
        }
        // Android closes an app that saves too much here. Sending needs only the id, the author and
        // the tags. If even those are too long, only that there was a post is kept.
        // A recipe without its text is only known as one when it stands in for it, unsigned.
        val short = event.copy(content = "", sig = if (RecipeParser.isRecipe(event)) "" else event.sig)
        saved[key] = listOf(event, short).map { it.toJson() }.firstOrNull { it.length <= MAX_LENGTH }.orEmpty()
    }

    private companion object {
        const val REPLY_TO = "draft_reply_to"
        const val QUOTE_TO = "draft_quote_to"
        const val PRIVATE = "draft_private_reply"
        const val PRIVATE_POST = "draft_private_post"
        const val RECIPIENT = "draft_private_recipient"
        const val MAX_LENGTH = 100_000
    }
}
