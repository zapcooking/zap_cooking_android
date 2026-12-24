package cooking.zap.app.bites

import cooking.zap.app.fresh.FreshReaderRules
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrUriData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BitesListTest {
    private val ana = "a1".repeat(32)
    private val id = "0c".repeat(32)

    private fun clip(kind: Int = 34236, vararg tags: List<String>, caption: String = "") =
        NostrEvent(id, ana, 1, kind, tags.toList(), caption, "")

    private fun link(event: NostrEvent, vararg relays: String): NostrUriData? {
        val url = BitesList.shareUrl(Bite("", event, relays.toList()))
        assertTrue(url, url.startsWith("https://zap.cooking/n"))
        return Nip19.decodeNostrUri("nostr:" + url.removePrefix("https://zap.cooking/"))
    }

    @Test fun `a link names the clip and up to three relays`() {
        val relays = arrayOf("ws://plain.example", "wss://a.example", "wss://b.example", "wss://c.example", "wss://d.example")
        val hints = relays.slice(1..3)
        assertEquals(NostrUriData.AddressRef("soup", hints, ana, 34236), link(clip(34236, listOf("d", "soup")), *relays))
        // Relays only replace by `d` for 34236.
        assertEquals(NostrUriData.NoteRef(id, hints, ana), link(clip(22, listOf("d", "soup")), *relays))
        assertEquals("a clip without a name", NostrUriData.NoteRef(id, emptyList(), ana), link(clip()))
    }

    @Test fun `every kind of mute hides a clip`() {
        val clip = clip(34236, listOf("title", "Beetroot soup"), listOf("t", "FoodStr"), caption = "with dill")
        fun muted(rules: FreshReaderRules) = BitesList.isMuted(clip, rules)
        assertFalse(muted(FreshReaderRules()))
        assertTrue(muted(FreshReaderRules(isUserBlocked = { it == ana })))
        assertTrue(muted(FreshReaderRules(isThreadMuted = { it == id })))
        assertTrue(muted(FreshReaderRules(mutedHashtags = setOf("foodstr"))))
        assertTrue("in the title", muted(FreshReaderRules(containsMutedWord = { "Beetroot" in it })))
        assertTrue("in the caption", muted(FreshReaderRules(containsMutedWord = { "dill" in it })))
        assertFalse(muted(FreshReaderRules({ false }, { "onion" in it }, { false }, setOf("bbq"))))
    }

    @Test fun `when the clip on screen leaves, the one that takes its place shows`() {
        fun place(before: String, now: String, from: Int) =
            BitesList.pageAfter(before.map { "$it" }, now.map { "$it" }, from)
        assertEquals("the next clip", 1, place("abc", "ac", 1))
        assertEquals("one before it left too", 0, place("abcd", "cd", 1))
        assertEquals("new ones came in front", 3, place("abc", "xyac", 1))
        assertEquals("the last clip left: the message", 2, place("abc", "ab", 2))
        assertEquals("from the message to the first new clip", 2, place("ab", "abcd", 2))
        assertEquals("and not to one already seen", 3, place("ab", "xabc", 2))
        assertEquals("the first clips arrive", 0, place("", "abc", 0))
        assertEquals("all left", 0, place("abc", "", 1))
    }
}
