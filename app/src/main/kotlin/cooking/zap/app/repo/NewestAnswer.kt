package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What a lookup gave. Without an [event], [answered] tells "there is none" from "no relay answered". */
internal class LookupResult(val event: NostrEvent?, val answered: Boolean)

/**
 * Asks the indexer relays and the connected pool for [filter], collects for 4 seconds, and
 * returns the newest event.
 */
internal suspend fun RelayPool.newestAnswer(subId: String, filter: Filter): LookupResult {
    val request = ClientMessage.req(subId, filter)
    val answers = mutableListOf<NostrEvent>()
    var answered = false
    try {
        withTimeoutOrNull(4000L) {
            // Listening before any relay is asked, as below.
            launch(start = CoroutineStart.UNDISPATCHED) { eoseSignals.collect { if (it == subId) answered = true } }
            relayEvents
                // Listening before any relay is asked: relayEvents keeps nothing for a late listener.
                .onSubscription {
                    for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                        sendToRelayOrEphemeral(url, request, skipBadCheck = true)
                    }
                    sendToAll(request)
                }
                .filter { it.subscriptionId == subId }
                .collect { answers.add(it.event) }
        }
    } finally {
        // Also when the screen closes first: a relay takes only so many open requests. And only where
        // it was asked: the name has a part of someone's pubkey.
        closeExceptOn(subId, keep = emptySet())
    }

    return LookupResult(answers.maxByOrNull { it.created_at }, answered)
}
