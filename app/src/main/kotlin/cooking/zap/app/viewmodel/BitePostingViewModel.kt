package cooking.zap.app.viewmodel

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.BiteDraft
import cooking.zap.app.bites.BitePost
import cooking.zap.app.bites.BiteRules
import cooking.zap.app.bites.BiteShots
import cooking.zap.app.bites.BiteTemplate
import cooking.zap.app.bites.BiteUpload
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Where the Bite being posted is. */
sealed interface BitePhase {
    data object Idle : BitePhase
    /** @param part 0 to 1 */
    data class Uploading(val part: Double) : BitePhase
    data object Publishing : BitePhase
    data class Live(val event: NostrEvent, val everywhere: Boolean) : BitePhase
    data class Failed(val why: Failure) : BitePhase

    sealed interface Failure {
        /** With a problem, another try with the same video fails as well. */
        data class Upload(val problem: BiteUpload.Problem?) : Failure
        data object Signing : Failure
        data object Publishing : Failure

        /** Not when the same video would be refused again. */
        val canTryAgain: Boolean
            get() = this !is Upload || problem == null || problem == BiteUpload.Problem.NOT_TAKEN
    }

    /** One at a time. */
    val isBusy: Boolean get() = this is Uploading || this == Publishing
}

/**
 * Posts a Bite while its cook does something else in the app, and says where it is. One for the
 * app, so that it outlives the screen it was started from. What can go wrong and be tried again
 * is in [BitePost].
 *
 * Nothing is ever posted without a tap: once it has failed or was stopped, it waits. That's also
 * so when the app was away from the screen for long. The draft and the shots stay until a relay
 * has the Bite.
 *
 * Main thread only.
 */
