package cooking.zap.app.db

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What may be in the phone's database. The database itself is tested on an emulator. All events are made up. */
class SoundEventTest {
    private val author = Keys.generate()
    private fun by(author: Keys.Keypair, kind: Int) = NostrEvent.create(author.privkey, author.pubkey, kind, "made-up food post")
    private val savedKinds = listOf(0, 1, 6, 7, 9735, 20, 21, 22, 1068, 6969, 30004, 30023, 1111)

    @Test fun `what its author signed is sound, and a changed copy isn't`() {
        for (kind in savedKinds) {
            val event = by(author, kind)
            assertTrue("kind $kind", isSound(event))
            assertFalse("kind $kind", isSound(event.copy(content = "other words")))
            assertFalse("kind $kind", isSound(event.copy(sig = "0".repeat(128))))
            assertFalse("kind $kind", isSound(event.copy(sig = "0")))
            assertFalse("kind $kind", isSound(event.copy(sig = by(Keys.generate(), kind).sig)))
        }
    }

    @Test fun `a private reply or reaction is kept, and nothing else without a signature`() {
        for (kind in savedKinds) assertTrue("kind $kind", isSound(by(author, kind).copy(sig = "")) == (kind in setOf(1, 7, 1111)))
    }
}
