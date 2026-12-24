package cooking.zap.app.relay

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Sends [event] to [urls]. True once one of them says it took it. */
suspend fun RelayPool.sendAndConfirm(event: NostrEvent, urls: List<String>, confirmMs: Long): Boolean = coroutineScope {
    val names = urls.mapTo(HashSet(), RelayConfig::normalizeForCompare)
    // Listening before it's sent, or a quick answer is missed.
    val taken = async(start = CoroutineStart.UNDISPATCHED) {
        withTimeoutOrNull(confirmMs) {
            publishResults.first {
                it.eventId == event.id && it.accepted && RelayConfig.normalizeForCompare(it.relayUrl) in names
            }
        } != null
    }
    for (url in urls) sendToRelayOrEphemeral(url, ClientMessage.event(event), skipBadCheck = true, write = true)
    taken.await()
}
