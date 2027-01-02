package cooking.zap.app.repo

import cooking.zap.app.nostr.Filter
import cooking.zap.app.relay.RelayPool

/**
 * Fetch a peer's kind 10002 relay list (NIP-65) from indexer relays + the connected pool,
 * then populate [RelayListRepository] with the freshest result. Caller can then ask the
 * repository for the peer's read/inbox or write/outbox relays.
 *
 * False when no relay answered: then nobody knows whether they have one.
 */
object PeerRelayListLookup {
    suspend fun fetch(
        pubkey: String,
        relayPool: RelayPool,
        relayListRepo: RelayListRepository
    ): Boolean {
        val subId = "rl_${pubkey.take(8)}"
        val filter = Filter(
            kinds = listOf(10002),
            authors = listOf(pubkey),
            limit = 1
        )
        val found = relayPool.newestAnswer(subId, filter)
        found.event?.let { relayListRepo.updateFromEvent(it) }
        return found.answered
    }
}
