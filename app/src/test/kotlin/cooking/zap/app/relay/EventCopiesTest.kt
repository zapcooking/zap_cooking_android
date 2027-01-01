package cooking.zap.app.relay

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.EventCopies.Copy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class EventCopiesTest {
    private val cook = Keys.generate()
    private val copies = EventCopies()
    private val post = event(1)
    private val profile = event(0)

    private fun event(kind: Int) = NostrEvent.create(cook.privkey, cook.pubkey, kind, "soup", emptyList(), 100)
    private fun NostrEvent.badlySigned() = copy(sig = "0".repeat(128))
    private fun take(event: NostrEvent, again: Boolean = false, relay: String = "a") = copies.take(event, relay, again)

    @Test fun `the feed gets a post once`() {
        assertEquals(Copy.UNCHECKED, take(post))
        assertEquals(Copy.REPEAT, take(post, relay = "b"))
        copies.checked(post)
        assertEquals(Copy.REPEAT, take(post))
        assertEquals("a screen that opens again", Copy.CHECKED, take(post, again = true))
    }

    /** Someone's posts were read on their profile, and the feed asks for them afterwards. */
    @Test fun `what only a thread or profile read still reaches the feed, once`() {
        assertEquals(Copy.UNCHECKED, take(post, again = true))
        copies.checked(post)
        assertEquals(Copy.CHECKED, take(post, again = true))
        assertEquals(Copy.CHECKED, take(post))
        assertEquals(Copy.REPEAT, take(post))
        assertEquals(Copy.CHECKED, take(profile, again = true))
        assertEquals(Copy.CHECKED, take(profile))
        assertEquals(Copy.REPEAT, take(profile))
    }

    @Test fun `also when its signature is still being checked`() {
        assertEquals(Copy.UNCHECKED, take(post, again = true))
        assertEquals(Copy.UNCHECKED, take(post))
        copies.checked(post)
        assertEquals(Copy.REPEAT, take(post))
    }

    @Test fun `a badly signed copy never takes the place of the genuine one`() {
        for (again in listOf(false, true)) {
            copies.clear()
            take(post.badlySigned(), again)
            assertEquals(Copy.CHECKED, take(post))
            assertEquals(Copy.REPEAT, take(post))
            copies.clear()
            assertEquals(Copy.BAD, take(profile.badlySigned(), again))
            assertEquals(Copy.CHECKED, take(profile))
            take(profile, again = true)
            assertEquals("known to be genuine, so not checked again for the feed", Copy.REPEAT, take(profile.badlySigned()))
        }
    }

    @Test fun `a changed post is never passed on, whoever asks and whatever came before`() {
        for (known in listOf(false, true)) for (again in listOf(false, true)) {
            copies.clear()
            if (known) { take(post, again = true); copies.checked(post) }
            assertFalse(take(post.copy(content = "stew"), again).passOn)
        }
    }
}
