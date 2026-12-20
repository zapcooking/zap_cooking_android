package cooking.zap.app.auth

import cooking.zap.app.nostr.hexToByteArray
import cooking.zap.app.nostr.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** New PINs are 6 to 8 digits. PINs already in use, 4 to 8, must keep opening their backups. */
class BackupPinRulesTest {

    // The website's google-backup-parity-fixture.json, made with a 4-digit PIN.
    private val sub = "107654321098765432109"
    private val nsec = "7f".repeat(32)
    private val fourDigitPayload =
        "AqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqRR7d6JiqB7AkC1q4WJkT4eWL/zrZX4qM3T+xg64cdE6/jsBjEQRlslkz" +
            "RHncHGA+cH3CblFn5D121oqFw/j2obVDYQxlh5Hc3qvs8Rq+b3TEtd/I7PVi0iI3+UhXHPZTtZc="

    @Test
    fun `a backup made with a 4-digit PIN still opens`() {
        val key = BackupCrypto.deriveBackupKey(sub, "4729")
        assertEquals("21b5a950135e3d00741c1fe140aae88bd3eac263fa21b80bc4e474a6592c9c41", key.toHex())
        assertEquals(nsec, BackupCrypto.decryptNsec(fourDigitPayload, key).toHex())
    }

    @Test
    fun `backups open with every PIN length in use`() {
        for (pin in listOf("1234", "12345", "123456", "1234567", "12345678")) {
            assertTrue(pin, BackupCrypto.isValidPin(pin))
            val payload = BackupCrypto.encryptNsec(nsec.hexToByteArray(), BackupCrypto.deriveBackupKey(sub, pin))
            assertArrayEquals(
                nsec.hexToByteArray(),
                BackupCrypto.decryptNsec(payload, BackupCrypto.deriveBackupKey(sub, pin))
            )
        }
    }

    @Test
    fun `a new PIN is 6 to 8 digits`() {
        for (pin in listOf("123456", "1234567", "12345678")) assertTrue(pin, BackupCrypto.isValidNewPin(pin))
        for (pin in listOf("", "1234", "12345", "123456789", "12345a", "123 56")) assertFalse(pin, BackupCrypto.isValidNewPin(pin))
    }
}
