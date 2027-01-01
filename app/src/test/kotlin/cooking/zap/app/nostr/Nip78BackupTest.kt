package cooking.zap.app.nostr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wallet backups are only read from the account's own events. Accounts and wallets are made up. */
class Nip78BackupTest {
    private val me = signer()
    private val other = signer()
    private val words = List(11) { "abandon" }.joinToString(" ") + " about"
    private val otherWords = List(11) { "zoo" }.joinToString(" ") + " wrong"
    private val uri = "nostr+walletconnect://mine"
    private val sparkTag = Nip78.buildBackupDTag(Nip78.computeWalletId(words))

    private fun signer() = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }

    /** Encrypted to me by [by], who also signs it. */
    private fun backup(by: NostrSigner, dTag: String, text: String, at: Long) = runBlocking {
        by.signEvent(Nip78.KIND, by.nip44Encrypt(text, me.pubkeyHex), listOf(listOf("d", dTag)), at)
    }

    private fun spark(events: List<NostrEvent>) = runBlocking {
        Nip78.newestWalletBackups(events, me.pubkeyHex).mapNotNull { Nip78.decryptBackup(me, it) }
    }

    private fun nwc(events: List<NostrEvent>) = runBlocking {
        Nip78.newestNwcBackup(events, me.pubkeyHex)?.let { Nip78.decryptNwcBackup(me, it) }
    }

    private val mySpark = backup(me, sparkTag, words, at = 100)
    private val otherSpark = backup(other, sparkTag, otherWords, at = 200)
    private val myNwc = backup(me, Nip78.NWC_D_TAG, uri, at = 100)
    private val otherNwc = backup(other, Nip78.NWC_D_TAG, "nostr+walletconnect://other", at = 200)

    @Test
    fun spark_theAccountsOwnBackupIsUsed() {
        assertEquals(listOf(words), spark(listOf(otherSpark, mySpark)))
        assertEquals(listOf(words), spark(listOf(mySpark, otherSpark)))
    }

    @Test
    fun spark_onlyAnotherAccountsBackup_isNotFound() {
        assertEquals(emptyList<NostrEvent>(), Nip78.newestWalletBackups(listOf(otherSpark), me.pubkeyHex))
        // As the status check and the end of the search ask it.
        assertFalse(Nip78.isWalletBackup(otherSpark, me.pubkeyHex))
        assertTrue(Nip78.isWalletBackup(mySpark, me.pubkeyHex))
    }

    @Test
    fun spark_isDecryptedWithTheAccountsOwnKey() = runBlocking {
        assertEquals(words, Nip78.decryptBackup(me, mySpark))
        assertNull(Nip78.decryptBackup(me, otherSpark))
    }

    @Test
    fun spark_theNewestOfEachWallet_newestFirst() {
        val older = backup(me, sparkTag, words, at = 50)
        val second = backup(me, "spark-wallet-backup:second", otherWords, at = 150)
        assertEquals(listOf(second, mySpark), Nip78.newestWalletBackups(listOf(older, mySpark, second), me.pubkeyHex))
    }

    @Test
    fun nwc_theAccountsOwnBackupIsUsed() {
        assertEquals(uri, nwc(listOf(otherNwc, myNwc)))
        assertEquals(uri, nwc(listOf(myNwc, otherNwc)))
    }

    @Test
    fun nwc_onlyAnotherAccountsBackup_isNotFound() {
        assertNull(Nip78.newestNwcBackup(listOf(otherNwc), me.pubkeyHex))
    }

    @Test
    fun nwc_isDecryptedWithTheAccountsOwnKey() = runBlocking {
        assertEquals(uri, Nip78.decryptNwcBackup(me, myNwc))
        assertNull(Nip78.decryptNwcBackup(me, otherNwc))
    }
}
