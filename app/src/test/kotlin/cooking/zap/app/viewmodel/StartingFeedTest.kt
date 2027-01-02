package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.PostRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayHealthTracker
import cooking.zap.app.relay.RelayScoreBoard
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.ExtendedNetworkCache
import cooking.zap.app.repo.ExtendedNetworkRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.NetworkStats
import cooking.zap.app.repo.NotificationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What the app asks relays for when it starts, before and after it knows the account's feed.
 * The feed manager, pool and lists are the app's own; the relays and everyone on them are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartingFeedTest {
    private val ownWork = OwnWork(this)
    private val home = "home.example.com"
    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("starting-feed").toFile()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val meKeys = Keys.generate()
    private val phone = OwnListsPhone(relays, LocalSigner(meKeys.privkey, meKeys.pubkey), dir = dir)
    private val friend = Keys.generate().pubkey.toHex()
    private val friendOfFriend = Keys.generate().pubkey.toHex()
    private val choices = FeedChoiceStore(FakeSharedPreferences()).apply { migrate(emptyList(), null) }
    private val fresh = object : FreshFeedHooks {
        var opened = 0
        override fun selected() { opened++ }
        override fun deselected() = Unit
        override fun posts() = emptyList<NostrEvent>()
        override fun reset() = Unit
    }

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        phone.keys.saveSearchRelays(listOf("wss://$home"))
        phone.contacts.updateFromEvent(NostrEvent.create(meKeys.privkey, meKeys.pubkey, 3, "", listOf(listOf("p", friend)), 1_000))
        // For You asked for these too.
        phone.interests.updateFromEvent(
            NostrEvent.create(meKeys.privkey, meKeys.pubkey, 30015, "", listOf(listOf("d", "food"), listOf("t", "soup")), 1_000),
        )
        assertEquals(setOf("soup"), phone.interests.getAllHashtags())
        relays.pool.updateRelays(listOf(RelayConfig("wss://$home")))
        until("connected") { relays.pool.connectedCount.value == 1 }
    }

    @After fun down() {
        ownWork.of("OwnListsPhone", phone.scope)
        ownWork.of("scope", scope)
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun until(what: String, check: () -> Boolean) = runBlocking {
        try { withTimeout(20_000) { while (!check()) delay(20) } } catch (e: Exception) { throw AssertionError("never: $what", e) }
    }

    /** Longer than a request takes to arrive. */
    private fun settle() = runBlocking { delay(500) }

    private fun manager(): FeedSubscriptionManager {
        val subs = SubscriptionManager(relays.pool)
        val network = MutableStateFlow<ExtendedNetworkCache?>(
            ExtendedNetworkCache(setOf(friendOfFriend), setOf(friend), 1, NetworkStats(1, 1, 1, 1)),
        )
        return FeedSubscriptionManager(
            relayPool = relays.pool, outboxRouter = phone.outbox, subManager = subs, eventRepo = phone.events,
            contactRepo = phone.contacts, listRepo = phone.lists,
            notifRepo = NotificationRepository(phone.app, phone.pubkey, phone.mutes, phone.events),
            extendedNetworkRepo = withoutConstructor(
                ExtendedNetworkRepository::class.java, "_cachedNetwork" to network, "cachedNetwork" to network,
            ),
            interestRepo = phone.interests, keyRepo = phone.keys, healthTracker = RelayHealthTracker(phone.app, null),
            relayScoreBoard = RelayScoreBoard(phone.app, phone.relayLists, phone.contacts, phone.pubkey),
            profileRepo = phone.profiles,
            metadataFetcher = MetadataFetcher(relays.pool, phone.outbox, subs, phone.profiles, phone.events, scope, Dispatchers.Default),
            scope = scope, processingContext = Dispatchers.Default, pubkeyHex = phone.pubkey,
            prefs = FakeSharedPreferences(), feedChoice = choices,
        ).also { it.freshHooks = fresh }
    }

    private fun authorFilter(): Set<String>? {
        val field = phone.events.javaClass.getDeclaredField("_authorFilter").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (field.get(phone.events) as MutableStateFlow<Set<String>?>).value
    }

    /**
     * The requests for posts of a feed's authors: who and which kinds. The one relay here is the
     * authors' relay and the lookup relay too, and gets the same request as each: counted once.
     */
    private fun authorRequests() = relays.asked.map { Json.parseToJsonElement(it.second).jsonArray }
        .filter { it[1].jsonPrimitive.content.startsWith("feed-") }
        .map { m ->
            val filter = m[2].jsonObject
            fun set(name: String) = filter[name]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
            m[1].jsonPrimitive.content to (set("authors") to set("kinds"))
        }.distinct().map { it.second }

    private fun extras() = relays.requests.filter { (host, name) ->
        name.startsWith("foryou-") || PostRelays.HASHTAGS.any { it.removePrefix("wss://") == host }
    }

    private val everyone get() = setOf(phone.pubkey, friend, friendOfFriend)
    private val kinds = FeedSubscriptionManager.FEED_KINDS.map { it.toString() }.toSet()

    @Test fun `before the account's feed is known nothing is loaded`() {
        choices.save(phone.pubkey, FeedChoiceStore.Choice(FeedType.FOR_YOU))
        val feed = manager()
        assertEquals(FeedType.FRESH, feed.feedType.value)
        assertFalse(feed.landed)
        // As a new follow list or a changed network does while the app starts.
        feed.resubscribeFeed()
        feed.refreshFeed()
        feed.loadMore()
        settle()
        assertTrue(relays.requests.toString(), relays.requests.isEmpty())
        assertEquals(0, fresh.opened)
    }

    @Test fun `Follows and Extended Network ask for the same as before, and For You opens as Follows`() {
        for ((saved, opens) in listOf(
            FeedType.FOLLOWS to FeedType.FOLLOWS, FeedType.EXTENDED_FOLLOWS to FeedType.EXTENDED_FOLLOWS, FeedType.FOR_YOU to FeedType.FOLLOWS,
        )) {
            relays.asked.clear()
            relays.requests.clear()
            choices.save(phone.pubkey, FeedChoiceStore.Choice(saved))
            val feed = manager()
            feed.resubscribeFeed() // before the landing, as above
            feed.subscribeFeed()
            until("$saved loaded") { feed.initialLoadDone.value }
            settle()
            assertEquals("$saved", opens, feed.feedType.value)
            assertTrue(feed.landed)
            assertEquals("$saved: one request, for everyone, filtered on the phone", listOf(everyone to kinds), authorRequests())
            assertEquals("$saved", if (opens == FeedType.FOLLOWS) setOf(phone.pubkey, friend) else null, authorFilter())
            assertTrue("$saved: ${extras()}", extras().isEmpty())
            relays.pool.closeOnAllRelays(feed.feedSubId)
        }
        assertEquals(0, fresh.opened)
    }

    @Test fun `picking Follows after a Fresh start loads it, and For You can't be picked`() {
        val feed = manager()
        feed.subscribeFeed()
        assertEquals(FeedType.FRESH, feed.feedType.value)
        assertEquals(1, fresh.opened)
        feed.setFeedType(FeedType.FOR_YOU)
        assertEquals(FeedType.FRESH, feed.feedType.value)
        settle()
        assertTrue(authorRequests().isEmpty())
        feed.setFeedType(FeedType.FOLLOWS)
        until("loaded") { authorRequests().isNotEmpty() }
        settle()
        assertEquals(listOf(everyone to kinds), authorRequests())
        assertTrue(extras().isEmpty())
    }

    @Test fun `an account switch doesn't start with the last account's feed`() {
        choices.save(phone.pubkey, FeedChoiceStore.Choice(FeedType.EXTENDED_FOLLOWS))
        val feed = manager()
        feed.subscribeFeed()
        until("loaded") { feed.initialLoadDone.value }
        feed.reset()
        assertEquals(FeedType.FRESH, feed.feedType.value)
        assertFalse(feed.landed)
        settle()
        val before = relays.requests.size
        feed.resubscribeFeed()
        settle()
        assertEquals(before, relays.requests.size)
        assertEquals(0, fresh.opened)
    }

    /** So the tests above would see For You's extra requests, if there were any. */
    @Test fun `switched on, For You does ask for more`() {
        val feed = manager()
        val type = feed.javaClass.getDeclaredField("_feedType").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (type.get(feed) as MutableStateFlow<FeedType>).value = FeedType.FOR_YOU
        feed.resubscribeFeed()
        until("trending and hashtags") {
            extras().any { it.second.startsWith("foryou-trending-") } && extras().any { it.second.startsWith("foryou-hashtags-") }
        }
    }
}
