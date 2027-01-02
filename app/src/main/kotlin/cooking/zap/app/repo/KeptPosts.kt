package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** How far one try to publish a post got. */
interface PostProgress {
    /**
     * The same post as it was signed for an earlier try, when a relay may have it. Sending this one
     * can't publish it twice.
     */
    val again: NostrEvent? get() = null
    /** Waits until its text is on the phone. Before the signer is asked, as that can close the app. */
    suspend fun kept()
    /** Signed, and about to be sent. */
    suspend fun sending(event: NostrEvent)
    /** At least one relay was given it. */
    fun sent()
    /** It stopped before that. Does nothing after [sent]. */
    fun notSent()
}

/** A post as the composer had it when the member published it. */
@Serializable
data class KeptPost(
    val id: String = UUID.randomUUID().toString(),
    val state: State = State.WAITING,
    /** The event that was sent, while it isn't known whether a relay has it. */
    val eventId: String? = null,
    val sentAs: SentPost? = null,
    /** Whether the member was told what became of it. */
    val told: Boolean = false,

    /** As typed, with [mentions] as places in it. */
    val text: String,
    val mentions: List<String> = emptyList(),
    /** Encoded like [LastDraftCache]'s. */
    val media: String = "",
    /** The events this answers or quotes. */
    val replyTo: String? = null,
    val quoteTo: String? = null,
    val replyRelayHint: String = "",
    val rootRelayHint: String = "",
    val rootAuthor: String? = null,
    /** The saved draft it was written from. That stays until a relay has the post. */
    val draftId: String? = null,

    val explicit: Boolean = false,
    val privateReply: Boolean = false,
    /** An answer to a private reply, which can't be made public. */
    val privateReplyLocked: Boolean = false,
    /** Who gets that answer, when the draft it came from said so. */
    val privateRecipient: String? = null,
    val gallery: Boolean = false,
    val poll: Boolean = false,
    val pollOptions: List<String> = emptyList(),
    val pollMultipleChoice: Boolean = false,
    val zapPoll: Boolean = false,
    val zapPollMinSats: Long? = null,
    val zapPollMaxSats: Long? = null,
    val zapPollConsensus: Int? = null,
    val scheduled: Boolean = false,
    val scheduledAt: Long? = null,
) {
    enum class State {
        /** Being signed, or waiting for that. */
        WAITING,
        /** Given to a relay, which hasn't answered. */
        SENT,
        /** No relay was given it. */
        NOT_SENT,
        /** Given to a relay, but none said it has it. */
        NOT_CONFIRMED,
    }

    /** Only what the member decides: the words, the place and the options. */
    internal fun said() = copy(
        id = "", state = State.WAITING, eventId = null, sentAs = null, told = false, draftId = null,
        // Relay hints can change between two tries, and so can how the same event is written down.
        replyTo = replyEvent()?.id ?: replyTo, quoteTo = quoteEvent()?.id ?: quoteTo,
        replyRelayHint = "", rootRelayHint = "", rootAuthor = null,
    )

    /** Whether it can be offered in the composer again. */
    val ended get() = state == State.NOT_SENT || state == State.NOT_CONFIRMED

    fun replyEvent(): NostrEvent? = replyTo?.let(::event)
    fun quoteEvent(): NostrEvent? = quoteTo?.let(::event)
    private fun event(json: String) = runCatching { NostrEvent.fromJson(json) }.getOrNull()
}

/** A signed post that a relay may have, though none said so. [said] is what the member had written then. */
@Serializable
data class SentPost(val event: NostrEvent, val said: KeptPost)

/**
 * Posts that no relay is known to have, so the member doesn't lose the text. Kept on the phone for
 * each account, without asking its signer: that is often what just went wrong. Nothing here sends
 * a post again; the member does that from the composer.
 */
