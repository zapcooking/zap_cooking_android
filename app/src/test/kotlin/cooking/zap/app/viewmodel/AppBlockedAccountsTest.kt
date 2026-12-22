package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.fresh.FreshFeedWiring
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayEvent
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.OnlyFoodFilter
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.viewmodel.thread.ThreadItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Accounts the app blocks for everyone show on no screen, and never enter the member's own
 * mute list. All events are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppBlockedAccountsTest {
    private val spam = MuteRepository.APP_BLOCKED_PUBKEYS.first()
    private val cook = "c".repeat(64)
    private val now = System.currentTimeMillis() / 1000 - 1000

    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getFilesDir(): File = dir
    }
    private val dir: File = kotlin.io.path.createTempDirectory("app-block").toFile()
    private val relays = FakeRelays()
    private val pool get() = relays.pool
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val mutes = MuteRepository(app)
    private val profiles = ProfileRepository(app)
    private val repo = EventRepository(profiles, mutes)

    @Before fun up() = Dispatchers.setMain(Dispatchers.Unconfined)

    /** Closed after each test, so a screen's timers can't go off during a later one. */
    private val screens = mutableListOf<ViewModel>()
    private fun <T : ViewModel> opened(screen: T) = screen.also { screens += it }

    @After fun down() {
        screens.forEach { it.viewModelScope.cancel() }
        scope.cancel()
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private var made = 0
    private fun ev(
        by: String, kind: Int = 1, content: String = "made-up food post",
        tags: List<List<String>> = emptyList(), at: Long = now + made,
    ) = NostrEvent((++made).toString(16).padStart(64, '0'), by, at, kind, tags, content, "0".repeat(128))

    private fun json(event: NostrEvent) = ClientMessage.event(event).removePrefix("[\"EVENT\",").removeSuffix("]")
    private fun repostOf(event: NostrEvent) = ev(cook, 6, json(event), listOf(listOf("e", event.id), listOf("p", event.pubkey)))

    /** Puts an event in front of the open screens, past the check at the relay connection. */
    @Suppress("UNCHECKED_CAST")
    private fun arrive(sub: String, vararg events: NostrEvent) {
        val flow = pool.javaClass.getDeclaredField("_relayEvents").apply { isAccessible = true }.get(pool) as MutableSharedFlow<RelayEvent>
        events.forEach { flow.tryEmit(RelayEvent(it, "wss://relay.example.com", sub)) }
    }

    // ---- lists that ask about mutes ------------------------------------------

    @Test fun `all three are blocked, and the two OnlyFood-only accounts are not`() {
        assertEquals(3, MuteRepository.APP_BLOCKED_PUBKEYS.size)
        assertTrue(MuteRepository.APP_BLOCKED_PUBKEYS.all(mutes::isBlocked))
        val onlyFoodOnly = OnlyFoodFilter.BLOCKED_PUBKEYS - MuteRepository.APP_BLOCKED_PUBKEYS
        assertEquals(2, onlyFoodOnly.size)
        assertTrue(onlyFoodOnly.none(mutes::isBlocked))
        assertFalse(mutes.isBlocked(cook))
        assertTrue(FreshFeedWiring.readerRules(mutes).isUserBlocked(spam))
    }

    @Test fun `a hashtag page leaves them out`() {
        val vm = opened(HashtagFeedViewModel(app))
        vm.loadHashtag("foodstr", pool, repo, mutes)
        val ok = ev(cook)
        arrive("hashtag-notes-1", ev(spam), ok)
        assertEquals(listOf(ok), vm.notes.value)
    }

    @Test fun `search leaves them out of notes and people`() {
        val vm = opened(SearchViewModel(app))
        vm.selectFilter(SearchFilter.NOTES)
        vm.search("food", pool, repo, mutes)
        val ok = ev(cook)
        arrive("search-notes-1", ev(spam), ok)
        assertEquals(listOf(ok), vm.notes.value)

        val me = Keys.generate()
        val person = runBlocking { LocalSigner(me.privkey, me.pubkey).signEvent(0, """{"name":"a cook"}""", emptyList(), now) }
        vm.selectFilter(SearchFilter.PEOPLE)
        vm.search("food", pool, repo, mutes)
        arrive("search-users-2", person)
        assertEquals(listOf(person.pubkey), vm.users.value.map { it.pubkey })
        // The people branch checks signatures first, so a made-up spam profile can't reach its
        // mute check here. The relay test below covers profiles.
    }

    @Test fun `a quote of their post has nothing to show`() {
        val post = ev(spam)
        repo.cacheEvent(post)
        assertNull(repo.getEvent(post.id))
        val article = ev(spam, 30023, tags = listOf(listOf("d", "x")))
        repo.cacheEvent(article)
        assertNull(repo.findAddressableEvent(30023, spam, "x"))
        val ok = ev(cook)
        repo.cacheEvent(ok)
        assertEquals(ok, repo.getEvent(ok.id))
    }

    @Test fun `their posts, polls and reposts of them stay out of the feeds`() {
        fun poll(by: String) = ev(by, 1068, "made-up poll", listOf(listOf("option", "a", "yes"), listOf("option", "b", "no")))
        val feeds = listOf<EventRepository.(NostrEvent) -> Unit>(
            { addRelayFeedEvent(it) }, { addTrendingFeedEvent(it) }, { addHashtagFeedEvent(it) },
        )
        for (add in feeds) {
            val feed = EventRepository(null, mutes)
            val kept = listOf(ev(cook), poll(cook))
            val reposted = ev(cook)
            (listOf(ev(spam), poll(spam), repostOf(ev(spam))) + kept + repostOf(reposted)).forEach { feed.add(it) }
            val shown = runBlocking { withTimeout(5_000) { feed.relayFeed.first { it.size >= 3 } } }
            assertEquals((kept + reposted).map { it.id }.toSet(), shown.map { it.id }.toSet())
        }
    }

    @Test fun `the sign-in screen uses none of their photos`() {
        val text = "dinner https://x.example/a.jpg"
        assertEquals(emptyList<String>(), splashPhotoUrls(emptyList(), text, spam))
        assertEquals(1, splashPhotoUrls(emptyList(), text, cook).size)
    }

    // ---- profiles and threads ------------------------------------------------

    @Test fun `their profile page is empty, also with a name saved before the block`() {
        repo.cacheEvent(ev(spam, 0, """{"name":"made-up name"}"""))
        assertNotNull(repo.getProfileData(spam))
        val vm = opened(UserProfileViewModel(app))
        vm.loadProfile(spam, repo, ContactRepository(app), pool)
        assertNull(vm.profile.value)
        assertTrue(vm.rootNotes.value.isEmpty())
    }

    @Test fun `someone else's profile doesn't show a repost of them`() {
        val vm = opened(UserProfileViewModel(app))
        vm.loadProfile(cook, repo, ContactRepository(app), pool)
        val ok = ev("d".repeat(64))
        arrive("userposts", repostOf(ev(spam)), repostOf(ok))
        assertEquals(listOf(ok), vm.rootNotes.value)
    }

    @Test fun `a thread drops their saved replies, with no row to reveal them`() = runBlocking {
        val root = ev(cook)
        fun reply(by: String) = ev(by, tags = listOf(listOf("e", root.id, "", "root"), listOf("p", cook)))
        val muted = "e".repeat(64)
        mutes.blockUser(muted)
        val before = EventRepository(profiles, null) // checks no mutes, so it holds what was saved before the block
        val ok = reply(cook)
        val own = reply(muted)
        before.addEvent(root)
        listOf(reply(spam), own, ok).forEach { before.addEvent(it); before.addReplyCount(root.id, it.id) }

        val router = relays.outboxRouter(cook)
        val subs = SubscriptionManager(pool)
        val vm = opened(ThreadViewModel())
        vm.loadThread(
            root.id, before, pool, router, subs,
            MetadataFetcher(pool, router, subs, profiles, before, scope, Dispatchers.Default), mutes,
        )
        val posts = vm.flatThread.value.filterIsInstance<ThreadItem.Post>()
        assertEquals(setOf(root.id, own.id, ok.id), posts.map { it.event.id }.toSet())
        // A member's own mutes keep their row.
        assertEquals(listOf(own.id), posts.filter { it.isMuted }.map { it.event.id })
    }

    @Test fun `nothing of theirs gets past the relay connection`() = runBlocking {
        val ok = ev(cook, 0, """{"name":"a cook"}""")
        MuteRepository.APP_BLOCKED_PUBKEYS.forEach { relays.events += "*" to ev(it, 0, """{"name":"made-up"}""") }
        MuteRepository.APP_BLOCKED_PUBKEYS.forEach { relays.events += "*" to ev(it) }
        relays.events += "*" to ok
        val got = mutableListOf<NostrEvent>()
        val listening = scope.async(Dispatchers.Unconfined) { pool.relayEvents.collect { got += it.event } }
        val done = scope.async(Dispatchers.Unconfined) { pool.eoseSignals.first { it == "userposts" } }
        pool.sendToRelayOrEphemeral("wss://relay.example.com", ClientMessage.req("userposts", Filter(kinds = listOf(0, 1))))
        withTimeout(10_000) { done.await() }
        listening.cancel()
        assertEquals(setOf(ok.id), got.map { it.id }.toSet())
    }

    // ---- the member's own list -----------------------------------------------

    @Test fun `the member's published list and Safety screen never hold them`() = runBlocking {
        val keys = Keys.generate()
        val me = LocalSigner(keys.privkey, keys.pubkey)
        assertTrue(mutes.isBlocked(spam))
        assertEquals(emptySet<String>(), mutes.blockedPubkeys.value)

        pool.updateRelays(listOf(RelayConfig("wss://relay.example.com", read = true, write = true)))
        withTimeout(10_000) { pool.connectedCount.first { it == 1 } }
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val actions = type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, SocialActionManager::class.java) as SocialActionManager
        fun set(name: String, value: Any) =
            SocialActionManager::class.java.getDeclaredField(name).apply { isAccessible = true }.set(actions, value)
        set("muteRepo", mutes)
        set("relayPool", pool)
        set("scope", scope)
        set("getSigner", { me })

        mutes.blockUser(cook)
        actions.updateMutedWords() // publishes the whole list
        val sent = withTimeout(10_000) {
            while (relays.published.isEmpty()) kotlinx.coroutines.delay(20)
            relays.published.first().second
        }
        assertEquals(Nip51.KIND_MUTE_LIST, sent.kind)
        assertEquals(emptyList<List<String>>(), sent.tags)
        assertEquals(setOf(cook), Nip51.parsePrivateTags(me.nip44Decrypt(sent.content, me.pubkeyHex)).pubkeys)

        // Reading a list back, and a restart, don't add them either.
        mutes.loadFromEvent(sent.copy(created_at = now + 9_999), me)
        assertEquals(setOf(cook), mutes.blockedPubkeys.value)
        val restarted = MuteRepository(app)
        assertEquals(setOf(cook), restarted.getBlockedPubkeys())
        assertEquals(setOf(cook), restarted.blockedPubkeys.value)
        assertTrue(restarted.isBlocked(spam))
    }
}
