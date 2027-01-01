package cooking.zap.app.relay

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip78
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Delete Relay Backup", through the real relay pool. The relays and the account are made up. */
class WalletBackupDeletionTest {
    private val relays = FakeRelays()
    private val keys = Keys.generate()
    private val signer = LocalSigner(keys.privkey, keys.pubkey)
    private val mnemonic = List(11) { "abandon" }.joinToString(" ") + " about"
    private val backupDTag = Nip78.buildBackupDTag(Nip78.computeWalletId(mnemonic))

    @After
    fun down() = relays.close()

    private fun record(dTag: String?, content: String = "encrypted") = runBlocking {
        signer.signEvent(Nip78.KIND, content, listOfNotNull(dTag?.let { listOf("d", it) }))
    }

    private fun backup() = runBlocking { Nip78.createBackupEvent(signer, mnemonic) }

    /** Everything else the app, or another app, keeps under the same kind. */
    private val others = listOf(
        record("grocery-weekly"),
        record("mealplan-2026-W51"),
        record("zapcooking-nwc-backup"),
        record("zapcooking-kitchen-page", """{"schemaVersion":1,"page":"on"}"""),
        record("some-other-app/spark-wallet-backup"),
        record(null),
    )

    private fun delete(vararg held: NostrEvent): WalletBackupDeletion = runBlocking {
        held.forEach { relays.events += "*" to it }
        relays.pool.updateRelays(listOf("one", "two", "three").map { RelayConfig("wss://$it.example", read = true, write = true) })
        withTimeout(10_000) { while (relays.pool.connectedCount.value < 3) delay(20) }
        val deleted = deleteWalletBackups(relays.pool, signer)
        // The sockets are real, so give anything that was published time to arrive.
        delay(500)
        deleted
    }

    @Test
    fun onlyTheWalletBackup_isReplaced() {
        assertEquals(WalletBackupDeletion(backups = 1, sent = 3), delete(backup(), *others.toTypedArray()))
        assertEquals(setOf("one.example", "two.example", "three.example"), relays.published.map { it.first }.toSet())
        assertEquals(3, relays.published.size)
        for ((_, event) in relays.published) {
            assertEquals(backupDTag, Nip78.extractDTag(event))
            assertEquals(signer.pubkeyHex, event.pubkey)
            assertTrue(Nip78.isDeletedBackup(event))
        }
    }

    @Test
    fun everyWalletsBackup_isReplaced_includingTheOldName() {
        delete(backup(), record("spark-wallet-backup"), record("spark-wallet-backup:another"), *others.toTypedArray())
        assertEquals(
            setOf(backupDTag, "spark-wallet-backup", "spark-wallet-backup:another"),
            relays.published.map { Nip78.extractDTag(it.second) }.toSet(),
        )
    }

    @Test
    fun withNoBackup_nothingIsPublished() {
        assertEquals(WalletBackupDeletion(backups = 0, sent = 0), delete(*others.toTypedArray()))
        assertEquals(emptyList<Any>(), relays.published)
    }

    @Test
    fun aBackupThatIsAlreadyDeleted_isLeftAlone() {
        val gone = runBlocking { Nip78.createDeleteEvent(signer, mnemonic) }
        delete(gone, *others.toTypedArray())
        assertEquals(emptyList<Any>(), relays.published)
    }

    @Test
    fun anotherAccountsBackup_isLeftAlone() {
        relays.ignoresAuthors = true
        val other = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
        val theirs = runBlocking { other.signEvent(Nip78.KIND, "encrypted", listOf(listOf("d", "spark-wallet-backup:theirs"))) }
        assertEquals(WalletBackupDeletion(backups = 0, sent = 0), delete(theirs))
        assertEquals(emptyList<Any>(), relays.published)
    }

    @Test
    fun aBackupWithABrokenSignature_isLeftAlone() {
        val broken = record("spark-wallet-backup:broken").let { it.copy(sig = it.sig.reversed()) }
        assertEquals(WalletBackupDeletion(backups = 0, sent = 0), delete(broken))
        assertEquals(emptyList<Any>(), relays.published)
    }

    @Test
    fun aBrokenCopy_doesntKeepTheRealBackup() {
        val real = backup()
        relays.events += "*" to real.copy(sig = real.sig.reversed())
        assertEquals(WalletBackupDeletion(backups = 1, sent = 3), delete(real))
        assertEquals(setOf(backupDTag), relays.published.map { Nip78.extractDTag(it.second) }.toSet())
    }
}
