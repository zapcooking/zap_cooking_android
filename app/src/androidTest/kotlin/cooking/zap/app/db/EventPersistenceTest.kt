package cooking.zap.app.db

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.PrivatePostAccounts
import cooking.zap.app.repo.UnsavedPosts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Writes to the app's real event database, and removes what it adds.
 *
 * **Emulator only, never a phone with a real account.** Gradle's `connectedAndroidTest` runs
 * on every connected device and normally uninstalls the app afterwards, which deletes the keys
 * stored there. `adb -s` doesn't limit Gradle. Before running it:
 * 1. Check that `adb devices` lists only the emulator. If a phone is listed, stop.
 * 2. Set `ANDROID_SERIAL=emulator-5554` as well.
 */
@RunWith(AndroidJUnit4::class)
class EventPersistenceTest {
    private val added = ArrayList<String>()
    private lateinit var persistence: EventPersistence
    private val author = Keys.generate()
    private val friend = Keys.generate()
    /** The open account. Without its private posts, only its own are shown. */
    private val me = author.pubkey.toHex()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    /** Its own file, so the app still checks its database once. */
    private val prefs get() = context.getSharedPreferences("test_event_database", Context.MODE_PRIVATE)
    private val box get() = WispObjectBox.store.boxFor(EventEntity::class.java)

    @Before
    fun setUp() {
        WispObjectBox.init(context)
        prefs.edit().clear().commit()
        persistence = EventPersistence(me, prefs = prefs)
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
        box.query(EventEntity_.eventId.oneOf(added.toTypedArray())).build().use { it.remove() }
    }

    private var made = 0
    private fun event(kind: Int = 30023, at: Long = 1_000_000L + ++made, by: Keys.Keypair = author, tags: List<List<String>> = listOf(listOf("d", "test"))) =
        NostrEvent.create(by.privkey, by.pubkey, kind, "made-up post ${++made}", tags, at)
            .also { added += it.id }

    /** As earlier versions saved an event: without looking at it. */
    private fun savedBefore(event: NostrEvent) = event.also {
        box.put(
            EventEntity(
                eventId = it.id, pubkey = it.pubkey, createdAt = it.created_at, kind = it.kind,
                content = it.content, tags = Json.encodeToString(it.tags), sig = it.sig,
            ),
        )
    }

    private fun rows(event: NostrEvent) = box.query(EventEntity_.eventId.equal(event.id)).build().use { it.find() }

    /** The app after a start. */
    private fun restarted() = EventPersistence(me, prefs = prefs)

    private fun stored(event: NostrEvent): Boolean {
        repeat(50) { if (persistence.hasEvent(event.id)) return true else Thread.sleep(100) }
        return false
    }

    @Test
    fun oneEventAlreadyStored_theRestOfItsBatchIsSaved() {
        val old = event()
        persistence.persistEvent(old)
        assertTrue(stored(old))

        // Sent together, so they are written in one batch.
        val new = List(3) { event() }
        (listOf(old) + new).forEach(persistence::persistEvent)

        assertEquals(new, new.filter(::stored))
    }

    @Test
    fun sameEventTwiceInABatch_theBatchIsSaved() {
        val twice = event()
        val other = event()
        listOf(twice, twice, other).forEach(persistence::persistEvent)
        assertTrue(stored(twice))
        assertTrue(stored(other))
    }

    @Test
    fun postOnlyInThePantry_isReadButNotSaved_untilItIsPublic() {
        var onlyInPantry = true
        val post = event(1)
        val unsaved = UnsavedPosts({ it == post.id && onlyInPantry }, { false }, {}, { true }, CoroutineScope(Dispatchers.IO), save = persistence::saveHeldBack)
        persistence.unsaved = unsaved
        fun reads() = listOf(
            persistence.getEvent(post.id),
            persistence.searchNotes(post.content).singleOrNull(),
            persistence.getEventsByAuthorAndKind(post.pubkey, 1, 100_000).singleOrNull { it.id == post.id },
            persistence.getEventsByKind(1, 100_000).singleOrNull { it.id == post.id },
            persistence.getEventsByKinds(intArrayOf(1), 100_000).singleOrNull { it.id == post.id },
            persistence.getRecentNotificationEvents(100_000).singleOrNull { it.id == post.id },
            persistence.seedCache(100_000).singleOrNull { it.id == post.id },
        )
        val after = event()
        listOf(post, after).forEach(persistence::persistEvent)
        assertTrue("a later one is written", stored(after))
        assertFalse(persistence.hasEvent(post.id))
        assertEquals(List(7) { post }, reads())
        assertNull("after a restart", EventPersistence(null, prefs = prefs).getEvent(post.id))

        onlyInPantry = false
        unsaved.recheck(post.id)
        assertTrue(stored(post))
        assertEquals(List(7) { post }, reads())
    }

