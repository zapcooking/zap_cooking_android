package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayEvent
import cooking.zap.app.relay.RelayScoreBoard
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.RecipeRepository
import cooking.zap.app.repo.RelayHintStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What a thread, profile or quote read first still arrives where it's needed next. Relay, pool,
 * router and saved events are the app's own; everything on the relay is made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedAfterScreensTest {
    private val ownWork = OwnWork(this)
    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("feed-after-screens").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cook = Keys.generate()
    private val cookHex = cook.pubkey.toHex()
    private val meKeys = Keys.generate()
    private val me = LocalSigner(meKeys.privkey, meKeys.pubkey)
    private val now = System.currentTimeMillis() / 1000 - 1_000
    private val phone by lazy { OwnListsPhone(relays, me, dir = dir).also { ownWork.of("OwnListsPhone", it.scope); it.addFeedParts() } }

    @Before fun up() = Dispatchers.setMain(Dispatchers.Default)

    @After fun down() {
        ownWork.of("scope", scope)
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    /** The parts of the router that posts pass on their way to the feed. */
    private fun OwnListsPhone.addFeedParts() {
        fun set(name: String, value: Any) =
            EventRouter::class.java.getDeclaredField(name).apply { isAccessible = true }.set(router, value)
        set("relayHintStore", RelayHintStore(app))
        set("relayScoreBoard", RelayScoreBoard(app, relayLists, contacts, pubkey))
        set("metadataFetcher", MetadataFetcher(pool, outbox, SubscriptionManager(pool), profiles, events, scope, Dispatchers.Default))
        set("onRelayFeedEventReceived", {})
    }

    private fun event(kind: Int, content: String = "", tags: List<List<String>> = emptyList(), at: Long = now, by: Keys.Keypair = cook) =
        NostrEvent.create(by.privkey, by.pubkey, kind, content, tags, at).also { relays.events += "*" to it }

    /** One relay is asked with this name, and everything it sends is handled. */
    private fun read(name: String, vararg events: NostrEvent, from: String = "relay") = runBlocking {
        val done = scope.async(start = CoroutineStart.UNDISPATCHED) { phone.pool.eoseSignals.first { it == name } }
        val request = ClientMessage.req(name, Filter(ids = events.map { it.id }))
        check(phone.pool.sendToRelayOrEphemeral("wss://$from.example.com", request))
        withTimeout(10_000) { done.await() }
        delay(400) // events are handled apart from this signal
    }

    private fun feed(): List<NostrEvent> = runBlocking { delay(150); phone.events.feed.value }

    @Test fun `a post read on another screen is in the feed once when the feed asks for it`() {
        for (screen in listOf("thread-replies", "userposts", "search-notes", "notif", "quote-1")) {
            val post = event(1, "soup, first read by $screen")
            read(screen, post)
            // The thread's own model saves what it read; the router leaves that to it.
            if (screen == "thread-replies") phone.events.cacheEvent(post)
            assertEquals("$screen saved it", post, phone.events.getEvent(post.id))
            assertTrue("$screen isn't the feed", feed().none { it.id == post.id })
            read("feed", post)
            read("feed", post, from = "another")
            read("loadmore", post)
            assertEquals("after $screen", 1, feed().count { it.id == post.id })
        }
    }

    @Test fun `a post from an older OnlyFood page is in the feed as well`() {
        val post = event(1, "soup")
        phone.pool.registerDedupBypass("relay-loadmore") // as FeedSubscriptionManager does
        read("relay-loadmore", post)
        read("feed", post)
        assertEquals(listOf(post), feed())
    }

    @Test fun `replies, blocked accounts and deleted posts stay out of the feed`() {
        val annoying = Keys.generate()
        val post = event(1, "soup")
        val reply = event(1, "nice", listOf(listOf("e", post.id, "", "root")))
        val blocked = event(1, "stew", by = annoying)
        val deleted = event(1, "burnt")
        val muted = event(1, "liver again")
        read("userposts", reply, blocked, deleted, muted)
        phone.mutes.blockUser(annoying.pubkey.toHex())
        phone.mutes.addMutedWord("liver")
        read("feed", event(5, tags = listOf(listOf("e", deleted.id))))
        read("feed", post, reply, blocked, deleted, muted)
        assertEquals(listOf(post), feed())
    }

    @Test fun `a private reply never gets into the feed, also when a signed copy turns up`() {
        val signed = event(1, "for you only")
        phone.events.markPrivate(signed.id, phone.pubkey)
        phone.events.cacheEvent(signed.copy(sig = ""))
        read("feed", signed)
        assertEquals(emptyList<NostrEvent>(), feed())
        assertTrue(phone.events.getEvent(signed.id)!!.sig.isEmpty())
    }

    @Test fun `a repost adds nothing to the feed for a private reply`() {
        for (cleared in listOf(false, true)) {
            val signed = event(1, "for you only, $cleared")
            phone.events.markPrivate(signed.id, phone.pubkey)
            phone.events.cacheEvent(signed.copy(sig = ""))
            if (cleared) phone.events.trimSeenEvents(maxSize = 0)
            for (at in listOf(now + 5, now + 10)) {
                read("feed", event(6, signed.toJson(), listOf(listOf("e", signed.id)), at = at, by = Keys.generate()))
                assertEquals("marks cleared: $cleared, repost at $at", emptyList<NostrEvent>(), feed())
            }
            assertTrue(phone.events.getEvent(signed.id)!!.sig.isEmpty())
        }
    }

    @Test fun `a repost shows the copy that was read before, not what the reposter wrote`() {
        val post = event(1, "soup")
        read("userposts", post)
        val changed = post.copy(content = "poison")
        read("feed", event(6, changed.toJson(), listOf(listOf("e", post.id)), at = now + 5, by = Keys.generate()))
        assertEquals(listOf(post), feed())
        assertEquals(post, phone.events.getEvent(post.id))
    }

    /** The feed holds a new post, and a profile then reads one from long ago, which [by] reposts. */
    private fun oldPostReposted(by: Keys.Keypair): Pair<NostrEvent, NostrEvent> {
        val recent = event(1, "bread")
        val old = event(1, "soup", at = now - 90 * 86_400)
        read("feed", recent)
        read("userposts", old)
        read("engage", event(6, old.toJson(), listOf(listOf("e", old.id)), at = now + 5, by = by))
        return recent to old
    }

    private fun assertLeftOut(recent: NostrEvent, old: NostrEvent) {
        assertEquals(listOf(recent), feed())
        assertEquals("older pages go on from here", recent.created_at, phone.events.getOldestTimestamp())
        read("loadmore", old)
        assertEquals("the feed can still get the post itself", listOf(recent, old), feed())
    }

    @Test fun `an old post read on a profile stays out of the feed when a stranger reposts it`() {
        phone.events.setAuthorFilter(setOf(cookHex))
        val (recent, old) = oldPostReposted(by = Keys.generate())
        assertLeftOut(recent, old)
    }

    @Test fun `an old post read on a profile stays out of the feed when the member reposts it`() {
        phone.events.setAuthorFilter(setOf(cookHex, me.pubkeyHex))
        val (recent, old) = oldPostReposted(by = meKeys)
        assertLeftOut(recent, old)
    }

    @Test fun `an old post read on a profile is on top when someone they follow reposts it`() {
        val friend = Keys.generate()
        phone.events.setAuthorFilter(setOf(cookHex, friend.pubkey.toHex()))
        val (recent, old) = oldPostReposted(by = friend)
        assertEquals(listOf(old, recent), feed())
        assertEquals(recent.created_at, phone.events.getOldestTimestamp())
        read("feed", old)
        assertEquals("still once", listOf(old, recent), feed())
    }

    /** "Followed by" and the filter for people outside the member's network are made from these. */
    @Test fun `a follow list read on a profile still reaches the network count`() {
        val got = CopyOnWriteArrayList<RelayEvent>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { phone.pool.relayEvents.collect { got += it } }
        val follows = event(3, tags = listOf(listOf("p", me.pubkeyHex)))
        read("userfollows", follows)
        read("extnet-k3", follows)
        assertEquals(listOf(follows), got.filter { it.subscriptionId == "extnet-k3" }.map { it.event })
    }

    @Test fun `a recipe read on a profile or in a quote still shows on the recipe page`() {
        val recipes = RecipeRepository(phone.pool, phone.events, SubscriptionManager(phone.pool), scope)
        for (screen in listOf("userposts", "quote-1")) {
            val recipe = event(
                30023, "# $screen\n\n## Ingredients\n- salt\n\n## Directions\n1. Cook.",
                listOf(listOf("d", screen), listOf("title", screen), listOf("t", "zapcooking"), listOf("published_at", "$now")),
            )
            read(screen, recipe)
            recipes.refresh()
            runBlocking {
                withTimeout(15_000) { recipes.isRefreshing.first { !it } }
                assertTrue("after $screen", withTimeout(2_000) { recipes.recipes.first { all -> all.any { it.dTag == screen } } }.isNotEmpty())
            }
        }
    }

    /** The thread's own model takes deletions, so nothing handles one that arrives after it closed. */
    @Test fun `a deletion that came as its thread closed still counts when it's sent again`() {
        val post = event(1, "soup")
        read("feed", post)
        val deletion = event(5, tags = listOf(listOf("e", post.id)))
        read("thread-replies", deletion)
        assertEquals(listOf(post), feed())
        read("engage", deletion)
        assertEquals(emptyList<NostrEvent>(), feed())
        assertNull(phone.events.getEvent(post.id))
    }

    @Test fun `the member's own list still loads after a post quoted it`() {
        val list = runBlocking { me.signEvent(30000, "", listOf(listOf("d", "friends"), listOf("p", cookHex)), now) }
        relays.events += "*" to list
        read("quote-1", list)
        assertNull(phone.lists.getList(me.pubkeyHex, "friends"))
        read("self-data", list)
        assertEquals(setOf(cookHex), phone.lists.getList(me.pubkeyHex, "friends")?.members)
    }
}
