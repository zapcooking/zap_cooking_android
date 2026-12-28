package cooking.zap.app.repo

import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayPool

/**
 * The signer of the account that is logged in, for everything that signs with it: the app itself,
 * zaps ([toZaps]) and logins to relays ([pool]). They always change together.
 */
class AccountSigner(private val pool: RelayPool, private val toZaps: (NostrSigner?) -> Unit) {
    @Volatile
    var signer: NostrSigner? = null
        private set

    fun set(new: NostrSigner) {
        signer = new
        toZaps(new)
        logInWithIt()
    }

    fun clear() {
        signer = null
        toZaps(null)
        pool.clearAuthSigner()
    }

    /**
     * [account] was loaded. After "add account" and then Cancel that's the same one again, and nobody
     * sets its signer a second time. Any other signer goes: an account with only a public key has none.
     */
    fun keepFor(account: String?) {
        if (signer?.pubkeyHex == account) logInWithIt() else clear()
    }

    fun logInWithIt() {
        val s = signer ?: return
        pool.setAuthSigner { relayUrl, challenge ->
            s.signEvent(
                kind = 22242,
                content = "",
                tags = listOf(
                    listOf("relay", relayUrl),
                    listOf("challenge", challenge)
                )
            )
        }
    }
}