class KeptPosts(
    private val store: UnsentGroceryStore,
    private val scope: CoroutineScope,
    /** How long relays get to say they have a post. */
    private val confirmMs: Long = 10_000,
    /** How long the same signed post can be sent again. It keeps its date, so later nobody would see it. */
    private val sameForMs: Long = 24 * 60 * 60_000L,
    private val now: () -> Long = System::currentTimeMillis,
    /** Reads and writes the files, one after the other. Never the main thread. */
    disk: CoroutineDispatcher = DISK,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    /** Not stopped with [scope]: what was changed last must still be written. */
    private val files = CoroutineScope(SupervisorJob() + disk)
    private val accounts = HashMap<String, Account>()
    private var shownFor: String? = null

    /** Event to account, for posts a relay may still confirm. */
    private val unconfirmed = ConcurrentHashMap<String, String>()

    /** A relay has this post, whose account comes first. The last says if it was sent since the app was opened. */
    var onConfirmed: (String, KeptPost, Boolean) -> Unit = { _, _, _ -> }
    private val sentNow = ConcurrentHashMap.newKeySet<String>()

    private val _notice = MutableStateFlow<KeptPost?>(null)

    /** A post of the account in use whose member hasn't been told yet. */
    val notice: StateFlow<KeptPost?> = _notice

    /** Tell about the posts of this account from now on. */
    @Synchronized
    fun show(owner: String?) {
        shownFor = owner
        owner?.let(::account)
        updateNotice()
    }

    /** Waits until what was saved for this account has been read. */
    suspend fun ready(owner: String) = synchronized(this) { account(owner) }.reading.join()

    /** The member closed [post]'s message. */
    fun noticeSeen(owner: String, post: KeptPost) = change(owner, post.id) {
        // It may say something else by now.
        if (it.state == post.state) it.copy(told = true) else it
    }

    /** Keep [post], in place of the one it was made from, and follow this try to publish it. */
    @Synchronized
    fun keep(owner: String, post: KeptPost, replaces: String? = null): PostProgress {
        val before = list(owner).firstOrNull { it.id == replaces }?.sentAs
        save(owner, list(owner).filter { it.id != replaces } + post.copy(sentAs = before))
        return Progress(owner, post.id, before, before?.event?.takeIf {
            before.said == post.said() && canGoAgain(it)
        })
    }

    /**
     * Not one from too long ago, nor one dated in the future because the phone's clock was ahead:
     * relays may refuse that, and it would stay on top of everyone's feed.
     */
    fun canGoAgain(event: NostrEvent) = now() - event.created_at * 1000 in -AHEAD_MS until sameForMs

    private inner class Progress(
        private val owner: String, private val id: String, private val before: SentPost?, override val again: NostrEvent?,
    ) : PostProgress {
        @Volatile private var out = false

        override suspend fun kept() = written(owner)

        override suspend fun sending(event: NostrEvent) {
            sentNow += event.id
            // Before it's sent, as the app may be closed right after that.
            change(owner, id) {
                // Each try to send a private reply is wrapped anew.
                val sentAs = if (event.kind == 1059) before else SentPost(event, it.said())
                it.copy(state = KeptPost.State.SENT, eventId = event.id, sentAs = sentAs)
            }
            written(owner)
        }

        override fun sent() {
            out = true
            scope.launch {
                delay(confirmMs)
                change(owner, id) {
                    if (it.state == KeptPost.State.SENT) it.copy(state = KeptPost.State.NOT_CONFIRMED, told = false) else it
                }
            }
        }

        override fun notSent() {
            if (!out) change(owner, id) {
                // No relay got it this time. One may still have it from before.
                if (it.ended) it else it.copy(state = KeptPost.State.NOT_SENT, eventId = null, told = false, sentAs = before)
            }
        }
    }

    /** The member stopped this post, or changed it since. There is nothing to tell. */
    fun takeBack(owner: String, id: String, changed: (KeptPost) -> KeptPost = { it }) = change(owner, id) {
        val now = changed(it).copy(id = it.id, state = it.state, eventId = it.eventId, told = it.told, sentAs = it.sentAs)
        if (it.ended && now == it) it else now.copy(state = KeptPost.State.NOT_SENT, eventId = null, told = true)
    }

    /** It isn't needed any more. */
    @Synchronized
    fun drop(owner: String, id: String) {
        val posts = list(owner)
        if (posts.any { it.id == id }) save(owner, posts.filter { it.id != id })
    }

    /** A relay has this event, by its own answer or by sending it to us. */
    fun confirmed(eventId: String) {
        val owner = unconfirmed[eventId] ?: return
        val post = synchronized(this) {
            val post = list(owner).firstOrNull { it.eventId == eventId } ?: return
            save(owner, list(owner) - post)
            post
        }
        onConfirmed(owner, post, eventId in sentNow)
    }

    /**
     * What to put in a composer that was opened to answer or quote this, or for a new post. Then it's
     * the newest one, whatever it belongs to. One that is still on its way isn't offered.
     */
    @Synchronized
    fun forComposer(owner: String, replyTo: String?, quoteTo: String?): KeptPost? = list(owner).lastOrNull {
        it.ended && (replyTo == null && quoteTo == null ||
            it.replyEvent()?.id == replyTo && it.quoteEvent()?.id == quoteTo)
    }

    /** The newer text of a draft the member opens. */
    @Synchronized
    fun ofDraft(owner: String, draftId: String): KeptPost? = list(owner).lastOrNull { it.ended && it.draftId == draftId }

    /** Whether a post was made from this draft. Offering the draft could publish it twice. */
    @Synchronized
    fun holdsDraft(owner: String, draftId: String?): Boolean = draftId != null && list(owner).any { it.draftId == draftId }

    /** Erase what is kept for an account that is removed from the phone. */
    @Synchronized
    fun forget(owner: String) {
        accounts.remove(owner)?.gone = true
        watch(owner, emptyList())
        files.launch {
            for (file in filesOf(owner)) try {
                store.write(file, null)
            } catch (e: Exception) {
                Log.w(TAG, "not erased: ${e.javaClass.simpleName}")
            }
        }
        updateNotice()
    }

    @Synchronized
    private fun change(owner: String, id: String, change: (KeptPost) -> KeptPost) {
        val posts = list(owner)
        val post = posts.firstOrNull { it.id == id } ?: return
        val changed = change(post)
        if (changed != post) save(owner, posts.map { if (it.id == id) changed else it })
    }

    private fun list(owner: String): List<KeptPost> = account(owner).posts

    /** One account's posts. Everything here is used with the lock on [KeptPosts] held. */
    private inner class Account(val owner: String) {
        var posts: List<KeptPost> = emptyList()
        /** The account was removed from the phone. */
        var gone = false
        /** The files that can be read. The first is written. */
        var usable: List<String> = emptyList()
        /** What the others have is in [posts] too, and goes from there once that is written. */
        var spare: List<String> = emptyList()
        val reading: Job = files.launch { read(this@Account) }
    }

    private fun account(owner: String): Account = accounts.getOrPut(owner) { Account(owner) }

    /** A file that can't be read is left as it is, and new posts go in the second one. */
    private fun filesOf(owner: String) = listOf(owner, "${owner}_2")

    private fun read(account: Account) {
        val found = LinkedHashMap<String, List<KeptPost>>()
        for (file in filesOf(account.owner)) try {
            found[file] = store.read(file)?.let { json.decodeFromString<List<KeptPost>>(it) }.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "not read: ${e.javaClass.simpleName}")
        }
        // The app was closed while these were on their way, so nothing works on them any more.
        val saved = found.values.flatten().distinctBy { it.id }.map {
            when (it.state) {
                KeptPost.State.WAITING -> it.copy(state = KeptPost.State.NOT_SENT, told = false)
                KeptPost.State.SENT -> it.copy(state = KeptPost.State.NOT_CONFIRMED, told = false)
                else -> it
            }
        }
        synchronized(this) {
            if (account.gone) return
            account.usable = found.keys.toList()
            account.spare = found.keys.drop(1).filter { found[it]!!.isNotEmpty() }
            // One may have been kept while this was read.
            account.posts = saved + account.posts
            watch(account.owner, account.posts)
            updateNotice()
        }
    }

    private fun save(owner: String, posts: List<KeptPost>) {
        val account = account(owner)
        account.posts = posts
        watch(owner, posts)
        files.launch { write(account) }
        updateNotice()
    }

    /** Waits until every change so far is in the file. */
    private suspend fun written(owner: String) {
        val account = synchronized(this) { accounts[owner] } ?: return
        files.launch { write(account) }.join()
    }

    /** Runs after [read], as files are used one after the other. */
    private fun write(account: Account) {
        val (posts, file, spare) = synchronized(this) {
            if (account.gone) return
            Triple(account.posts, account.usable.firstOrNull(), account.spare)
        }
        try {
            // Without a file they are kept until the app is closed.
            store.write(file ?: return, if (posts.isEmpty()) null else json.encodeToString(posts))
            spare.forEach { store.write(it, null) }
            synchronized(this) { account.spare = emptyList() }
        } catch (e: Exception) {
            Log.w(TAG, "not written: ${e.javaClass.simpleName}")
        }
    }

    private fun watch(owner: String, posts: List<KeptPost>) {
        val ids = posts.mapNotNull { it.eventId }
        unconfirmed.entries.removeAll { it.value == owner && it.key !in ids }
        ids.forEach { unconfirmed[it] = owner }
    }

    private fun updateNotice() {
        _notice.value = shownFor?.let { accounts[it] }?.posts?.firstOrNull { it.ended && !it.told }
    }

    private companion object {
        const val TAG = "KeptPosts"
        /** How far a clock can be off without it mattering. */
        const val AHEAD_MS = 5 * 60_000L
        /** One for the whole app: what an earlier screen still writes comes before the next one reads. */
        val DISK = Dispatchers.IO.limitedParallelism(1)
    }
}
