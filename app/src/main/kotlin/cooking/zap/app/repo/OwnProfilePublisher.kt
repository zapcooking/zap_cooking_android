package cooking.zap.app.repo

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.ProfileEdit
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool

/**
 * Publishes a change to the signed-in user's profile. It starts from their newest profile
 * and changes only what it's told to ([ProfileEdit]). When that profile can't be loaded,
 * nothing is published.
 */
class OwnProfilePublisher(
    private val relayPool: RelayPool,
    private val eventRepo: EventRepository,
) {
    enum class Result { PUBLISHED, PROFILE_NOT_LOADED, NO_RELAYS }

    private val reader = OwnRecordReader(relayPool)

    /** @param changes field name to new value. A blank value removes the field. */
    suspend fun publish(signer: NostrSigner, changes: Map<String, String>): Result {
        val pubkey = signer.pubkeyHex
        val read = reader.read(
            subIdPrefix = "ownprofile-",
            author = pubkey,
            filter = Filter(kinds = listOf(0), authors = listOf(pubkey), limit = 1),
            counted = relayPool.getWriteRelayUrls(),
            also = RelayConfig.DEFAULT_INDEXER_RELAYS,
        )
        val found = read.events + eventRepo.getCachedEventsByAuthor(pubkey, 0, 1)
        val base = ProfileEdit.base(found, read.complete, eventRepo.profileRepo?.getUpdatedAt(pubkey))
        if (base !is ProfileEdit.Base.Found) return Result.PROFILE_NOT_LOADED
        val content = ProfileEdit.apply(base.event?.content.orEmpty(), changes) ?: return Result.PROFILE_NOT_LOADED

        val event = signer.signEvent(
            kind = 0,
            content = content,
            tags = ProfileEdit.tags(base.event),
            // Relays keep the newest, so it has to be dated after the one it replaces.
            createdAt = maxOf(System.currentTimeMillis() / 1000, (base.event?.created_at ?: 0L) + 1),
        )
        if (relayPool.sendToWriteRelays(ClientMessage.event(event)) == 0) return Result.NO_RELAYS
        // The next edit starts from this one, even before the relays have it.
        eventRepo.cacheEvent(event)
        return Result.PUBLISHED
    }
}
