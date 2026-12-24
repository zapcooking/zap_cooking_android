package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.BiteDeletion
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The "Delete this Bite?" dialog. */
data class BiteDeleteUi(
    val clip: NostrEvent,
    /** Other posts of the same video that go too. Null while they're looked for. */
    val others: Int? = null,
    val deleting: Boolean = false,
    val problem: Problem? = null,
    /** It's deleted, but not every relay has confirmed. */
    val partly: Boolean = false,
) {
    enum class Problem { NOT_SIGNED, UNCONFIRMED }
}

/** One for the app: a request on its way isn't lost when the cook goes to another screen. */
class BiteDeleteViewModel : ViewModel() {
    /** What the dialog needs from the app. */
    class Sources(
        val deletion: BiteDeletion,
        val account: () -> String?,
        val signer: () -> NostrSigner?,
        /** The request, once a relay has it. */
        val onDeleted: (NostrEvent) -> Unit,
    )

    private val _ui = MutableStateFlow<BiteDeleteUi?>(null)
    /** Null when the dialog isn't open. */
    val ui: StateFlow<BiteDeleteUi?> = _ui

    private val _deleted = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Every relay we publish to has confirmed. */
    val deleted: SharedFlow<Unit> = _deleted

    private var sources: Sources? = null
    private var relays: List<String> = emptyList()
    private var doomed: BiteDeletion.Doomed? = null
    private var signed: NostrEvent? = null
    private var looking: Job? = null

    /** Ask before deleting [clip]. Only its creator can, with an account that can sign. */
    fun open(clip: NostrEvent, seenOn: List<String>, from: Sources) {
        if (_ui.value?.deleting == true || from.account() != clip.pubkey || from.signer() == null) return
        close()
        sources = from
        relays = seenOn
        _ui.value = BiteDeleteUi(clip)
        looking = viewModelScope.launch {
            val found = from.deletion.findCopies(clip, seenOn)
            doomed = found
            _ui.value = _ui.value?.copy(others = found.others)
        }
    }

    /** Does nothing while the request is being sent. */
    fun close() {
        if (_ui.value?.deleting == true) return
        looking?.cancel()
        doomed = null
        signed = null
        _ui.value = null
    }

    /** Another account has nothing to do with this clip. */
    fun accountChanged() {
        val clip = _ui.value?.clip ?: return
        if (sources?.account?.invoke() != clip.pubkey) close()
    }

    fun confirm() {
        val from = sources ?: return
        val asked = _ui.value?.takeIf { !it.deleting && !it.partly } ?: return
        val target = doomed ?: return
        val owner = asked.clip.pubkey
        _ui.value = asked.copy(deleting = true, problem = null)
        viewModelScope.launch {
            val result = from.deletion.delete(target, owner, from.signer(), from.account, relays, signed)
            val open = asked.copy(deleting = false, problem = null)
            when (result) {
                is BiteDeletion.Result.Deleted -> {
                    from.onDeleted(result.request)
                    _ui.value = open.copy(partly = true).takeIf { !result.everywhere }
                    if (result.everywhere) _deleted.tryEmit(Unit)
                }
                is BiteDeletion.Result.Unconfirmed -> {
                    signed = result.request
                    _ui.value = open.copy(problem = BiteDeleteUi.Problem.UNCONFIRMED)
                }
                BiteDeletion.Result.NotSigned -> _ui.value = open.copy(problem = BiteDeleteUi.Problem.NOT_SIGNED)
                BiteDeletion.Result.Stopped -> _ui.value = null
            }
            accountChanged()
        }
    }
}