    @Test
    fun savedPrivateReply_isPrivateToAnyAccount() {
        val private = event(1).copy(sig = "")
        val public = event(1)
        listOf(private, public).forEach(persistence::persistEvent)
        assertTrue(stored(private) && stored(public))

        // As after a restart, or under another account: only the store knows them.
        val events = EventRepository().also { it.eventPersistence = EventPersistence(null, prefs = prefs) }
        assertTrue(events.isPrivate(private.id))
        assertNull("whose it is isn't known", events.getEvent(private.id))
        assertFalse(events.isPrivate(public.id))
        assertFalse(events.isPrivate(events.getEvent(public.id)!!))
    }

    @Test
    fun savedPrivateReply_isShownOnlyToTheAccountsThatHadIt() {
        val sender = author.pubkey.toHex()
        val (receiver, other) = listOf("b", "c").map { it.repeat(64) }
        val private = event(1).copy(sig = "")
        persistence.persistEvent(private)
        assertTrue(stored(private))

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = HashSet<String>()
        val posts = PrivatePostAccounts(sender) { name ->
            context.getSharedPreferences("test_$name", 0).also { files += "test_$name" }
        }
        try {
            val saved = EventPersistence(sender, posts, prefs = prefs)
            fun reads() = listOf(
                saved.getEvent(private.id),
                saved.searchNotes(private.content).singleOrNull(),
                saved.getEventsByAuthorAndKind(sender, 1).singleOrNull { it.id == private.id },
                saved.getEventsByKind(1, 100_000).singleOrNull { it.id == private.id },
                saved.getEventsByKinds(intArrayOf(1), 100_000).singleOrNull { it.id == private.id },
                saved.getRecentNotificationEvents(100_000).singleOrNull { it.id == private.id },
                saved.seedCache(100_000).singleOrNull { it.id == private.id },
            )
            assertEquals("the sender", List(7) { private }, reads())
            posts.reload(receiver)
            assertEquals("saved before this version", List(7) { null }, reads())
            posts.add(private.id, receiver)
            assertEquals("delivered again", List(7) { private }, reads())
            posts.reload(other)
            assertEquals("another account", List(7) { null }, reads())
            assertTrue("still private to it", saved.isUnsignedPrivate(private.id) && saved.hasEvent(private.id))
            posts.reload(receiver)
            assertEquals("back again", List(7) { private }, reads())
        } finally {
            files.forEach(context::deleteSharedPreferences)
        }
    }

    /** As earlier versions left them: saved, and nobody noted for whom. */
    @Test
    fun olderPrivateReplies_goOnceToTheAccountTheyWereSentTo() {
        val keys = List(3) { Keys.generate() }
        val (anna, ben, friend) = keys.map { it.pubkey.toHex() }
        fun by(who: String) = keys.first { it.pubkey.toHex() == who }
        fun unsigned(kind: Int, by: String, vararg tags: List<String>) =
            event(kind, by = by(by), tags = tags.toList()).copy(sig = "")
        val both = arrayOf(listOf("p", anna), listOf("p", ben))
        val post = event(1, by = by(anna))
        val reply = unsigned(1, friend, listOf("e", post.id, "", "root"), *both)
        // Answers a private reply only Anna may see, which the new check would hide from Ben.
        val answer = unsigned(1, anna, listOf("e", post.id, "", "root"), listOf("e", reply.id, "", "reply"), *both)
        val toAnswer = unsigned(1, friend, listOf("e", post.id, "", "root"), listOf("e", answer.id, "", "reply"), *both)
        val reaction = unsigned(7, friend, listOf("e", answer.id), listOf("k", "1"), *both)
        val lost = "f".repeat(64)
        val toBen = unsigned(1, friend, listOf("e", lost, "", "root"), listOf("p", ben))
        val unclear = unsigned(1, friend, listOf("e", lost, "", "root"), *both)
        // A copy from a relay with other content than its id stands for, and one of a post by Ben that says Anna wrote it.
        val changed = unsigned(1, friend, listOf("e", post.id, "", "root"), listOf("p", ben)).copy(content = "other words")
        val bens = event(1, by = by(ben))
        savedBefore(bens.copy(pubkey = anna))
        val toBens = unsigned(1, friend, listOf("e", bens.id, "", "root"), listOf("p", ben))
        val all = listOf(post, reply, answer, toAnswer, reaction, toBen, unclear, changed, toBens)
        all.forEach(::savedBefore)
        assertTrue(all.all(::stored))
        Thread.sleep(1_100) // times are in seconds

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val files = HashSet<String>()
        val posts = PrivatePostAccounts(ben) { name ->
            context.getSharedPreferences("test_$name", 0).also { files += "test_$name" }
        }
        try {
            val saved = EventPersistence(ben, posts, prefs = prefs)
            fun shown() = all.map { saved.getEvent(it.id) != null }
            assertEquals(listOf(true, false, false, false, false, true, false, false, true), shown())
            posts.reload(anna)
            assertEquals(listOf(true, true, true, true, true, false, false, false, false), shown())

            // One that is saved later is not given to anyone, also not at the next start.
            val later = unsigned(1, friend, listOf("e", post.id, "", "root"), *both)
            persistence.persistEvent(later)
            assertTrue(stored(later))
            assertNull(EventPersistence(anna, posts, prefs = prefs).getEvent(later.id))
            assertTrue("hidden, not deleted", all.all(::stored))
        } finally {
            files.forEach(context::deleteSharedPreferences)
        }
    }

