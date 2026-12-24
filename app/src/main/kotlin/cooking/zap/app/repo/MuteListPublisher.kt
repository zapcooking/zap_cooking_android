package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.sendAndConfirm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Publishes the changes waiting in [MuteRepository] (kind 10000).
 *
 * The whole list is one event, shared with the member's other apps, so publishing an
 * incomplete one deletes the rest. Each change is made on the newest list the member's own
 * relays have. When that list can't be found out or can't be read, nothing is published and
 * the changes wait.
 */
class MuteListPublisher(
    private val relayPool: RelayPool,
    outboxRouter: OutboxRouter,
    userReadRelaysProvider: () -> List<String>,
    private val scope: CoroutineScope,
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
    private val confirmMs: Long = 8_000,
    private val retryMs: List<Long> = listOf(30_000, 120_000, 600_000),
) {
    private val reader = OwnRecordReader(relayPool, readTimeouts)
    private val ownRelays =
        OwnRecordRelays(relayPool, outboxRouter, readTimeouts, setOf(RelayConfig.MEMBERS_RELAY), userReadRelaysProvider)
    private val work = SupervisorJob(scope.coroutineContext[Job])
    private val latest = AtomicInteger()

    /** Publish what's waiting, now or after a few tries. Called after each change and at each start. */
    fun start(mutes: MuteRepository, signer: NostrSigner?): Job? {
        val account = mutes.account
        // A read-only account can't save a list, and another account's signer mustn't.
        if (signer == null || signer.pubkeyHex != account.pubkey || !account.hasWork) return null
        val mine = latest.incrementAndGet()
        return scope.launch(work + Dispatchers.Default) {
            for (wait in listOf(0L) + retryMs) {
                delay(wait)
                // A later call has taken over.
                if (latest.get() != mine) return@launch
                if (account.publishing.withLock { publish(mutes, account, signer) }) return@launch
            }
        }
    }

    /** For another account. What's waiting stays with the one it was made on. */
    fun reset() = work.cancelChildren()

    /** False when it's worth trying again. */
    private suspend fun publish(mutes: MuteRepository, account: AccountMutes, signer: NostrSigner): Boolean {
        // Another copy of the app may have just done it.
        if (!account.hasWork) return true
        val author = signer.pubkeyHex
        val (own, known) = ownRelays.own("mutes-", author)
        if (!known) return false
        val read = reader.readNewest("mute-list-", author, Nip51.KIND_MUTE_LIST, counted = own, also = ownRelays.others())
        if (!read.complete) return false
        val newest = account.newest(read.events)
        try {
            val waiting: Map<MuteItem, Boolean>
            val changed: MuteListContents?
            if (newest != null) {
                val contents = MuteListContents.read(newest, signer)
                if (contents == null) {
                    account.keepUnread(newest)
                    return false
                }
                account.accept(newest, contents, evenIfOlder = true)
                waiting = account.waiting
                changed = contents.with(waiting)
            } else {
                // Their relays have no list, so this is the first one.
                waiting = account.waiting
                changed = MuteListContents.EMPTY.with(account.listed.associateWith { true } + waiting)
            }
            if (changed == null) {
                account.done(waiting)
                return true
            }
            val event = signer.signEvent(
                kind = Nip51.KIND_MUTE_LIST,
                content = changed.privateJson()?.let { signer.nip44Encrypt(it, author) }.orEmpty(),
                tags = changed.publicTags,
                // Newer than the one it replaces, even if that one is dated ahead.
                createdAt = maxOf(System.currentTimeMillis() / 1000, account.date + 1),
            )
            if (event.pubkey != author || mutes.account !== account) return true
            if (!relayPool.sendAndConfirm(event, own.distinctBy(RelayConfig::normalizeForCompare), confirmMs)) return false
            account.accept(event, changed, published = waiting)
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the mute list wasn't published: ${e.message}")
            // Don't ask someone again who just said no. The next start does.
            return e is SignerRejectedException || e is SignerCancelledException
        }
    }

    private companion object {
        const val TAG = "MuteListPublisher"
    }
}
