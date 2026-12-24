package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What `main` does, to show the tests fail with it. */
@Suppress("UNUSED_PARAMETER")
class MuteListPublisher(
    private val relayPool: RelayPool,
    outboxRouter: OutboxRouter,
    userReadRelaysProvider: () -> List<String>,
    private val scope: CoroutineScope,
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
    confirmMs: Long = 8_000,
    retryMs: List<Long> = emptyList(),
) {
    fun reset() {}

    fun start(muteRepo: MuteRepository, s: NostrSigner?): Job? {
        if (s == null) return null
        return scope.launch {
            val privateJson = Nip51.buildMuteListContent(
                muteRepo.getBlockedPubkeys(),
                muteRepo.getMutedWords(),
                muteRepo.getMutedThreads(),
                muteRepo.getMutedHashtags()
            )
            val encrypted = s.nip44Encrypt(privateJson, s.pubkeyHex)
            val event = s.signEvent(kind = Nip51.KIND_MUTE_LIST, content = encrypted, tags = emptyList())
            relayPool.sendToWriteRelays(ClientMessage.event(event))
            delay(1_000) // for the test's relays to get it
        }
    }
}
