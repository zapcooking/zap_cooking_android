package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Nip13
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.PostProgress
import cooking.zap.app.repo.PowPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class PowStatus {
    data object Idle : PowStatus()
    data class Mining(val kind: Int, val attempts: Long, val difficulty: Int) : PowStatus()
    data class Done(val message: String) : PowStatus()
    data class Failed(val message: String) : PowStatus()
}

class PowManager(
    private val powPrefs: PowPreferences,
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    private val eventRepo: EventRepository,
    private val scope: CoroutineScope
) {
    private val _status = MutableStateFlow<PowStatus>(PowStatus.Idle)
    val status: StateFlow<PowStatus> = _status

    private var miningJob: Job? = null

    val isBusy: Boolean get() = _status.value is PowStatus.Mining

    private suspend fun mineAndSign(signer: NostrSigner, content: String, tags: List<List<String>>, kind: Int): NostrEvent {
        val difficulty = powPrefs.getNoteDifficulty()
        val createdAt = System.currentTimeMillis() / 1000
        _status.value = PowStatus.Mining(kind, 0, difficulty)
        val result = withContext(Dispatchers.Default) {
            Nip13.mine(
                pubkeyHex = signer.pubkeyHex,
                kind = kind,
                content = content,
                tags = tags,
                targetDifficulty = difficulty,
                createdAt = createdAt,
                onProgress = { attempts ->
                    _status.value = PowStatus.Mining(kind, attempts, difficulty)
                }
            )
        }
        return signer.signEvent(kind = kind, content = content, tags = result.tags, createdAt = result.createdAt)
    }

    fun submitNote(
        signer: NostrSigner,
        content: String,
        tags: List<List<String>>,
        kind: Int = 1,
        replyToPubkey: String? = null,
        inboxPubkeys: Collection<String> = replyToPubkey?.let { listOf(it) } ?: emptyList(),
        onPublished: (() -> Unit)? = null,
        progress: PostProgress? = null,
    ) {
        miningJob?.cancel()

        val job = scope.launch {
            try {
                val event = mineAndSign(signer, content, tags, kind)

                val msg = ClientMessage.event(event)
                val sentCount = sendSignedNote(
                    event = event,
                    eventRepo = eventRepo,
                    send = {
                        if (inboxPubkeys.isNotEmpty()) {
                            outboxRouter.publishToInbox(msg, inboxPubkeys)
                        } else {
                            relayPool.sendToWriteRelays(msg)
                        }
                    },
                    reconnect = { relayPool.ensureWriteRelaysConnected() },
                    trackPublish = relayPool::trackPublish,
                    progress = progress,
                    queued = relayPool.followQueued(msg),
                )

                if (sentCount == 0) {
                    _status.value = PowStatus.Failed("No relays connected")
                    delay(3000)
                    _status.value = PowStatus.Idle
                    return@launch
                }

                onPublished?.invoke()

                _status.value = PowStatus.Done("Published to $sentCount relay${if (sentCount != 1) "s" else ""}")
                delay(3000)
                _status.value = PowStatus.Idle
            } catch (e: kotlinx.coroutines.CancellationException) {
                _status.value = PowStatus.Idle
                throw e
            } catch (e: Exception) {
                progress?.notSent()
                _status.value = PowStatus.Failed(e.message ?: "Mining failed")
                delay(3000)
                _status.value = PowStatus.Idle
            }
        }
        // Also when it's cancelled, by the member or by another post, even before it began.
        job.invokeOnCompletion { progress?.notSent() }
        miningJob = job
    }

    /**
     * Mines and signs like [submitNote], and leaves the sending to the caller. Null when the
     * cook stopped it ([cancel]).
     */
    suspend fun signMined(signer: NostrSigner, content: String, tags: List<List<String>>, kind: Int): NostrEvent? {
        miningJob?.cancel()
        val job = scope.async {
            try {
                mineAndSign(signer, content, tags, kind)
            } finally {
                _status.value = PowStatus.Idle
            }
        }
        miningJob = job
        return try {
            job.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    fun cancel() {
        miningJob?.cancel()
        miningJob = null
        _status.value = PowStatus.Idle
    }
}
