package cooking.zap.app.repo

import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Sign-up's profile step for an account that may already have been used: one whose sign-up was
 * interrupted, or that wasn't made here. What it has stays, and the step only adds to it.
 */
class ExistingProfile(
    private val ownLists: OwnLists,
    private val eventRepo: EventRepository,
    private val keyRepo: KeyRepository,
    private val signer: NostrSigner,
) {
    private val me = signer.pubkeyHex

    /**
     * Find out what the account has. Gives it [relayTags] as its relay list if it surely has none.
     * @return why that wasn't possible, for the member. Nothing may be published then.
     */
    suspend fun load(relayTags: List<List<String>>): String? {
        ownLists.askAgain(me)
        val list = ownLists.edit(signer, 10002, alsoTo = RelayConfig.DEFAULT_INDEXER_RELAYS, quiet = true, byMember = false) {
            // Saved isn't enough: sign-up saves its relays well before it publishes them.
            if (keyRepo.relayListDate(10002).isFromEvent) null else OwnLists.Draft(relayTags)
        }
        OwnLists.messageFor(10002, list)?.let { return it }
        return if (ownLists.learn(me, 0, quiet = true)) null else OwnLists.messageFor(0, OwnLists.Result.NOT_LOADED)
    }

    /** People can already pay this profile. Only known after [load]. */
    fun hasLightningAddress(): Boolean {
        val signed = eventRepo.getSignedProfile(me)
            ?: return !eventRepo.getProfileToShow(me)?.lud16.isNullOrBlank()
        val fields = runCatching { Json.parseToJsonElement(signed.content).jsonObject }.getOrNull().orEmpty()
        // lud06 is the older form. A new lud16 would replace it.
        return listOf("lud16", "lud06").any { !(fields[it] as? JsonPrimitive)?.contentOrNull.isNullOrBlank() }
    }

    /** Add the [fields] that were filled in. Returns why that wasn't possible, for the member. */
    suspend fun add(fields: Map<String, String?>): String? {
        val new = fields.filterValues { !it.isNullOrBlank() }
        if (new.isEmpty()) return null
        val saved = ownLists.edit(signer, 0, alsoTo = RelayConfig.DEFAULT_INDEXER_RELAYS, quiet = true) {
            ProfileContent.edited(eventRepo.getSignedProfile(me), eventRepo.getProfileToShow(me), new)
        }
        return OwnLists.messageFor(0, saved)
    }
}