    @Test
    fun removedEvent_staysAway_alsoWhenItWasStillWaitingToBeSaved() {
        val saved = event(1).copy(sig = "")
        persistence.persistEvent(saved)
        assertTrue(stored(saved))
        persistence.removeEvent(saved.id)
        assertFalse(persistence.hasEvent(saved.id))

        val waiting = event(1).copy(sig = "")
        val after = event()
        persistence.persistEvent(waiting)
        persistence.removeEvent(waiting.id)
        persistence.persistEvent(after)
        assertTrue(stored(after))
        assertFalse(persistence.hasEvent(waiting.id))

        // Another account gets it later.
        persistence.persistEvent(saved)
        assertTrue(stored(saved))
    }

    @Test
    fun aBadCopy_isNotSaved_andTheGenuineOneIs() {
        val event = event()
        val other = event()
        listOf(event.copy(content = "other words"), other).forEach(persistence::persistEvent)
        assertTrue(stored(other))
        assertEquals(emptyList<EventEntity>(), rows(event))
        persistence.persistEvent(event)
        assertTrue(stored(event))
        assertEquals(event, persistence.getEvent(event.id))
    }

    @Test
    fun aBadCopySavedEarlier_isNeverRead_andIsGoneAfterTheCheck() {
        val bad = savedBefore(event(kind = 1).copy(content = "other words made-up-search-word"))
        val unsigned = savedBefore(event().copy(sig = ""))
        val good = savedBefore(event())
        fun check(phone: EventPersistence) {
            assertNull(phone.getEvent(bad.id))
            assertNull(phone.getEvent(unsigned.id))
            assertEquals(good, phone.getEvent(good.id))
            assertEquals(listOf(good), phone.getEventsByAuthorAndKind(good.pubkey, 30023))
            assertEquals(emptyList<NostrEvent>(), phone.getEventsByAuthorAndKind(good.pubkey, 1))
            assertEquals(emptyList<NostrEvent>(), phone.searchNotes("made-up-search-word"))
        }
        check(persistence)
        persistence.checkSaved()
        assertEquals(emptyList<EventEntity>(), rows(bad) + rows(unsigned))
        check(persistence)
        check(restarted())
    }

    @Test
    fun theGenuineEvent_takesThePlaceOfABadCopySavedEarlier() {
        val event = event()
        savedBefore(event.copy(content = "other words"))
        persistence.persistEvent(event)
        repeat(50) { if (persistence.getEvent(event.id) == null) Thread.sleep(100) }
        assertEquals(event, persistence.getEvent(event.id))
        assertEquals(1, rows(event).size)
    }

    @Test
    fun theGenuineEvent_takesThePlaceOfACopyWithoutASignature_alsoAfterTheCheck() {
        for (checked in listOf(false, true)) for (kind in PRIVATE) {
            if (checked) persistence.checkSaved()
            val event = event(kind)
            savedBefore(event.copy(content = "other words", sig = ""))
            persistence.persistEvent(event)
            repeat(50) { if (persistence.getEvent(event.id) != event) Thread.sleep(100) }
            assertEquals("kind $kind, checked $checked", event, persistence.getEvent(event.id))
            assertEquals(1, rows(event).size)
        }
    }

