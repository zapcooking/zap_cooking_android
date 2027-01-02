package cooking.zap.app.repo

import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.relay.RelayPool

/**
 * Fetch a peer's kind 10050 DM relays from indexer relays + the connected pool.
 *
 * Shared by [cooking.zap.app.viewmodel.DmConversationViewModel] (peer DM send) and
 * [cooking.zap.app.viewmodel.ComposeViewModel] (private reply send) so both code paths
 * use the same indexer set, 4s collection window, and LRU cache via [DmRepository].
 *
 * Empty when they have none, and null when no relay answered: then nobody knows.
 */
object DmRelayLookup {
    suspend fun fetch(
        pubkey: String,
        relayPool: RelayPool,
        dmRepo: DmRepository,
        forceRefresh: Boolean = false
    ): List<String>? {
        if (!forceRefresh) {
            dmRepo.getCachedDmRelays(pubkey)?.let { return it }
        }

        val subId = "dm_relay_${pubkey.take(8)}"
        val filter = Filter(
            kinds = listOf(Nip51.KIND_DM_RELAYS),
            authors = listOf(pubkey),
            limit = 1
        )
        val found = relayPool.newestAnswer(subId, filter)
        if (found.event != null) {
            val urls = Nip51.parseRelaySet(found.event)
            if (urls.isNotEmpty()) {
                dmRepo.cacheDmRelays(pubkey, urls)
                return urls
            }
        }
        return if (found.answered) emptyList() else null
    }
}
