package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class EventRouterBitesTest {
    /** Nothing behind this router exists, so using any of it fails. */
    private val router = Class.forName("sun.misc.Unsafe").let { type ->
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, EventRouter::class.java) as EventRouter
    }

    @Test fun `a clip read for Bites never reaches the app's other feeds`() = runBlocking {
        val clip = NostrEvent("0c".repeat(32), "a1".repeat(32), 1, 22, emptyList(), "", "")
        router.processRelayEvent(clip, "wss://a.example", "bites-0")
        router.processRelayEvent(clip, "wss://a.example", "bites-1-2")
        val elsewhere = runCatching { router.processRelayEvent(clip, "wss://a.example", "feed") }
        assertTrue("the same clip in the main feed is used", elsewhere.exceptionOrNull() is NullPointerException)
    }
}