    @Test
    fun aPrivateReplyOrReaction_staysWhenTheSameWordsArriveWithASignature() {
        for (checked in listOf(false, true)) for (kind in PRIVATE) {
            if (checked) persistence.checkSaved()
            val event = event(kind)
            val private = savedBefore(event.copy(sig = ""))
            val last = event()
            listOf(event, last).forEach(persistence::persistEvent)
            assertTrue(stored(last)) // written together, or after it
            assertEquals("kind $kind, checked $checked", private, persistence.getEvent(event.id))
            assertEquals(1, rows(event).size)
        }
    }

    @Test
    fun aPrivateReplyAndReaction_stayAfterTheCheckAndARestart() {
        val private = PRIVATE.map { savedBefore(event(kind = it).copy(sig = "")) }
        fun check(phone: EventPersistence) = private.forEach {
            assertEquals(it, phone.getEvent(it.id))
            assertEquals(listOf(it), phone.getEventsByAuthorAndKind(it.pubkey, it.kind))
        }
        check(persistence)
        persistence.checkSaved()
        check(persistence)
        check(restarted())
        restarted().checkSaved()
        check(restarted())
    }

    @Test
    fun anUnsignedPost_isOnlySavedWhenItCameInsideASealedMessage() {
        val repo = EventRepository().also { it.eventPersistence = persistence }
        val made = event(kind = 1).copy(sig = "")
        val private = event(kind = 1).copy(sig = "")
        repo.markPrivate(private.id, me)
        listOf(made, private).forEach(repo::cacheEvent)
        assertTrue(stored(private))
        assertEquals(emptyList<EventEntity>(), rows(made))
        val reaction = event(kind = 7).copy(sig = "")
        repo.markPrivate(reaction.id, me)
        repo.addEvent(reaction)
        assertTrue(stored(reaction))
    }

    /** Right after a start only the database knows that a post is private. */
    @Test
    fun aRepost_showsNothingOfASavedPrivatePost_rightAfterAStart() {
        for (cached in listOf(false, true)) {
            val event = event(1)
            val private = savedBefore(event.copy(sig = ""))
            val repo = EventRepository().also { it.eventPersistence = restarted() }
            if (cached) assertEquals(private, repo.getEvent(event.id))
            val repost = NostrEvent.create(friend.privkey, friend.pubkey, 6, event.toJson(), listOf(listOf("e", event.id)))
            val named = NostrEvent.create(friend.privkey, friend.pubkey, 6, "", listOf(listOf("e", event.id)))
            for (it in listOf(repost, named)) {
                assertNull(repo.repostedPost(it))
                repo.addEvent(it); repo.addRelayFeedEvent(it); repo.addTrendingFeedEvent(it); repo.addHashtagFeedEvent(it)
            }
            assertEquals(private, repo.getEvent(event.id))
            assertEquals(1, rows(event).size)
        }
    }

    @Test
    fun postsWithAnOldId_areRemoved_exceptTheMembersOwnAndPrivateOnes() {
        val theirs = savedBefore(event(kind = 1))
        val private = savedBefore(event(kind = 1).copy(sig = ""))
        val other = savedBefore(event(kind = 1))
        assertTrue(persistence.removePosts(setOf(theirs.id, private.id), except = setOf("a".repeat(64))))
        assertEquals(emptyList<EventEntity>(), rows(theirs))
        assertEquals(1, rows(private).size)
        assertEquals(1, rows(other).size)
        assertTrue(persistence.removePosts(setOf(other.id), except = setOf("a".repeat(64), other.pubkey)))
        assertEquals(1, rows(other).size)
    }

    /** The limit for the first start after the update: at most half a second more than reading alone. */
    @Test
    fun howLongTheFirstPostsTake() {
        val events = List(2_000) { event(kind = 1, at = 2_000_000_000L + it) }
        events.forEach(::savedBefore)
        fun time(phone: EventPersistence): Long {
            val start = System.nanoTime()
            assertEquals(2_000, phone.seedCache(2_000).size)
            return (System.nanoTime() - start) / 1_000_000
        }
        val before = time(persistence)
        val start = System.nanoTime()
        persistence.checkSaved()
        val check = (System.nanoTime() - start) / 1_000_000
        val after = time(persistence)
        println("first start: $before ms, the check: $check ms, later starts: $after ms")
        assertTrue("first start: $before ms, later: $after ms", before - after <= 500)
    }

    private companion object {
        val PRIVATE = Nip17.PRIVATE_POST_KINDS.toList()
    }
}
