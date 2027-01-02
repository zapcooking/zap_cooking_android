package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import cooking.zap.app.db.EventEntity
import cooking.zap.app.db.toNostrEvent
import cooking.zap.app.fresh.FreshFeedWiring
import cooking.zap.app.fresh.FreshPosts
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.DmMessage
import cooking.zap.app.nostr.DmReaction
import cooking.zap.app.nostr.DmZap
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
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.LiveStreamRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.OnlyFoodFilter
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnRecord
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.repo.WaitingLists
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
import java.util.concurrent.atomic.AtomicReference

/**
 * Accounts the app blocks for everyone show on no screen, and never enter the member's own
 * mute list. All events are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppBlockedAccountsTest {
    private val ownWork = OwnWork(this)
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
    private fun <T : ViewModel> opened(screen: T) = ownWork.of(screen)

    @After fun down() {
        ownWork.of("scope", scope)
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private var made = 0
    private fun ev(
        by: String, kind: Int = 1, content: String = "made-up food post",
        tags: List<List<String>> = emptyList(), at: Long = now + ++made,
    ) = NostrEvent.createUnsigned(by, kind, content, tags, at).withSignature("0".repeat(128))

    /** Signed, because a repost of anything else shows nothing. The blocked accounts' keys aren't here. */
    private fun signed(by: Keys.Keypair = Keys.generate()) =
        NostrEvent.create(by.privkey, by.pubkey, 1, "made-up food post", emptyList(), now + ++made)

    private fun json(event: NostrEvent) = ClientMessage.event(event).removePrefix("[\"EVENT\",").removeSuffix("]")
    private fun repostOf(event: NostrEvent) = ev(cook, 6, json(event), listOf(listOf("e", event.id), listOf("p", event.pubkey)))

    /** Puts an event in front of the open screens, past the check at the relay connection. */
    @Suppress("UNCHECKED_CAST")
    private fun arrive(sub: String, vararg events: NostrEvent) {
        val flow = pool.javaClass.getDeclaredField("_relayEvents").apply { isAccessible = true }.get(pool) as MutableSharedFlow<RelayEvent>
        events.forEach { flow.tryEmit(RelayEvent(it, "wss://relay.example.com", sub)) }
    }

    // ---- lists that ask about mutes ------------------------------------------

    @Test fun `all three are blocked, and the two kept out of the food feed are not`() {
        assertEquals(3, MuteRepository.APP_BLOCKED_PUBKEYS.size)
        assertTrue(MuteRepository.APP_BLOCKED_PUBKEYS.all(mutes::isBlocked))
        val foodFeedOnly = FreshPosts.FOOD_FEED_BLOCKED_PUBKEYS
        assertEquals(2, foodFeedOnly.size)
        assertTrue(foodFeedOnly.none(mutes::isBlocked))
        assertTrue(foodFeedOnly.none(MuteRepository::isAppBlocked))
        assertFalse(mutes.isBlocked(cook))
        assertTrue(FreshFeedWiring.readerRules(mutes).isUserBlocked(spam))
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
            val reposted = signed()
            // The same question as for the blocked accounts, with a post that would be shown otherwise.
            val muted = signed().also { mutes.blockUser(it.pubkey) }
            (listOf(ev(spam), poll(spam), repostOf(ev(spam)), repostOf(muted)) + kept + repostOf(reposted)).forEach { feed.add(it) }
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

    @Test fun `the two kept out of the food feed are dropped in Fresh and still show on a profile`() {
        for (key in FreshPosts.FOOD_FEED_BLOCKED_PUBKEYS) {
            val post = ev(key)
            assertFalse(FreshPosts.passesFreshFilters(post, FreshFeedWiring.readerRules(mutes), now + 10_000))
            val vm = opened(UserProfileViewModel(app))
            vm.loadProfile(key, repo, ContactRepository(app), pool)
            arrive("userposts", post)
            assertEquals(listOf(post), vm.rootNotes.value)
        }
    }

    @Test fun `someone else's profile doesn't show a repost of them`() {
        val vm = opened(UserProfileViewModel(app))
        vm.loadProfile(cook, repo, ContactRepository(app), pool)
        val ok = signed()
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
        val ok = Keys.generate().let { LocalSigner(it.privkey, it.pubkey).signEvent(0, """{"name":"a cook"}""", emptyList(), now) }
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

    // ---- saved events, zaps and live streams ---------------------------------

    @Test fun `saved events of theirs are never read back`() {
        // Every read of the phone's database makes its events with this one function.
        fun saved(by: String) = EventEntity(eventId = "1", pubkey = by, kind = 30023, content = "made-up recipe", tags = """[["d","x"]]""")
        assertNull(saved(spam).toNostrEvent())
        assertNull(saved(spam.uppercase()).toNostrEvent())
        assertEquals(listOf(listOf("d", "x")), saved(cook).toNostrEvent()!!.tags)
    }

    @Test fun `letter case in a key doesn't matter`() {
        assertTrue(MuteRepository.APP_BLOCKED_PUBKEYS.all { mutes.isBlocked(it.uppercase()) })
        assertTrue(MuteRepository.isAppBlocked(ev(spam.uppercase())))
        assertFalse(mutes.isBlocked(cook.uppercase()))

        // Posts, reposts and polls, for these three and the two blocked only in OnlyFood.
        val feed = EventRepository(null, mutes)
        val kept = ev(cook)
        val reposted = signed()
        for (key in OnlyFoodFilter.BLOCKED_PUBKEYS) {
            feed.addHashtagFeedEvent(ev(key.uppercase()))
            feed.addHashtagFeedEvent(repostOf(ev(key.uppercase())))
            feed.addHashtagFeedEvent(ev(key.uppercase(), 1068, "made-up poll", listOf(listOf("option", "a", "yes"), listOf("option", "b", "no"))))
        }
        feed.addHashtagFeedEvent(kept)
        feed.addHashtagFeedEvent(repostOf(reposted))
        val shown = runBlocking { withTimeout(5_000) { feed.relayFeed.first { it.size >= 2 } } }
        assertEquals(setOf(kept.id, reposted.id), shown.map { it.id }.toSet())
    }

    /** A receipt signed by a wallet service, for 1,000 sats sent by [sender]. */
    private fun zap(sender: String, vararg target: List<String>) = ev(
        "f".repeat(64), 9735, "",
        target.toList() + listOf(
            listOf("bolt11", "lnbc10u1madeup"),
            listOf("description", json(ev(sender, 9734, "made-up zap message", target.toList() + listOf(listOf("amount", "1000000"), listOf("poll_option", "0"))))),
        ),
    )

    @Test fun `a zap from them isn't counted or shown under a post`() {
        val post = ev(cook, 6969, "made-up zap poll", listOf(listOf("poll_option", "0", "yes"), listOf("poll_option", "1", "no")))
        repo.cacheEvent(post)
        repo.addEvent(zap(spam, listOf("e", post.id)))
        repo.addEvent(zap(spam.uppercase(), listOf("e", post.id)))
        assertTrue(repo.getZapDetails(post.id).isEmpty())
        assertEquals(0L, repo.getZapSats(post.id))
        assertEquals(0L, repo.getZapPollTotalSats(post.id))
        repo.addEvent(zap(cook, listOf("e", post.id)))
        assertEquals(listOf(cook), repo.getZapDetails(post.id).map { it.pubkey })
        assertEquals(1000L, repo.getZapSats(post.id))
        assertEquals(1000L, repo.getZapPollTotalSats(post.id))
    }

    @Test fun `a zap from them on a private message isn't shown`() {
        val dms = DmRepository(pubkeyHex = cook)
        dms.addMessage(DmMessage("m", cook, "hello", now, "wrap", rumorId = "r"), "chat")
        dms.addZap("chat", "r", DmZap(spam, 21, now))
        dms.addZap("chat", "r", DmZap("d".repeat(64), 21, now))
        assertEquals(listOf("d".repeat(64)), dms.getConversation("chat").single().zaps.map { it.zapperPubkey })
    }

    @Test fun `a reaction from them on a private message isn't shown`() {
        val dms = DmRepository(pubkeyHex = cook)
        dms.addMessage(DmMessage("m", cook, "hello", now, "wrap", rumorId = "r"), "chat")
        dms.addReaction("chat", "r", DmReaction(spam, "+", now))
        dms.addReaction("chat", "r", DmReaction("d".repeat(64), "+", now))
        assertEquals(listOf("d".repeat(64)), dms.getConversation("chat").single().reactions.map { it.authorPubkey })
    }

    @Test fun `private messages saved on the phone skip them`() {
        val friend = "d".repeat(64)
        val dms = DmRepository(pubkeyHex = cook)
        fun saved(id: String, from: String, vararg with: String) = DmMessage(
            id, from, "made-up message", now, "wrap-$id", rumorId = "r-$id", participants = with.toList(),
            reactions = listOf(DmReaction(spam, "+", now), DmReaction(friend, "+", now)),
            zaps = listOf(DmZap(spam, 21, now), DmZap(friend, 21, now)),
        )
        dms.seed(listOf(
            "theirs" to saved("1", spam, spam),
            "group" to saved("2", friend, friend, spam),
            "friend" to saved("3", friend, friend),
            "sent" to saved("4", cook, friend),
        ))
        assertEquals(setOf("friend", "sent"), dms.conversationList.value.map { it.conversationKey }.toSet())
        assertEquals(setOf(friend), dms.dmNotifications.value.map { it.actorPubkey }.toSet())
        val sent = dms.getConversation("sent").single()
        assertEquals(listOf(friend), sent.reactions.map { it.authorPubkey })
        assertEquals(listOf(friend), sent.zaps.map { it.zapperPubkey })
        // Hidden, not erased: saving the message again keeps what was on the phone.
        val again = dms.forSaving(sent)
        assertEquals(setOf(spam, friend), again.reactions.map { it.authorPubkey }.toSet())
        assertEquals(setOf(spam, friend), again.zaps.map { it.zapperPubkey }.toSet())
    }

    @Test fun `a hidden saved message leaves no unread mark`() {
        val friend = "d".repeat(64)
        fun unread(from: String) = DmRepository(pubkeyHex = cook).run {
            seed(listOf("c" to DmMessage("m", from, "made-up message", now, "wrap", participants = listOf(from))))
            hasUnreadDms.value to dmNotifications.value.size
        }
        assertEquals(false to 0, unread(spam))
        assertEquals(true to 1, unread(friend))
    }

    @Test fun `a zap from them isn't shown in live chat`() {
        val live = LiveStreamRepository()
        live.setCurrentStream("s")
        live.addStreamZap(zap(spam, listOf("a", "s")), "s")
        assertTrue(live.currentChatMessages.value.isEmpty())
        assertEquals(0L, live.streamZapTotal.value)
        live.addStreamZap(zap(cook, listOf("a", "s")), "s")
        assertEquals(listOf(cook), live.currentChatMessages.value.map { it.senderPubkey })
    }

    /** A live stream signed by a streaming service, which names its [host]. */
    private fun stream(host: String, d: String) = ev(
        "f".repeat(64), 30311, "",
        listOf(
            listOf("d", d), listOf("title", "made-up stream"), listOf("status", "live"),
            listOf("streaming", "https://x.example/a.m3u8"), listOf("p", host, "", "Host"),
        ),
        at = System.currentTimeMillis() / 1000,
    )

    @Test fun `a live stream they host isn't listed, and doesn't get past the relay connection`() = runBlocking {
        val live = LiveStreamRepository()
        val ok = stream(cook, "ok")
        listOf(stream(spam, "a"), stream(spam.uppercase(), "b"), ok).forEach(live::addActivity)
        assertEquals(listOf("ok"), live.liveStreams.value.values.map { it.activity.dTag })

        listOf(stream(spam, "a"), stream(spam.uppercase(), "b"), ok).forEach { relays.events += "*" to it }
        val got = mutableListOf<String>()
        val listening = scope.async(Dispatchers.Unconfined) { pool.relayEvents.collect { got += it.event.id } }
        val done = scope.async(Dispatchers.Unconfined) { pool.eoseSignals.first { it == "live-activities" } }
        pool.sendToRelayOrEphemeral("wss://relay.example.com", ClientMessage.req("live-activities", Filter(kinds = listOf(30311))))
        withTimeout(10_000) { done.await() }
        listening.cancel()
        assertEquals(listOf(ok.id), got)
    }

    private val streamKey = "30311:$cook:show"
    private fun chat(by: String, at: Long) = ev(by, 1311, "made-up chat", listOf(listOf("a", streamKey)), now - 2_000 + at)

    private suspend fun until(what: () -> Boolean) = withTimeout(20_000) { while (!what()) kotlinx.coroutines.delay(20) }

    /** The messages the app has for its streams. They outlast the stream's screen. */
    private fun liveChats(): LiveStreamRepository {
        relays.pages = true
        val live = LiveStreamRepository()
        scope.async(Dispatchers.Unconfined) {
            pool.relayEvents.collect { if (it.subscriptionId.startsWith("live-chat-")) live.addChatMessage(it.event) }
        }
        return live
    }

    /** Opens the stream's screen, and waits for its first messages. */
    private suspend fun openStream(live: LiveStreamRepository, hosts: List<String> = listOf("relay.example.com")): LiveStreamViewModel {
        val lists = RelayListRepository(app)
        lists.updateFromEvent(ev(cook, 10002, "", listOf(listOf("r", "wss://${hosts[0]}"))))
        val vm = opened(LiveStreamViewModel(app))
        val loaded = scope.async(Dispatchers.Unconfined) { vm.isLoadingOlder.first { it }; vm.isLoadingOlder.first { !it } }
        vm.init(
            cook, "show", live, pool, lists, relays.outboxRouter(cook), SubscriptionManager(pool),
            ContactRepository(app), profiles, hosts.map { "wss://$it" },
        )
        withTimeout(20_000) { loaded.await() }
        return vm
    }

    /** One trip to the top of the chat. */
    private suspend fun LiveStreamViewModel.scrollUp() {
        loadOlderMessages()
        until { !isLoadingOlder.value }
    }

    /** Opens the stream, waits for [atFirst] messages, then scrolls back to the first one. */
    private suspend fun scrolledBack(atFirst: Int, hosts: List<String> = listOf("relay.example.com")): LiveStreamRepository {
        val live = liveChats()
        val vm = openStream(live, hosts)
        until { live.chatMessageCount(streamKey) >= atFirst }
        repeat(10) { if (vm.hasMoreChatHistory.value) vm.scrollUp() }
        assertFalse("never reached the first message", vm.hasMoreChatHistory.value)
        return live
    }

    @Test fun `a stream opened again loads older chat on the first scroll`() = runBlocking {
        (1..400L).forEach { relays.events += "*" to chat(cook, it) }
        val live = liveChats()
        val first = openStream(live)
        repeat(3) { first.scrollUp() }
        until { live.chatMessageCount(streamKey) == 197 }
        first.cleanup(pool)

        val again = openStream(live)
        for (held in listOf(246, 295, 344, 393, 400)) {
            again.scrollUp()
            until { live.chatMessageCount(streamKey) >= held }
            assertEquals(held, live.chatMessageCount(streamKey))
        }
    }

    @Test fun `a late answer to a stream's earlier screen hides no messages`() = runBlocking {
        val before = (1..130L).map { chat(cook, it) }.onEach { relays.events += "*" to it }
        val live = liveChats()
        val first = openStream(live)
        until { live.chatMessageCount(streamKey) == 50 }
        val name = LiveStreamViewModel::class.java.getDeclaredField("chatHistorySubId").apply { isAccessible = true }.get(first)
        first.cleanup(pool)

        // Missed while the stream is closed.
        (131..250L).forEach { relays.events += "*" to chat(cook, it) }
        // Opened again, the relay first repeats its answer to the earlier screen, then answers this one.
        val late = AtomicReference(before.takeLast(50).map { """["EVENT","$name",${json(it)}]""" } + """["EOSE","$name"]""")
        relays.sendsFirst = { if (it.startsWith("live-chat-hist-")) late.getAndSet(emptyList()) else emptyList() }
        val again = openStream(live)
        assertTrue(late.get().isEmpty())
        repeat(10) { if (again.hasMoreChatHistory.value) again.scrollUp() }
        until { live.chatMessageCount(streamKey) == 250 }
    }

    @Test fun `chat that arrived live doesn't use up a scroll`() = runBlocking {
        (1..130L).forEach { relays.events += "*" to chat(cook, it) }
        val live = liveChats()
        val first = openStream(live)
        until { live.chatMessageCount(streamKey) == 50 }
        fun arriveLive(range: LongRange) = range.map { chat(cook, it) }.forEach {
            relays.events += "*" to it
            live.addChatMessage(it)
        }
        arriveLive(131..250L)
        first.cleanup(pool)
        // Opened again with 81 to 250 already here, so a page down to 54 is the first with older ones.
        val again = openStream(live)
        arriveLive(251..310L)
        assertEquals(230, live.chatMessageCount(streamKey))
        again.scrollUp()
        until { live.chatMessageCount(streamKey) >= 257 }
        assertEquals(257, live.chatMessageCount(streamKey))
    }

    @Test fun `older live chat keeps loading past one of their messages`() = runBlocking {
        (1..130L).forEach { relays.events += "*" to chat(cook, it) }
        relays.events += "*" to chat(spam, 60) // inside the second page of 50
        assertEquals(130, scrolledBack(atFirst = 50).chatMessageCount(streamKey))
    }

    @Test fun `older live chat keeps loading past whole pages of their messages`() = runBlocking {
        (1..40L).forEach { relays.events += "*" to chat(cook, it) }
        // More pages than are stepped over in one go.
        (101..1_200L).forEach { relays.events += "*" to chat(spam, it) }
        (1_301..1_350L).forEach { relays.events += "*" to chat(cook, it) }
        assertEquals(90, scrolledBack(atFirst = 50).chatMessageCount(streamKey))
    }

    @Test fun `live chat opens with the newest messages when theirs fill the first pages`() = runBlocking {
        (1..30L).forEach { relays.events += "*" to chat(cook, it) }
        (101..220L).forEach { relays.events += "*" to chat(spam, it) }
        // Before any scrolling: the first page with something to show holds 28 of them.
        assertEquals(30, scrolledBack(atFirst = 28).chatMessageCount(streamKey))
    }

    @Test fun `one very old message of theirs on another relay skips no live chat`() = runBlocking {
        (201..330L).forEach { relays.events += "relay.example.com" to chat(cook, it) }
        relays.events += "other.example.com" to chat(spam, 1)
        val live = scrolledBack(atFirst = 50, hosts = listOf("relay.example.com", "other.example.com"))
        assertEquals(130, live.chatMessageCount(streamKey))
    }

    @Test fun `the next live chat page starts where every relay is complete`() {
        assertNull(nextChatPage(emptyList(), 100, 3))
        assertNull("only the message at the boundary", nextChatPage(listOf(listOf(100L)), 100, 3))
        assertEquals(80L, nextChatPage(listOf(listOf(100L, 80)), 100, 3))
        assertEquals("a full page may have more below it", 90L, nextChatPage(listOf(listOf(99L, 95, 90), listOf(5L)), 100, 3))
        assertEquals("a full page in one second is stepped over", 99L, nextChatPage(listOf(listOf(100L, 100, 100)), 100, 3))
        assertEquals(90L, nextChatPage(listOf(listOf(99L, 95, 90)), null, 3))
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
        // Its published list is looked for on relays, which have none.
        val record = OwnRecord(
            savedAt = { mutes.date.savedAt }, isChecked = { mutes.date.isChecked && mutes.isCompared },
            unchecked = { emptyList() }, use = { _, _ -> }, confirmNone = { mutes.confirmNone() },
        )
        set("ownLists", OwnLists(pool, relays.outboxRouter(me.pubkeyHex), { emptyList() }, { me.pubkeyHex }, mapOf(Nip51.KIND_MUTE_LIST to record),
            mayBeAnothers = { false }, asideFile = { app.getSharedPreferences("aside", 0) }, oldRooms = null,
            waiting = WaitingLists(PhoneStorage().waitingStore)))

        mutes.blockUser(cook)
        actions.updateMutedWords() // publishes the whole list
        val sent = withTimeout(10_000) {
            while (relays.published.isEmpty()) kotlinx.coroutines.delay(20)
            relays.published.first().second
        }
        assertEquals(Nip51.KIND_MUTE_LIST, sent.kind)
        assertEquals(emptyList<List<String>>(), sent.tags)
        assertEquals(listOf(listOf("p", cook)), Nip51.parsePrivateTagsGeneric(me.nip44Decrypt(sent.content, me.pubkeyHex)))

        // Reading a list back, and a restart, don't add them either.
        mutes.loadFromEvent(sent.copy(created_at = now + 9_999), me)
        assertEquals(setOf(cook), mutes.blockedPubkeys.value)
        val restarted = MuteRepository(app)
        assertEquals(setOf(cook), restarted.getBlockedPubkeys())
        assertEquals(setOf(cook), restarted.blockedPubkeys.value)
        assertTrue(restarted.isBlocked(spam))
    }
}
