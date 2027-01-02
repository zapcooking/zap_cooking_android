package cooking.zap.app.bites

import android.util.Log
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Posts a Bite: upload, sign, publish. Each can fail and be tried again without a second post.
 *
 * - The draft is saved after every step, so another try goes on from there: an uploaded video
 *   isn't uploaded again, and a signed event is sent again as it is.
 * - There's one `d` per draft. A changed draft is signed again with that `d` and a later date, so
 *   it replaces the first version instead of joining it.
 * - Before saying that it failed, the relays are asked for the event: one may have taken it
 *   without our hearing back.
 *
 * Nothing goes through a queue: a Bite that's still waiting isn't live.
 */
class BitePost(
    val owner: String,
    private val upload: suspend () -> BiteDraft.Video,
    /** The address of its still, if there is one. The video is safe by then. */
    private val poster: suspend () -> String?,
    private val sign: suspend (BiteTemplate) -> NostrEvent,
    private val send: suspend (NostrEvent, String) -> Answer,
    private val relays: BiteRelays,
    /** Who is signed in. */
    private val account: () -> String?,
    /** The tag naming the app, if the cook wants that. */
    private val client: () -> List<String>?,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    /** A signer app can take a minute. */
    private val signMs: Long = 60_000,
) {
    sealed interface Outcome {
        /** @param everywhere all of the relays we publish to have it. */
        data class Live(val event: NostrEvent, val everywhere: Boolean) : Outcome
        data class NotUploaded(val problem: BiteUpload.Problem?) : Outcome
        data object NotSigned : Outcome
        data object NotPublished : Outcome
        /** Cancelled, or someone else is signed in by now. */
        data object Stopped : Outcome
    }

    /** What a relay said to the event. */
    sealed interface Answer {
        data object Took : Answer
        data object Silent : Answer
        data class Refused(val why: String) : Answer
    }

    /**
     * Answers also when it's cancelled: an event may be out by then, so it first finds out whether
     * a relay has it.
     *
     * @param save keeps the draft. Called after every step that changes it.
     * @param onPublishing from here on it can't be cancelled.
     * @param isLate the phone paused the app for so long that the rest needs another tap.
     */
    suspend fun post(
        start: BiteDraft,
        save: (BiteDraft) -> Unit = {},
        onPublishing: () -> Unit = {},
        isLate: () -> Boolean = { false },
    ): Outcome {
        val context = currentCoroutineContext()
        fun isStopped() = !context.isActive || account() != owner || isLate()

        var draft = start
        if (isStopped()) return Outcome.Stopped
        if (draft.video == null) {
            val video = try {
                upload()
            } catch (e: Exception) {
                return if (isStopped()) Outcome.Stopped else Outcome.NotUploaded((e as? BiteUpload.Unusable)?.problem)
            }
            draft = draft.copy(video = video)
            save(draft)
            if (isStopped()) return Outcome.Stopped
            val still = attempt { poster() }
            if (isStopped()) return Outcome.Stopped
            if (still != null) {
                draft = draft.copy(video = video.copy(poster = still))
                save(draft)
            }
        }

        onPublishing()
        // Twice at most: the second time with a new date, when the first was too old.
        for (again in listOf(false, true)) {
            if (again || !BiteTemplate.isUpToDate(draft, owner, client())) {
                val template = BiteTemplate.of(draft, now(), client()) ?: return Outcome.NotUploaded(null)
                val signed = signed(template) ?: return if (isStopped()) Outcome.Stopped else Outcome.NotSigned
                draft = draft.copy(signed = signed)
                save(draft)
                if (isStopped()) return Outcome.Stopped
            }
            val event = draft.signed ?: return Outcome.NotSigned
            val answers = attempt { tell(event) }.orEmpty()
            var took = answers.count { it == Answer.Took }
            // Also asked when this was cancelled.
            if (took == 0) took = withContext(NonCancellable) { count(event.id, relays) }
            if (took > 0) return Outcome.Live(event, everywhere = took == BiteDeletion.CONFIRM.size)
            if (isStopped()) return Outcome.Stopped
            if (answers.none(::isTooOld)) break
        }
        return Outcome.NotPublished
    }

    /** Null when it fails or is cancelled. Who calls it looks at that next. */
    private suspend fun <T> attempt(what: suspend () -> T): T? = try {
        what()
    } catch (_: CancellationException) {
        null
    } catch (e: Exception) {
        Log.w("BitePost", "${e.javaClass.simpleName}: ${e.message}")
        null
    }

    private suspend fun signed(template: BiteTemplate): NostrEvent? = attempt {
        withTimeoutOrNull(signMs) { sign(template) }?.takeIf {
            // A signer app can answer as another account, or with something else than it was asked.
            it.pubkey == owner && it.kind == Nip71.KIND_ADDRESSABLE_SHORT_VIDEO && it.tags == template.tags &&
                it.content == template.content && it.created_at == template.createdAt &&
                withContext(Dispatchers.Default) { it.verifySignature() }
        }
    }

    private suspend fun tell(event: NostrEvent): List<Answer> = coroutineScope {
        BiteDeletion.CONFIRM.map { url -> async { send(event, url) } }.awaitAll()
    }

    companion object {
        private const val FIND_MS = 5_000L
        private val TOO_OLD = Regex("too old|too far|created_at|timestamp|in the past|expired", RegexOption.IGNORE_CASE)

        /** How many of the relays we publish to have it. */
        suspend fun count(id: String, relays: BiteRelays): Int = coroutineScope {
            BiteDeletion.CONFIRM.map { url ->
                async { relays.askSafely(url, listOf(Filter(ids = listOf(id))), FIND_MS).events.any { it.id == id } }
            }.awaitAll().count { it }
        }

        fun isTooOld(answer: Answer): Boolean = answer is Answer.Refused && TOO_OLD.containsMatchIn(answer.why)
    }
}