class BitePostingViewModel(
    /** Milliseconds since the phone started, also while it slept. */
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val awayMs: Long = 2 * 60_000,
) : ViewModel() {
    /** The account a Bite is posted by. */
    class Account(
        val pubkey: String,
        val folder: File,
        val client: () -> List<String>?,
        /** The file is only needed while the video isn't uploaded. */
        val make: (file: File?, onProgress: (Double) -> Unit) -> BitePost,
    )

    private class Posting(val by: Account, val file: File?, var draft: BiteDraft) {
        /** The app was away for too long. */
        var ranOut = false
    }

    private val _phase = MutableStateFlow<BitePhase>(BitePhase.Idle)
    val phase: StateFlow<BitePhase> = _phase
    val isBusy: Boolean get() = _phase.value.isBusy

    /** What's being posted, or can be tried again. A result for any other one is ignored. */
    private var current: Posting? = null
    private var work: Job? = null
    private var leftAt: Long? = null
    private var away: Job? = null

    /**
     * @param file the finished clip, only needed while the draft has no uploaded video.
     * @return false when the one before is still being posted.
     */
    fun start(draft: BiteDraft, file: File?, by: Account): Boolean {
        if (isBusy) return false
        val new = Posting(by, file, draft)
        current = new
        _phase.value = if (draft.video == null) BitePhase.Uploading(0.0) else BitePhase.Publishing
        trySave(draft, by.folder)
        val post = by.make(file) { part -> viewModelScope.launch { uploaded(part, new) } }
        val before = work
        // Runs to its end also when it's stopped: it has to find out what became of a sent event.
        work = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            // One that was stopped may still be winding down.
            withContext(NonCancellable) { before?.join() }
            val outcome = post.post(
                draft,
                save = { keep(it, new) },
                onPublishing = { if (current === new) _phase.value = BitePhase.Publishing },
                isLate = { new.ranOut || isLate },
            )
            finish(outcome, new)
        }
        return true
    }

    fun tryAgain() {
        val last = current ?: return
        if (_phase.value is BitePhase.Failed) start(last.draft, last.file, last.by)
    }

    /** Stops it and keeps the draft. Too late once it's being published. */
    fun cancel() {
        if (_phase.value is BitePhase.Uploading) stop()
    }

    /** The draft is being opened, or the message was closed. Not while it's posting. */
    fun release() {
        if (!isBusy) stop()
    }

    /** One that was sent before turned out to be live. */
    fun showLive(event: NostrEvent, everywhere: Boolean) {
        if (!isBusy) _phase.value = BitePhase.Live(event, everywhere)
    }

    /** Someone else's Bite is never sent on, or shown. */
    fun accountChanged(pubkey: String?) {
        val owner = (_phase.value as? BitePhase.Live)?.event?.pubkey ?: current?.by?.pubkey
        if (owner != null && owner != pubkey) stop()
    }

    /** [request] took down these clips. Nothing here may send one again, or say that it's live. */
    fun deleted(request: NostrEvent, folder: File, client: List<String>?) {
        val gone = request.tags.filter { it.firstOrNull() == "a" }.mapNotNull { it.getOrNull(1) }.toSet()
        fun isGone(d: String) = "${Nip71.KIND_ADDRESSABLE_SHORT_VIDEO}:${request.pubkey}:$d" in gone

        val live = (_phase.value as? BitePhase.Live)?.event
        if (live != null && BiteRules.clipKey(live) in gone) _phase.value = BitePhase.Idle
        val held = current?.takeIf { it.by.pubkey == request.pubkey }?.draft
        val draft = (held ?: BiteDraft.load(folder))?.takeIf { isGone(it.d) } ?: return
        if (held != null) stop()
        val next = draft.afterDeletion(request.pubkey, client)
        if (next != null) trySave(next, folder) else tryEmpty(folder)
    }

    // Away from the screen the phone may pause the app at any moment, and everything here goes on
    // when it comes back, however much later. So after a while it's stopped, and then only finds
    // out whether an event that was already sent has arrived.

    /** The app left the screen. */
    fun left() {
        leftAt = clock()
        away?.cancel()
        away = viewModelScope.launch {
            delay(awayMs)
            timeRanOut()
        }
    }

    /** It's back. */
    fun back() {
        away?.cancel()
        if (isLate) timeRanOut()
        leftAt = null
    }

    private val isLate: Boolean get() = leftAt?.let { clock() - it >= awayMs } == true

    private fun timeRanOut() {
        if (!isBusy) return
        current?.ranOut = true
        work?.cancel()
    }

    private fun stop() {
        work?.cancel()
        current = null
        _phase.value = BitePhase.Idle
    }

    private fun uploaded(part: Double, which: Posting) {
        // It can arrive after the upload is done.
        val before = _phase.value as? BitePhase.Uploading ?: return
        if (current === which && (before.part * 100).toInt() != (part * 100).toInt()) _phase.value = BitePhase.Uploading(part)
    }

    private fun keep(draft: BiteDraft, which: Posting) {
        if (current !== which) return
        which.draft = draft
        trySave(draft, which.by.folder)
    }

    private fun finish(outcome: BitePost.Outcome, done: Posting) {
        val isCurrent = current === done
        if (outcome is BitePost.Outcome.Live) {
            // Also when it was stopped just too late: what's kept would be posted again. Unless the
            // folder has another draft by now, or this one was changed.
            val kept = BiteDraft.load(done.by.folder)
            val isSame = kept?.signed?.id == outcome.event.id && BiteTemplate.isUpToDate(kept, done.by.pubkey, done.by.client())
            if (isCurrent || isSame) tryEmpty(done.by.folder)
        }
        if (!isCurrent) return
        when (outcome) {
            is BitePost.Outcome.Live -> {
                current = null
                _phase.value = BitePhase.Live(outcome.event, outcome.everywhere)
            }
            is BitePost.Outcome.NotUploaded -> fail(BitePhase.Failure.Upload(outcome.problem))
            BitePost.Outcome.NotSigned -> fail(BitePhase.Failure.Signing)
            BitePost.Outcome.NotPublished -> fail(BitePhase.Failure.Publishing)
            BitePost.Outcome.Stopped ->
                // Back after a long time: say how far it came, and wait for a tap.
                if (done.ranOut || isLate) fail(if (done.draft.video == null) BitePhase.Failure.Upload(null) else BitePhase.Failure.Publishing)
                else stop()
        }
    }

    private fun fail(why: BitePhase.Failure) {
        _phase.value = BitePhase.Failed(why)
    }

    /** What isn't stored is still here, for as long as the app is open. */
    private fun trySave(draft: BiteDraft, folder: File) {
        try {
            draft.save(folder)
        } catch (_: IOException) {
        }
    }

    private fun tryEmpty(folder: File) {
        try {
            BiteShots.empty(folder)
        } catch (_: IOException) {
        }
    }
}
