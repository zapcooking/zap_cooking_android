package cooking.zap.app.repo

import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opens private items for an account that uses a signer app. On its own it opens only what the
 * signer allows without showing its screen; anything else waits in [DmRepository] for [openAsking].
 *
 * @param show puts an opened item where it belongs, as for an account with its key on the phone.
 */
class GiftWrapOpener(
    private val dms: DmRepository,
    private val show: (rumor: Nip17.Rumor, wrap: NostrEvent, relayUrl: String) -> Unit,
) {
    private val oneAtATime = Mutex()
    private val requested = AtomicBoolean(false)

    private val _opening = MutableStateFlow(false)
    val opening: StateFlow<Boolean> = _opening

    /** Open what the signer allows without asking. Never brings up its screen. */
    suspend fun openAllowed(signer: NostrSigner) {
        // One run that hasn't started yet is enough for everything waiting by then.
        if (!requested.compareAndSet(false, true)) return
        run {
            requested.set(false)
            openAllowedNow(signer)
        }
    }

    /** The member tapped: the signer may ask for the first item. The rest opens only if it then allows it. */
    suspend fun openAsking(signer: NostrSigner) = run {
        dms.awaitSaved()
        val session = dms.session
        val wrap = dms.nextPendingGiftWrap() ?: return@run
        if (open(signer, wrap, session, ask = true)) openAllowedNow(signer)
        else dms.ifStill(signer.pubkeyHex, session) { dms.setNeedsApproval(true) }
    }

    private suspend fun run(block: suspend () -> Unit) = oneAtATime.withLock {
        _opening.value = true
        try {
            block()
        } finally {
            _opening.value = false
        }
    }

    private suspend fun openAllowedNow(signer: NostrSigner) {
        dms.awaitSaved()
        val session = dms.session
        var refused = 0
        while (true) {
            val wrap = dms.nextPendingGiftWrap() ?: break
            if (open(signer, wrap, session, ask = false)) {
                refused = 0
            } else if (++refused >= minOf(REFUSED_IN_A_ROW, dms.pendingDecryptCount.value)) {
                break
            }
        }
        dms.ifStill(signer.pubkeyHex, session) { dms.setNeedsApproval(dms.pendingDecryptCount.value > 0) }
    }

    /** False if it still waits. Nothing happens once the account has changed. */
    private suspend fun open(signer: NostrSigner, wrap: DmRepository.PendingGiftWrap, session: Int, ask: Boolean): Boolean {
        val id = wrap.event.id
        if (!dms.ifStill(signer.pubkeyHex, session) {}) return false
        if (dms.isSavedMessage(id) || dms.openedBefore(id) != null) {
            dms.ifStill(signer.pubkeyHex, session) { dms.finishPendingGiftWrap(id, dms.openedBefore(id)) }
            return true
        }
        val result = Nip17.openWithSigner(signer, wrap.event, ask, wrap.openedSeal)
        val current = dms.ifStill(signer.pubkeyHex, session) {
            when (result) {
                is Nip17.Opened.Item -> try {
                    show(result.rumor, wrap.event, wrap.relayUrl)
                    dms.finishPendingGiftWrap(id, Nip17.rumorToJson(result.rumor))
                } catch (_: Exception) {
                    // One that can't be shown doesn't hold up the others.
                    dms.finishPendingGiftWrap(id, null)
                }
                Nip17.Opened.Unusable -> dms.finishPendingGiftWrap(id, DmRepository.UNUSABLE)
                Nip17.Opened.Failed -> dms.finishPendingGiftWrap(id, null)
                is Nip17.Opened.NotAllowed -> dms.postponePendingGiftWrap(wrap, result.sealJson)
            }
        }
        return current && result !is Nip17.Opened.NotAllowed
    }

    private companion object {
        /** One item the signer can't open doesn't mean it opens none. */
        const val REFUSED_IN_A_ROW = 3
    }
}
