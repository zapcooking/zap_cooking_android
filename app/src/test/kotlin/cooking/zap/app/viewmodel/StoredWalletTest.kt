package cooking.zap.app.viewmodel

import cooking.zap.app.repo.StoredPhrase
import cooking.zap.app.repo.WalletMode
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the Wallet tab shows for a Spark wallet stored on the phone that isn't connected. */
class StoredWalletTest {
    private val states = listOf(
        WalletState.NotConnected, WalletState.Connecting, WalletState.Error("offline"), WalletState.Connected(0)
    )

    private fun spark(phrase: StoredPhrase, state: WalletState) = storedWallet(WalletMode.SPARK, phrase, state)

    @Test
    fun `a stored wallet never looks like no wallet`() {
        assertEquals(StoredWallet.CONNECTING, spark(StoredPhrase.READABLE, WalletState.Connecting))
        assertEquals(StoredWallet.CANT_CONNECT, spark(StoredPhrase.READABLE, WalletState.Error("offline")))
        // Back from the setup choices, which stop the old attempt.
        assertEquals(StoredWallet.CANT_CONNECT, spark(StoredPhrase.READABLE, WalletState.NotConnected))
    }

    @Test
    fun `a wallet that connects is shown itself`() {
        for (phrase in StoredPhrase.values()) assertEquals(StoredWallet.NONE, spark(phrase, WalletState.Connected(0)))
    }

    @Test
    fun `a phrase that can't be read never offers to connect`() {
        for (state in states.dropLast(1)) {
            assertEquals(StoredWallet.CANT_OPEN, spark(StoredPhrase.UNREADABLE, state))
        }
    }

    @Test
    fun `with no phrase, or another wallet in use, the setup choices stay`() {
        for (state in states) {
            assertEquals(StoredWallet.NONE, spark(StoredPhrase.NONE, state))
            for (mode in listOf(WalletMode.NWC, WalletMode.NONE)) for (phrase in StoredPhrase.values()) {
                assertEquals(StoredWallet.NONE, storedWallet(mode, phrase, state))
            }
        }
    }
}
