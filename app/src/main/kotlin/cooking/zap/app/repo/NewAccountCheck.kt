package cooking.zap.app.repo

import cooking.zap.app.nostr.Filter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool

/** Whether sign-up may give an account its first profile, relay list and lightning address. */
enum class NewAccount {
    /** This phone made it, and it has none of them. */
    YES,

    /** It has them, or was made somewhere else. */
    NO,

    /** The relays didn't say enough to tell. Nothing may be published. */
    UNKNOWN
}

/**
 * Sign-up's profile step publishes over whatever an account already has, so it must only do
 * that for an account that has nothing. A key made moments ago can't have been used. One made
 * earlier can: the app may have closed after publishing, or the cook may have taken the key to
 * another app. So the relays are asked first.
 */
class NewAccountCheck(
    private val relayPool: RelayPool,
    timeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
) {
    private val reader = OwnRecordReader(relayPool, timeouts)

    init {
        // The pool passes each event on once. Without this, an account that isn't new would open
        // without the profile, relay list and follows read here, and its next follow would
        // replace the whole follow list.
        relayPool.registerDedupBypass(SUBSCRIPTION)
    }

    /** @param savedRelays the account's relays on this phone, which may hold what others don't. */
    suspend fun check(origin: AccountOrigin, pubkey: String, savedRelays: List<String> = emptyList()): NewAccount =
        when (origin) {
            AccountOrigin.MADE_JUST_NOW -> NewAccount.YES
            AccountOrigin.NOT_FROM_SIGN_UP -> NewAccount.NO
            AccountOrigin.MADE_EARLIER -> {
                val counted = (RelayConfig.DEFAULTS.map { it.url } + RelayConfig.DEFAULT_INDEXER_RELAYS).distinct()
                val also = savedRelays + ALSO_KEEPS_PROFILES
                // The pool leaves a relay it couldn't reach alone for minutes. The cook tapped
                // Continue, perhaps with the connection back, so each one gets another try.
                (counted + also).forEach(relayPool::clearCooldown)
                val found = reader.read(
                    SUBSCRIPTION, pubkey,
                    Filter(kinds = PUBLISHED_AT_SIGN_UP, authors = listOf(pubkey)),
                    counted = counted,
                    also = also,
                )
                when {
                    found.events.isNotEmpty() -> NewAccount.NO
                    found.complete -> NewAccount.YES
                    else -> NewAccount.UNKNOWN
                }
            }
        }

    private companion object {
        const val SUBSCRIPTION = "sign-up-check-"

        /** Profile, follows and relay list. */
        val PUBLISHED_AT_SIGN_UP = listOf(0, 3, 10002)

        /** Many apps publish profiles and relay lists here. */
        const val ALSO_KEEPS_PROFILES = "wss://purplepag.es"
    }
}
