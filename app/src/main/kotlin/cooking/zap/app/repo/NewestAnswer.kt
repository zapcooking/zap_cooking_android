package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Asks the indexer relays and the connected pool for [filter], collects for 4 seconds, and
 * returns the newest answer, or null when none came.
 */
internal suspend fun RelayPool.newestAnswer(subId: String, filter: Filter): NostrEvent? {
    val request = ClientMessage.req(subId, filter)
    val answers = mutableListOf<NostrEvent>()
    try {
        withTimeoutOrNull(4000L) {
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

    return answers.maxByOrNull { it.created_at }
}
