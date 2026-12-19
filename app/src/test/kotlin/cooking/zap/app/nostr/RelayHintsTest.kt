package cooking.zap.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayHintsTest {

    @Test
    fun `accepts and normalizes valid public wss relay URLs`() {
        assertEquals("wss://relay.damus.io", RelayHints.sanitize("wss://relay.damus.io"))
        assertEquals("wss://relay.damus.io", RelayHints.sanitize("  WSS://Relay.Damus.IO/  "))
        assertEquals("wss://relay.primal.net/v1", RelayHints.sanitize("wss://relay.primal.net/v1/"))
        assertEquals("wss://nos.lol/path?foo=bar", RelayHints.sanitize("wss://nos.lol/path/?foo=bar"))
        assertTrue(RelayHints.isValidHintUrl("wss://relay.damus.io"))
        assertEquals("wss://relay.damus.io", RelayHints.sanitizeOrNull("wss://relay.damus.io/"))
    }

    @Test
    fun `rejects non-wss schemes, empty, and malformed inputs`() {
        val invalid = listOf(
            null,
            "",
            "   ",
            "ws://relay.damus.io",
            "https://relay.damus.io",
            "http://relay.damus.io",
            "relay.damus.io",
            "wss://relay.damus.io/foo bar",
            "wss://relay.damus.io#frag",
            "wss://user:pass@relay.damus.io",
            "wss://relay.damus.io:443",
            "wss://relay.damus.io:8080",
        )
        for (url in invalid) {
            assertEquals("Expected empty for $url", "", RelayHints.sanitize(url))
            assertNull("Expected null for $url", RelayHints.sanitizeOrNull(url))
            assertFalse("Expected invalid for $url", RelayHints.isValidHintUrl(url))
        }
    }

    @Test
    fun `rejects localhost, local domains, single-label hosts, and IP literals`() {
        val nonPublic = listOf(
            "wss://localhost",
            "wss://relay.localhost",
            "wss://box.local",
            "wss://relay.internal",
            "wss://relay.lan",
            "wss://relay.home.arpa",
            "wss://intranet",
            "wss://127.0.0.1",
            "wss://10.0.0.1",
            "wss://192.168.1.5",
            "wss://[::1]",
        )
        for (url in nonPublic) {
            assertEquals("Expected empty for $url", "", RelayHints.sanitize(url))
        }
    }

    @Test
    fun `rejects private pantry relay and curated feed relay`() {
        assertEquals("", RelayHints.sanitize("wss://pantry.zap.cooking"))
        assertEquals("", RelayHints.sanitize("wss://pantry.zap.cooking/"))
        assertEquals("", RelayHints.sanitize("WSS://PANTRY.ZAP.COOKING/"))
        assertEquals("", RelayHints.sanitize("wss://feed.zap.cooking"))
        assertEquals("", RelayHints.sanitize("wss://feed.zap.cooking/"))
        assertFalse(RelayHints.isValidHintUrl("wss://pantry.zap.cooking"))
        assertFalse(RelayHints.isValidHintUrl("wss://feed.zap.cooking"))
    }
}
