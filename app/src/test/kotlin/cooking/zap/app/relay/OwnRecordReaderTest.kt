package cooking.zap.app.relay

import cooking.zap.app.relay.OwnRecordReader.RelayRead
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How many relays must answer. Same cases as web's `ownRecords` rule. */
class OwnRecordReaderTest {
    private fun complete(vararg reads: RelayRead) = OwnRecordReader.isComplete(reads.toList())
    private fun nothing(url: String) = RelayRead(url, done = true)
    private fun silent(url: String) = RelayRead(url)
    private fun found(url: String) = RelayRead(url, done = true, found = true)
    private fun foundThenStopped(url: String) = RelayRead(url, done = false, found = true)

    @Test
    fun nothingFound_needsMoreThanHalf() {
        assertFalse("no relays", complete())
        assertTrue(complete(nothing("wss://a")))
        assertTrue(complete(nothing("wss://a"), nothing("wss://b"), silent("wss://c")))
        assertFalse(complete(nothing("wss://a"), silent("wss://b"), silent("wss://c")))
    }

    @Test
    fun nothingFound_exactlyHalf_needsARelayKnownToStoreThem() {
        assertFalse(complete(nothing("wss://a"), silent("wss://b")))
        assertTrue(complete(nothing("wss://nos.lol/"), silent("wss://b")))
    }

    @Test
    fun relaysThatRefuseTheseRecords_proveNothing() {
        assertFalse(
            complete(nothing("wss://purplepag.es"), nothing("wss://nostr.wine"), silent("wss://a")),
        )
    }

    @Test
    fun found_relaysWithNoneDoNotCount() {
        assertTrue(complete(found("wss://a"), nothing("wss://b"), nothing("wss://c")))
        assertTrue(complete(found("wss://a"), silent("wss://b")))
        assertFalse(complete(found("wss://a"), silent("wss://b"), silent("wss://c")))
        assertFalse(complete(foundThenStopped("wss://a"), nothing("wss://b")))
    }
}
