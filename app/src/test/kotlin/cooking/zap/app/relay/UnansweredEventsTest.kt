package cooking.zap.app.relay

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is sent again when a relay never answered (issue #503). */
class UnansweredEventsTest {
    private var now = 1_000_000L
    private val list = UnansweredEvents { now }
    private val ann = "a".repeat(64)
    private val bob = "b".repeat(64)

    private fun event(kind: Int, text: String, at: Long = 100, by: String = ann, vararg tags: List<String>) =
        NostrEvent.createUnsigned(by, kind, text, tags.toList(), at).withSignature("0".repeat(128))
    private fun message(event: NostrEvent) = ClientMessage.event(event)
    private fun sent(event: NostrEvent) = message(event).also(list::sent)
    private fun drop(event: NostrEvent) = list.dropReplacedBy(SentEvent.of(message(event))!!)

    @Test fun `in the old order, until the relay says yes or no`() {
        val (one, two, three) = listOf("one", "two", "three").map { event(1, it) }
        val messages = listOf(one, two, three).map(::sent)
        assertEquals(messages, list.again())
        list.answered(one.id, accepted = true, wantsLogin = false)
        list.answered(three.id, accepted = false, wantsLogin = false)
        assertEquals(listOf(messages[1]), list.again())
    }

    @Test fun `no more than three sends`() {
        val soup = sent(event(1, "soup"))
        assertEquals(listOf(soup), list.again())
        assertTrue(list.any())
        assertEquals(listOf(soup), list.again())
        assertFalse(list.any())
        assertEquals(emptyList<String>(), list.again())
    }

    @Test fun `no longer than two minutes`() {
        val soup = sent(event(1, "soup"))
        now += 2 * 60_000
        assertEquals(listOf(soup), list.again())
        now += 1
        assertFalse(list.any())
        assertEquals(emptyList<String>(), list.again())
    }

    @Test fun `nor when the clock was set back`() {
        sent(event(1, "soup"))
        now -= 1
        assertFalse(list.any())
    }

    @Test fun `the newest fifty`() {
        val messages = (1..51).map { sent(event(1, "soup $it")) }
        assertEquals(messages.drop(1), list.again())
    }

    @Test fun `one that waits counts, and isn't sent twice`() {
        val soup = message(event(1, "soup"))
        list.waits(soup)
        assertTrue(list.any())
        assertEquals("the queue sends it", emptyList<String>(), list.again())
        now += 60_000
        list.sent(soup)
        now += 90_000
        assertEquals("two minutes from when it was sent", listOf(soup), list.again())
    }

    @Test fun `what relays don't keep isn't sent again, nor anything but events`() {
        sent(event(20_000, "typing"))
        sent(event(29_999, "typing"))
        list.sent("""["REQ","soups",{"kinds":[1]}]""")
        assertFalse(list.any())
    }

    @Test fun `a newer version takes the place of the older one`() {
        for (kind in listOf(0, 3, 10_002)) {
            val old = sent(event(kind, "old"))
            assertEquals(emptyList<String>(), drop(event(kind, "older", at = 99)))
            assertEquals(emptyList<String>(), drop(event(kind, "another's", at = 101, by = bob)))
            assertEquals(listOf(old), drop(event(kind, "new", at = 101)))
        }
        val soup = sent(event(30_023, "soup", tags = arrayOf(listOf("d", "soup"))))
        assertEquals(emptyList<String>(), drop(event(30_023, "stew", at = 101, tags = arrayOf(listOf("d", "stew")))))
        assertEquals(listOf(soup), drop(event(30_023, "soup 2", tags = arrayOf(listOf("d", "soup")))))
        assertFalse(list.any())
    }

    @Test fun `the same event or another post doesn't`() {
        val post = event(1, "soup")
        sent(post)
        assertEquals(emptyList<String>(), drop(post))
        assertEquals(emptyList<String>(), drop(event(1, "stew", at = 101)))
    }

    @Test fun `a deleted one isn't sent again, the deletion is`() {
        val post = event(1, "soup")
        val recipe = event(30_023, "soup", tags = arrayOf(listOf("d", "soup")))
        val later = event(30_023, "stew", at = 200, tags = arrayOf(listOf("d", "stew")))
        val chat = event(9, "hello", tags = arrayOf(listOf("h", "room")))
        listOf(post, recipe, later, chat).forEach(::sent)
        val deletion = event(5, "", 150, ann, listOf("e", post.id), listOf("a", "30023:$ann:soup"), listOf("a", "30023:$ann:stew"))
        drop(deletion)
        drop(event(9005, "", 150, ann, listOf("h", "room"), listOf("e", chat.id)))
        assertEquals(listOf(message(later), sent(deletion)), list.again())
    }

    @Test fun `refused before the new login, it's sent after it`() {
        val soup = event(1, "soup")
        val text = sent(soup)
        list.again()
        list.answered(soup.id, accepted = false, wantsLogin = true)
        assertTrue(list.waitsForLogin(soup.id))
        assertEquals(listOf(text), list.afterLogin())
        assertEquals(emptyList<String>(), list.afterLogin())
    }

    @Test fun `a first send that's refused for a login is the sender's business, as before`() {
        val soup = event(1, "soup")
        sent(soup)
        list.answered(soup.id, accepted = false, wantsLogin = true)
        assertFalse(list.any())
    }

    @Test fun `withdrawn ones are forgotten, given ones only when asked`() {
        val waiting = message(event(1, "waiting")).also(list::waits)
        val given = sent(event(1, "given"))
        list.forget(waiting, onlyWaiting = true)
        list.forget(given, onlyWaiting = true)
        assertEquals(listOf(given), list.again())
        list.forget(given, onlyWaiting = false)
        assertFalse(list.any())
    }
}
