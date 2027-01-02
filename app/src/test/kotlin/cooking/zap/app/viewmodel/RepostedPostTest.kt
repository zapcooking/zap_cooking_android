package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RepostedPost
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayEvent
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.deletedEventsForTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A repost shows the post its author signed, or nothing. All events are made up. */
@OptIn(ExperimentalCoroutinesApi::class)
class RepostedPostTest {
    private val ownWork = OwnWork(this)
    private val author = Keys.generate()
    private val friend = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 1_000
    private var made = 0
    private val storage = PhoneStorage()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = storage.file(name)
        override fun getFilesDir() = storage.filesDir
    }
    private val mutes = MuteRepository(app)

    @Before fun up() = Dispatchers.setMain(Dispatchers.Unconfined)
    @After fun down() = ownWork.endThenResetMain()

    private fun by(who: Keys.Keypair, kind: Int = 1, content: String = "food post ${++made}", tags: List<List<String>> = emptyList(), at: Long = now + ++made) =
        NostrEvent.create(who.privkey, who.pubkey, kind, content, tags, at)
    private fun repost(content: String, vararg ids: String) = by(friend, 6, content, ids.map { listOf("e", it) })
    private fun repost(post: NostrEvent) = repost(post.toJson(), post.id)
    private fun NostrEvent.withOwnId() = copy(id = NostrEvent.computeId(pubkey, created_at, kind, tags, content))

    /** Copies that look like [post], or like another post of the same author, and that nobody signed. */
    private fun badCopies(post: NostrEvent): Map<String, NostrEvent> = mapOf(
        "the real id and signature on other words" to post.copy(content = "made-up words"),
        "an id of its own and the real signature" to post.copy(content = "made-up words").withOwnId(),
        "no signature" to post.copy(sig = ""),
        "no signature on other words" to post.copy(content = "made-up words", sig = "").withOwnId(),
        "an invented signature" to post.copy(sig = "0".repeat(128)),
        "another author on the real post" to post.copy(pubkey = friend.pubkey.toHex()),
    )

    // ---- the check -----------------------------------------------------------

    @Test fun `a copy counts when its author signed it and the repost names it`() {
        val post = by(author)
        assertEquals(post, RepostedPost.copy(repost(post)))
        assertEquals("without a tag", post, RepostedPost.copy(repost(post.toJson())))
        assertNull("another post is named", RepostedPost.copy(repost(post.toJson(), by(author).id)))
        assertNull(RepostedPost.copy(repost("", post.id)))
        assertNull(RepostedPost.copy(repost("not a post", post.id)))
        assertNull("not a repost", RepostedPost.copy(by(friend, 1, post.toJson())))
        for ((what, copy) in badCopies(post)) assertNull(what, RepostedPost.copy(repost(copy.toJson(), copy.id)))
    }

    // ---- the four feeds --------------------------------------------------------

    private class Feed(val name: String, val add: EventRepository.(NostrEvent) -> Unit, val shown: EventRepository.() -> List<NostrEvent>)

    private val feeds = listOf(
        Feed("home", { addEvent(it) }) { feed.value },
        Feed("relay", { addRelayFeedEvent(it) }) { relayFeed.value },
        Feed("trending", { addTrendingFeedEvent(it) }) { relayFeed.value },
        Feed("food", { addHashtagFeedEvent(it) }) { relayFeed.value },
    )

    private fun phone() = EventRepository(null, mutes).also { it.deletedEventsRepo = deletedEventsForTest(storage) }

    /** What [feed] shows once [last], a post of the friend added after everything else, is there. */
    private fun EventRepository.after(feed: Feed, last: NostrEvent = by(friend)): List<NostrEvent> = runBlocking {
        val phone = this@after
        feed.add(phone, last)
        withTimeout(5_000) { while (feed.shown(phone).none { it.id == last.id }) delay(10) }
        feed.shown(phone).filter { it.pubkey != last.pubkey }
    }

    @Test fun `every feed shows the signed post`() {
        for (feed in feeds) {
            val post = by(author)
            val phone = phone()
            feed.add(phone, repost(post))
            assertEquals(feed.name, listOf(post), phone.after(feed))
            assertEquals(feed.name, setOf(friend.pubkey.toHex()), phone.getReposterPubkeys(post.id).toSet())
        }
    }

    @Test fun `a bad copy shows nothing in any feed, and the real post still comes in`() {
        for (feed in feeds) for ((what, copy) in badCopies(by(author))) {
            val phone = phone()
            feed.add(phone, repost(copy.toJson(), copy.id))
            assertEquals("${feed.name}: $what", emptyList<NostrEvent>(), phone.after(feed))
            assertNull("${feed.name}: $what", phone.getEvent(copy.id))
            assertTrue("${feed.name}: $what", phone.getReposterPubkeys(copy.id).isEmpty())
        }
        for (feed in feeds) {
            val post = by(author)
            val phone = phone()
            feed.add(phone, repost(post.copy(content = "made-up words").toJson(), post.id))
            feed.add(phone, repost(post))
            assertEquals(feed.name, listOf(post), phone.after(feed))
        }
    }

    @Test fun `with a bad copy or none, the post that is already here is shown`() {
        for (feed in feeds) for (content in listOf("", "bad")) {
            val post = by(author, at = now - 500)
            val phone = phone()
            phone.cacheEvent(post)
            feed.add(phone, repost(if (content == "") "" else post.copy(content = "made-up words").toJson(), post.id))
            assertEquals(feed.name, listOf(post), phone.after(feed))
        }
    }

    @Test fun `a held copy that isn't good either is neither shown nor kept in the way`() {
        for (feed in feeds) {
            val post = by(author)
            val phone = phone()
            phone.cacheEvent(post.copy(content = "made-up words")) // as if saved by an earlier version
            feed.add(phone, repost("", post.id))
            assertEquals(feed.name, emptyList<NostrEvent>(), phone.after(feed))
            feed.add(phone, repost(post))
            assertEquals(feed.name, listOf(post), phone.after(feed))
            assertEquals(feed.name, post, phone.getEvent(post.id))
        }
    }

    @Test fun `the real post takes the place of a held copy without a signature`() {
        val ways = mapOf<String, EventRepository.(NostrEvent) -> Unit>(
            "home" to { addEvent(it) }, "cache" to { cacheEvent(it) }, "a repost" to { addEvent(repost(it)) },
        )
        for ((name, arrives) in ways) {
            val post = by(author)
            val phone = phone()
            phone.cacheEvent(post.copy(content = "made-up words", sig = "")) // as if saved by an earlier version
            phone.arrives(post.copy(content = "other made-up words"))
            assertEquals(name, "made-up words", phone.getEvent(post.id)?.content)
            phone.arrives(post)
            assertEquals(name, post, phone.getEvent(post.id))
        }
    }

    @Test fun `the real post takes the place of a held copy with its signature on other words`() {
        val ways = mapOf<String, EventRepository.(NostrEvent) -> Unit>(
            "home" to { addEvent(it) }, "cache" to { cacheEvent(it) }, "a repost" to { addEvent(repost(it)) },
        )
        for ((name, arrives) in ways) {
            val post = by(author)
            val phone = phone()
            phone.cacheEvent(post.copy(content = "made-up words")) // as if saved by an earlier version
            phone.arrives(post)
            assertEquals(name, post, phone.getEvent(post.id))
        }
    }

    @Test fun `a held private reply stays when the same words arrive with a signature`() {
        val ways = mapOf<String, EventRepository.(NostrEvent) -> Unit>("home" to { addEvent(it) }, "cache" to { cacheEvent(it) })
        for ((name, arrives) in ways) {
            val post = by(author)
            val private = post.copy(sig = "")
            val phone = phone()
            phone.cacheEvent(private) // not marked as private, as after a restart
            phone.arrives(post)
            assertEquals(name, private, phone.getEvent(post.id))
        }
    }

    @Test fun `a repost doesn't bring back what the author deleted, or what the member muted`() {
        val muted = Keys.generate()
        mutes.blockUser(muted.pubkey.toHex())
        mutes.addMutedWord("cilantro")
        val root = by(author)
        mutes.muteThread(root.id)
        for (feed in feeds) {
            val gone = by(author)
            val named = by(author)
            val address = by(author, 30023, tags = listOf(listOf("d", "soup${++made}")))
            val phone = phone()
            phone.addEvent(by(author, 5, "", listOf(listOf("e", gone.id), listOf("a", "30023:${address.pubkey}:${address.tags[0][1]}")), at = now + 900))
            phone.addEvent(by(friend, 5, "", listOf(listOf("e", named.id)))) // someone else's request
            val blank = by(author, 30023, "", listOf(listOf("d", "bread"), listOf("deleted", "true")))
            val later = by(author, at = System.currentTimeMillis() / 1000 + 5_000)
            for (post in listOf(gone, address, blank, later, by(muted), by(author, content = "Cilantro soup"), root)) {
                feed.add(phone, repost(post))
                assertTrue(feed.name, phone.getReposterPubkeys(post.id).isEmpty())
            }
            feed.add(phone, repost(named))
            assertEquals(feed.name, listOf(named), phone.after(feed))
        }
    }

    @Test fun `a repost of a reply or of another kind is counted and not shown`() {
        for (feed in feeds) {
            val reply = by(author, tags = listOf(listOf("e", by(friend).id, "", "root")))
            val comment = by(author, 1111, tags = listOf(listOf("A", "30023:${friend.pubkey.toHex()}:soup"), listOf("a", "30023:${friend.pubkey.toHex()}:soup")))
            val phone = phone()
            for (post in listOf(reply, comment)) {
                feed.add(phone, repost(post))
                assertEquals(feed.name, 1, phone.getReposterPubkeys(post.id).size)
            }
            assertEquals(feed.name, emptyList<NostrEvent>(), phone.after(feed))
        }
    }

    @Test fun `a post dated a little ahead isn't marked as seen`() = runBlocking {
        val phone = phone()
        val soon = by(author, at = System.currentTimeMillis() / 1000 + 33)
        phone.addEvent(soon)
        assertNull(phone.getEvent(soon.id))
        delay(4_500)
        phone.addEvent(soon)
        assertEquals(soon, phone.getEvent(soon.id))
    }

    // ---- private posts -----------------------------------------------------------

    /** [post] as a private reply on this phone: marked, or only read back after a start. */
    private fun EventRepository.holdPrivately(post: NostrEvent, marked: Boolean) = post.copy(sig = "").also {
        if (marked) { markPrivate(it.id, friend.pubkey.toHex()); cacheEvent(it) } else seedFromObjectBox(listOf(it))
    }

    @Test fun `no feed shows or changes a post this phone holds as private`() {
        for (feed in feeds) for (marked in listOf(true, false)) for (cleared in listOf(false, true)) {
            val what = "${feed.name}, marked $marked, seen marks cleared $cleared"
            val phone = phone()
            val post = by(author, content = "for you only #foodstr", tags = listOf(listOf("t", "foodstr")))
            val private = phone.holdPrivately(post, marked)
            if (cleared) phone.trimSeenEvents(maxSize = 0)
            for (arrives in listOf(repost(post), repost(post), repost("", post.id), post)) {
                feed.add(phone, arrives)
                assertEquals(what, private, phone.getEvent(post.id))
            }
            assertEquals(what, emptyList<NostrEvent>(), phone.after(feed))
            assertTrue(what, phone.isPrivate(post.id))
        }
    }

    // ---- profile, relay connection ----------------------------------------------

    @Suppress("UNCHECKED_CAST")
    @Test fun `a profile shows the signed post, or the one that is already here`() {
        FakeRelays().use { relays ->
            val phone = EventRepository(ProfileRepository(app), mutes).also { it.deletedEventsRepo = deletedEventsForTest(storage) }
            val vm = ownWork.of(UserProfileViewModel(app))
            try {
                vm.loadProfile(friend.pubkey.toHex(), phone, ContactRepository(app), relays.pool)
                val flow = relays.pool.javaClass.getDeclaredField("_relayEvents").apply { isAccessible = true }
                    .get(relays.pool) as MutableSharedFlow<RelayEvent>
                fun arrive(event: NostrEvent) = flow.tryEmit(RelayEvent(event, "wss://relay.example.com", "userposts"))
                for (copy in badCopies(by(author)).values) arrive(repost(copy.toJson(), copy.id))
                assertEquals(emptyList<NostrEvent>(), vm.rootNotes.value)
                val gone = by(author)
                phone.addEvent(by(author, 5, "", listOf(listOf("e", gone.id))))
                arrive(repost(gone))
                assertEquals(emptyList<NostrEvent>(), vm.rootNotes.value)
                for (marked in listOf(true, false)) {
                    val post = by(author)
                    val private = phone.holdPrivately(post, marked)
                    arrive(repost(post))
                    assertEquals(emptyList<NostrEvent>(), vm.rootNotes.value)
                    assertEquals(private, phone.getEvent(post.id))
                }
                val held = by(author)
                phone.cacheEvent(held)
                arrive(repost("", held.id))
                val post = by(author)
                arrive(repost(post))
                assertEquals(setOf(held, post), vm.rootNotes.value.toSet())
            } finally {
                vm.viewModelScope.cancel()
            }
        }
    }

    @Test fun `a repost its reposter didn't sign doesn't get past the relay connection`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { ownWork.of("scope", it) }
        FakeRelays().use { relays ->
            val good = repost(by(author))
            relays.events += "*" to repost(by(author)).copy(sig = "0".repeat(128))
            relays.events += "*" to good
            val got = mutableListOf<NostrEvent>()
            val listening = scope.async(Dispatchers.Unconfined) { relays.pool.relayEvents.collect { got += it.event } }
            val done = scope.async(Dispatchers.Unconfined) { relays.pool.eoseSignals.first { it == "userposts" } }
            relays.pool.sendToRelayOrEphemeral("wss://relay.example.com", ClientMessage.req("userposts", Filter(kinds = listOf(6))))
            withTimeout(10_000) { done.await() }
            listening.cancel()
            assertEquals(setOf(good), got.toSet()) // the pool may ask twice while a relay connects
        }
        scope.cancel()
    }
}
