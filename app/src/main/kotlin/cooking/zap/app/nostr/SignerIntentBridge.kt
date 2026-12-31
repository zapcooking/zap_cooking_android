package cooking.zap.app.nostr

import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "SignerBridge"

sealed class SignResult {
    data class Success(val result: String, val event: String? = null) : SignResult()
    data object Rejected : SignResult()
    data object Cancelled : SignResult()
}

/** How long our screen is in front again before a page that didn't answer counts as closed. */
private const val PAGE_CLOSED_MS = 3_000L

/** One question for the signer app. Its answer goes to [answer]. */
class SignRequest(val intent: Intent) {
    private enum class Page { NOT_OPENED, OPENED, NOT_NEEDED }

    private val result = CompletableDeferred<SignResult>()
    private val page = AtomicReference(Page.NOT_OPENED)

    /** Random, because Android keeps a screen's saved state when the app is started again. */
    val id: String = UUID.randomUUID().toString()

    /** True once, for whoever opens the signer app's page. False when it was opened before or isn't needed anymore. */
    fun open(): Boolean = page.compareAndSet(Page.NOT_OPENED, Page.OPENED)

    /** Only the first answer counts. */
    fun answer(result: SignResult) {
        Log.d(TAG, "answer(${result::class.simpleName}) to question $id")
        this.result.complete(result)
    }

    /**
     * Cancels the question when our screen is in front again and stays there without an answer: the
     * page is gone then. With [openedHere] our screen has to leave the front first: with two
     * windows it can stay in front while the page is open.
     */
    suspend fun cancelWhenPageIsGone(inFront: Flow<Boolean>, openedHere: Boolean, afterMs: Long = PAGE_CLOSED_MS) {
        var left = !openedHere
        inFront.distinctUntilChanged().collectLatest {
            if (!it) {
                left = true
            } else if (left) {
                delay(afterMs)
                answer(SignResult.Cancelled)
            }
        }
    }

    internal fun whenAnswered(then: () -> Unit) {
        result.invokeOnCompletion { then() }
    }

    /** Whoever asks can stop waiting at any time. An opened page then still ends with [answer]. */
    internal suspend fun await(): SignResult = try {
        result.await()
    } catch (e: CancellationException) {
        if (page.compareAndSet(Page.NOT_OPENED, Page.NOT_NEEDED)) answer(SignResult.Cancelled)
        throw e
    }
}

/**
 * Bridges the domain-layer RemoteSigner (which can't launch activities) with the
 * Compose UI layer (which owns the ActivityResultLauncher). Questions take turns: the next
 * one starts when the page of the one before has closed, also if nobody waits for that one anymore.
 */
object SignerIntentBridge {
    private val _pendingRequest = MutableStateFlow<SignRequest?>(null)
    val pendingRequest: StateFlow<SignRequest?> = _pendingRequest

    private val turn = Mutex()

    suspend fun requestSign(intent: Intent): SignResult = requestSignWithRetry(intent) { null }

    /** [retryBlock] can answer silently when it's this question's turn. */
    suspend fun requestSignWithRetry(
        intent: Intent,
        retryBlock: suspend () -> String?
    ): SignResult {
        val type = intent.getStringExtra("type") ?: "unknown"
        Log.d(TAG, "requestSign($type) — waiting for its turn (locked=${turn.isLocked})")
        turn.lock()
        val request = SignRequest(intent)
        var asked = false
        try {
            retryBlock()?.let {
                Log.d(TAG, "requestSign($type) — answered silently")
                return SignResult.Success(it)
            }
            // From here the turn belongs to the question, not to whoever asks.
            request.whenAnswered {
                _pendingRequest.value = null
                turn.unlock()
            }
            asked = true
        } finally {
            if (!asked) turn.unlock()
        }
        _pendingRequest.value = request
        val result = request.await()
        Log.d(TAG, "requestSign($type) — got result: ${result::class.simpleName}")
        return result
    }
}
