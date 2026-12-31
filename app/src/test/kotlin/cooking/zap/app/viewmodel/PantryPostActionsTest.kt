package cooking.zap.app.viewmodel

import android.content.ContextWrapper
import android.content.SharedPreferences
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.relayListsFor
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.PantryPosts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A post that is only in the Pantry stays there. The relay pool and what sends are the app's own;
 * every account, post and relay is made up, and connections go to a server in this test.
 */
class PantryPostActionsTest {
    private val pantry = "pantry.zap.cooking"
    private val publicHost = "public.example.com"
    private val author = Keys.generate()
    private val me = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 1000
    private val relays = FakeRelays()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun down() {
        scope.cancel()
        relays.close()
    }

    private fun post(words: String) = NostrEvent.create(author.privkey, author.pubkey, 1, words, emptyList(), now)

    private fun repostOf(event: NostrEvent) = NostrEvent.create(
        author.privkey, author.pubkey, 6, event.toJson(), listOf(listOf("e", event.id), listOf("p", event.pubkey)), now + 1,
    )

    // ---- where a post came from -------------------------------------------------

    @Test fun `only a post that came from the Pantry and nowhere else is held`() {
        val posts = PantryPosts()
        val unknown = post("no relay known")
        val inPantry = post("only in the Pantry")
        val pantryFirst = post("Pantry, then public")
        val publicFirst = post("public, then Pantry")
        posts.arrived(inPantry, "wss://$pantry")
        posts.arrived(inPantry, "WSS://Pantry.Zap.Cooking/")
        posts.arrived(pantryFirst, "wss://$pantry")
        assertTrue(posts.holds(pantryFirst.id))
        posts.arrived(pantryFirst, "wss://nos.lol")
        posts.arrived(publicFirst, "wss://nos.lol")
        posts.arrived(publicFirst, "wss://$pantry")

        assertTrue(posts.holds(inPantry.id))
        assertFalse(posts.holds(unknown.id))
        assertFalse(posts.holds(pantryFirst.id))
        assertFalse(posts.holds(publicFirst.id))
    }

    @Test fun `a relay with a similar name isn't the Pantry`() {
        for (url in listOf("wss://pantry.zap.cooking.example.com", "wss://my-pantry.zap.cooking", "wss://example.com/pantry.zap.cooking")) {
            val posts = PantryPosts()
            val event = post(url)
            posts.arrived(event, url)
            assertFalse(url, posts.holds(event.id))
        }
    }

    @Test fun `our feed relay doesn't make a Pantry post public`() {
        val posts = PantryPosts()
        val event = post("in the Pantry and in the feed relay")
        posts.arrived(event, "wss://$pantry")
        posts.arrived(event, "wss://feed.zap.cooking")
        assertTrue(posts.holds(event.id))
    }

    @Test fun `a post inside a repost has been where the repost was`() {
        val posts = PantryPosts()
        val event = post("reposted in the Pantry")
        val repost = repostOf(event)
        posts.arrived(repost, "wss://$pantry")
        assertTrue(posts.holds(event.id))
        // The same repost on a public relay carries the whole text there.
        posts.arrived(repost, "wss://nos.lol")
        assertFalse(posts.holds(event.id))
    }

    @Test fun `only a copy with the words its id stands for says where a post came from`() {
        val event = post("made-up Pantry words")
        val changed = event.copy(content = "other words")
        val copies = mapOf("the copy itself" to changed, "inside a public repost" to repostOf(changed))
        for ((what, copy) in copies) for (changedFirst in listOf(true, false)) {
            val posts = PantryPosts()
            var told = 0
            posts.onPublic = { told++ }
            val arrivals = listOf(event to "wss://$pantry", copy to "wss://nos.lol")
            for ((arriving, url) in if (changedFirst) arrivals.reversed() else arrivals) posts.arrived(arriving, url)
            assertTrue("$what, first: $changedFirst", posts.holds(event.id))
            assertEquals(0, told)

            posts.arrived(event, "wss://nos.lol")
            assertFalse("the genuine one counts after it", posts.holds(event.id))
            assertEquals(1, told)
        }
    }

    // ---- the app ------------------------------------------------------------------

