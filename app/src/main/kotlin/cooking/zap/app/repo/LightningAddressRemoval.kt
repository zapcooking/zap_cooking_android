package cooking.zap.app.repo

import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** Takes a Lightning address away from the wallet, and out of the member's profile if it's there. */
class LightningAddressRemoval(
    private val ownLists: OwnLists,
    private val eventRepo: EventRepository,
    private val signer: NostrSigner,
) {
    sealed interface Result {
        object Done : Result
        /** Nothing was changed. [message] is for the member, when there is one. */
        class NotRemoved(val message: String?) : Result
        /** The address is gone, but the profile couldn't be changed and may still show it. */
        object StillInProfile : Result
    }

    /** @param fromWallet removes it at the wallet service. */
    suspend fun remove(address: String, fromWallet: suspend () -> kotlin.Result<Unit>): Result {
        val me = signer.pubkeyHex
        // First: once the address is gone there's no button left to try again with.
        if (!ownLists.learn(me, 0, quiet = true)) {
            return Result.NotRemoved(OwnLists.messageFor(0, OwnLists.Result.NOT_LOADED))
        }
        fromWallet().onFailure { return Result.NotRemoved(it.message) }
        var shown = false
        val saved = ownLists.edit(signer, 0, alsoTo = RelayConfig.DEFAULT_INDEXER_RELAYS, quiet = true) {
            shown = inProfile(me).equals(address.trim(), ignoreCase = true)
            // Another address, for example from another wallet, stays.
            if (!shown) null
            else ProfileContent.edited(eventRepo.getSignedProfile(me), eventRepo.getProfileToShow(me), mapOf("lud16" to null))
        }
        return if (saved == OwnLists.Result.DONE || (saved == OwnLists.Result.STOPPED && !shown)) Result.Done else Result.StillInProfile
    }

    private fun inProfile(me: String): String {
        val signed = eventRepo.getSignedProfile(me) ?: return eventRepo.getProfileToShow(me)?.lud16.orEmpty().trim()
        val fields = runCatching { Json.parseToJsonElement(signed.content).jsonObject }.getOrNull().orEmpty()
        return (fields["lud16"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
    }
}
