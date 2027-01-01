package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.EventRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Every event reaches the app's router as well as the recipe screen that asked for it. */
class RecipeCommentLikesTest {
    private val events = EventRepository()

    /** The parts of the router this path uses. */
    private val router: EventRouter = run {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, EventRouter::class.java) as EventRouter
    }.apply {
        set("eventRepo", events)
        set("getFeedSubId", { "feed" })
        set("getRelayFeedSubId", { "relay-feed" })
    }

    private fun EventRouter.set(name: String, value: Any) =
        EventRouter::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)

    @Test fun `a like on a comment is counted when the router gets it first`() {
        val comment = "1".repeat(64)
        val like = NostrEvent.createUnsigned("b".repeat(64), 7, "+", listOf(listOf("e", comment)), 100)
        runBlocking { router.processRelayEvent(like, "wss://relay.example.com", "recipe-comments-about-3-1") }
        events.addEvent(like)
        assertEquals(1, events.getReactionCount(comment))
    }
}