    private inner class Phone {
        private val files = HashMap<String, SharedPreferences>()
        private val app = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
            override fun getApplicationContext(): android.content.Context = this
        }
        val events = EventRepository().also { it.currentUserPubkey = me.pubkey.toHex() }
        val refused = MutableSharedFlow<Unit>(replay = 8)
        private val signer = LocalSigner(me.privkey, me.pubkey)
        val actions: SocialActionManager = withoutConstructor(
            SocialActionManager::class.java,
            "relayPool" to relays.pool, "outboxRouter" to OutboxRouter(relays.pool, relayListsFor()), "eventRepo" to events,
            "interfacePrefs" to InterfacePreferences(app), "scope" to scope, "getSigner" to { signer },
            "_broadcastResult" to MutableSharedFlow<Int>(extraBufferCapacity = 8),
            "_stayedInPantry" to refused, "stayedInPantry" to refused,
        )

        init {
            relays.pool.onCopy = events.pantryPosts::arrived
            relays.pool.updateRelays(listOf("wss://$publicHost", "wss://$pantry").map { RelayConfig(it, read = true, write = true) })
        }

        /** Read [host], as a feed does, until [event] is known to have come from it. */
        suspend fun read(host: String, event: NostrEvent, known: () -> Boolean) {
            relays.events += host to event
            relays.pool.askRelay("wss://$host", "feed-$host", listOf(Filter(kinds = listOf(1))))
            waitFor("the post arrives from $host", known)
        }
    }

    private suspend fun waitFor(what: String, check: () -> Boolean) = try {
        withTimeout(10_000) { while (!check()) delay(20) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("never happened: $what", e)
    }

    private fun sent(kind: Int, event: NostrEvent) = relays.published.any { (_, e) -> e.kind == kind && event.id in e.toJson() }

    @Test fun `a repost of a Pantry post is refused, and a public one goes out`() = refuses(6) { sendRepost(it) }

    @Test fun `a broadcast of a Pantry post is refused, and a public one goes out`() = refuses(1) { broadcastEvent(it) }

    private fun refuses(kind: Int, send: SocialActionManager.(NostrEvent) -> Unit) = runBlocking {
        val phone = Phone()
        val held = post("made-up Pantry words")
        phone.read(pantry, held) { phone.events.staysInPantry(held) }
        waitFor("the public relay connects") { publicHost in relays.connections }

        phone.actions.send(held)
        assertEquals("the member is told", 1, phone.refused.replayCache.size)

        val shared = post("made-up public words")
        phone.actions.send(shared)
        waitFor("the public post goes out") { sent(kind, shared) }
        assertFalse("the Pantry post went out", relays.published.any { (_, e) -> held.id in e.toJson() || held.content in e.toJson() })
        assertEquals(1, phone.refused.replayCache.size)
    }

    /** The pool passes a post on once, so the second relay is only heard of as a repeat. */
    @Test fun `a Pantry post that also comes from a public relay goes out again`() = runBlocking {
        val phone = Phone()
        val event = post("Pantry first, then public")
        phone.read(pantry, event) { phone.events.staysInPantry(event) }
        phone.read(publicHost, event) { !phone.events.staysInPantry(event) }
        waitFor("the public relay connects") { publicHost in relays.connections }

        phone.actions.sendRepost(event)
        phone.actions.broadcastEvent(event)
        waitFor("the repost goes out") { sent(6, event) }
        waitFor("the broadcast goes out") { sent(1, event) }
        assertEquals(0, phone.refused.replayCache.size)
    }

    // ---- the menus ------------------------------------------------------------------

    /** The menus are looked at on the emulator. Pinned here: what decides whether they offer it. */
    @Test fun `the menus ask before they offer Repost or Broadcast`() {
        val main = File("src/main/kotlin/cooking/zap/app")
        val bar = File(main, "ui/component/ActionBar.kt").readText()
        assertTrue("    mayRepost: () -> Boolean,\n" in bar)
        assertTrue("val offerRepost = remember { mayRepost() }" in bar)
        assertTrue("onRepost = if (offerRepost) {" in bar)
        assertTrue("if (onRepost != null) TextButton(onClick = onRepost)" in bar)
        // Every screen with the bar answers from the post it shows.
        val answers = main.walk().filter { it.extension == "kt" }.sumOf { file ->
            Regex("""mayRepost = \{ .*staysInPantry\(\w+\).* \}""").findAll(file.readText()).count()
        }
        val bars = main.walk().filter { it.extension == "kt" }.sumOf { file ->
            Regex("""(?<!fun )\bActionBar\(\n""").findAll(file.readText()).count()
        }
        assertEquals(6, bars)
        assertEquals(bars, answers)
        val card = File(main, "ui/component/PostCard.kt").readText()
        assertTrue("onBroadcast?.takeIf { !staysPrivate && eventRepo?.staysInPantry(event) != true }" in card)
        assertTrue("relayPool.onCopy = it.pantryPosts::arrived" in File(main, "viewmodel/FeedViewModel.kt").readText())
    }
}
