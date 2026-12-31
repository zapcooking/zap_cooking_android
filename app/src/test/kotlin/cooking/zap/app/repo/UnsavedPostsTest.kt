package cooking.zap.app.repo

import android.content.ContextWrapper
import android.content.SharedPreferences
import cooking.zap.app.db.EventPersistence
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.viewmodel.FakeSharedPreferences
import cooking.zap.app.viewmodel.withoutConstructor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * A post that was only seen in the Pantry isn't saved, unless the member keeps it. What decides
 * that is the app's own; what it would write is read from the queue to the database, which needs
 * a phone. Every account and post is made up.
 */
class UnsavedPostsTest {
    private val pantry = "wss://pantry.zap.cooking"
    private val elsewhere = "wss://nos.lol"
    private val author = Keys.generate()
    private val me = Keys.generate()
    private val second = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 1000
    // Runs at once, so nothing has to be waited for.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After fun down() = scope.cancel()

    private inner class Phone {
        private val files = HashMap<String, SharedPreferences>()
        private val folder = kotlin.io.path.createTempDirectory("unsaved").toFile().also { it.deleteOnExit() }
        private val app = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
            override fun getApplicationContext(): android.content.Context = this
            override fun getFilesDir() = folder
        }
        private val queue = Channel<NostrEvent>(Channel.UNLIMITED)
        val storage = withoutConstructor(
            EventPersistence::class.java, "writeChannel" to queue, "scope" to scope,
            "removed" to ConcurrentHashMap.newKeySet<String>(), "currentUserPubkey" to me.pubkey.toHex(),
        )
        val mutes = MuteRepository(app, me.pubkey.toHex())
        val deletions = DeletedEventsRepository(app, me.pubkey.toHex())
        val events = EventRepository(muteRepo = mutes).also {
            it.currentUserPubkey = me.pubkey.toHex()
            it.eventPersistence = storage
            it.deletedEventsRepo = deletions
        }
        val bookmarks = BookmarkRepository(app, me.pubkey.toHex())
        val sets = BookmarkSetRepository(app, me.pubkey.toHex()).also { it.setOwner(me.pubkey.toHex()) }
        var recipes = emptySet<String>()
        var recipesKnown = true
        var asked = 0
        /** What relays say when they're asked for the lists. */
        var answer: () -> Unit = {}
        val unsaved = UnsavedPosts(
            onlyInPantry = events.pantryPosts::holds,
            isKept = SavedByMember({ it == me.pubkey.toHex() || it == second.pubkey.toHex() }, bookmarks, sets, { recipes }, { recipesKnown })::has,
            findOut = { asked++; answer() },
            mayBeSaved = events::mayBeSavedLater,
            scope = scope,
            save = storage::saveHeldBack,
        ).also {
            storage.unsaved = it
            events.pantryPosts.onPublic = it::recheck
            bookmarks.onChange = it::recheckAll
        }

        /** As the pool does: a repeat is only reported, not passed on. */
        fun arrives(event: NostrEvent, url: String, repeat: Boolean = false) {
            events.pantryPosts.arrived(event, url)
            if (!repeat) events.cacheEvent(event)
        }

        /** The ids written since the last time. */
        fun saved(): List<String> = generateSequence { queue.tryReceive().getOrNull() }.map { it.id }.toList()
    }

    private fun event(kind: Int = 1, words: String = "made-up words", tags: List<List<String>> = emptyList(), by: Keys.Keypair = author) =
        NostrEvent.create(by.privkey, by.pubkey, kind, words, tags, now)

    private fun recipe(name: String) = event(30023, "made-up recipe", listOf(listOf("d", name), listOf("t", "zapcooking")))
    private fun address(event: NostrEvent) = "30023:${event.pubkey}:${event.tags[0][1]}"

    private fun list(kind: Int, tags: List<List<String>>) = NostrEvent.create(me.privkey, me.pubkey, kind, "", tags, now)

    @Test fun `only a post from the Pantry and nowhere else isn't saved, and it's still found`() {
        val phone = Phone()
        for (kind in UnsavedPosts.KINDS) {
            val held = event(kind, tags = listOf(listOf("d", "x")))
            phone.arrives(held, pantry)
            assertEquals("kind $kind", emptyList<String>(), phone.saved())
            assertEquals("kind $kind", held, phone.storage.getEvent(held.id))
        }
        val public = event(words = "public")
        val unknown = event(words = "no relay known")
        phone.arrives(public, elsewhere)
        phone.events.cacheEvent(unknown)
        assertEquals(listOf(public.id, unknown.id), phone.saved())
    }

    @Test fun `it's saved once when it also comes from another relay, as a repeat or not`() {
        for (repeat in listOf(true, false)) {
            val phone = Phone()
            val post = event()
            phone.arrives(post, pantry)
            phone.arrives(post, "wss://feed.zap.cooking", repeat)
            assertEquals(emptyList<String>(), phone.saved())
            phone.arrives(post, elsewhere, repeat)
            phone.arrives(post, "wss://relay.example.com", repeat)
            assertEquals("repeat: $repeat", listOf(post.id), phone.saved())
            assertNull(phone.unsaved[post.id])
        }
    }

    @Test fun `the Recipes feed doesn't save it either, and asks for it again after a restart`() {
        val phone = Phone()
        val held = recipe("held")
        phone.arrives(held, pantry)
        val feed = PhoneRecipeFeedStore(phone.events, FakeSharedPreferences())
        feed.store(listOf(held)) // there is no database here, so saving it would fail
        val fetched = RecipeFeedCoverage(listOf(RecipeFeedCoverage.Span(now + 10, now - 10)))
        feed.coverage = fetched
        assertEquals(
            listOf(RecipeFeedCoverage.Span(now + 10, now + 1), RecipeFeedCoverage.Span(now - 1, now - 10)),
            feed.coverage.spans,
        )
        phone.arrives(held, elsewhere)
        feed.coverage = fetched
        assertEquals("saved by now", fetched, feed.coverage)
    }

    @Test fun `a repost in the Pantry isn't saved, and a public one saves the post inside`() {
        val phone = Phone()
        val post = event()
        val inPantry = event(6, post.toJson(), listOf(listOf("e", post.id)))
        phone.arrives(post, pantry)
        phone.arrives(inPantry, pantry)
        assertEquals(emptyList<String>(), phone.saved())
        val public = event(6, post.toJson(), listOf(listOf("e", post.id), listOf("p", post.pubkey)))
        phone.arrives(public, elsewhere)
        assertEquals(setOf(post.id, public.id), phone.saved().toSet())
        assertTrue("the first repost is still only in the Pantry", phone.unsaved[inPantry.id] != null)
    }

    @Test fun `a copy with other words than its id stands for saves nothing`() {
        val phone = Phone()
        val post = event()
        phone.arrives(post, pantry)
        phone.arrives(post.copy(content = "other words"), elsewhere, repeat = true)
        assertEquals(emptyList<String>(), phone.saved())
        assertEquals(post, phone.storage.getEvent(post.id))
    }

    @Test fun `one that was deleted or blocked since isn't saved when a repeat comes`() {
        val phone = Phone()
        val deleted = event(words = "deleted")
        val removed = event(words = "removed from this phone")
        val blocked = event(words = "blocked", by = Keys.generate())
        for (post in listOf(deleted, removed, blocked)) phone.arrives(post, pantry)
        phone.deletions.markDeleted(listOf(deleted.id), deleted.pubkey)
        phone.unsaved.remove(removed.id)
        phone.mutes.blockUser(blocked.pubkey)
        for (post in listOf(deleted, removed, blocked)) phone.arrives(post, elsewhere, repeat = true)
        assertEquals(emptyList<String>(), phone.saved())
    }

    // ---- always saved ----------------------------------------------------------

    @Test fun `the member's own posts are saved, of every account on this phone`() {
        val phone = Phone()
        val own = listOf(event(by = me), event(30023, tags = listOf(listOf("d", "mine")), by = me), event(by = second))
        own.forEach { phone.arrives(it, pantry) }
        assertEquals(own.map { it.id }, phone.saved())
    }

    @Test fun `a bookmarked post is saved, whether it comes before the bookmark or after`() {
        val phone = Phone()
        val before = event(words = "before")
        val after = event(words = "after")
        val other = event(words = "not bookmarked")
        for (post in listOf(before, other)) phone.arrives(post, pantry)
        phone.bookmarks.loadFromEvent(list(Nip51.KIND_BOOKMARK_LIST, listOf(listOf("e", before.id), listOf("e", after.id))), certain = true)
        assertEquals(listOf(before.id), phone.saved())
        phone.arrives(after, pantry)
        assertEquals(listOf(after.id), phone.saved())
    }

    @Test fun `a post in one of the member's lists is saved`() {
        val phone = Phone()
        val post = event()
        phone.arrives(post, pantry)
        phone.sets.updateFromEvent(list(Nip51.KIND_BOOKMARK_SET, listOf(listOf("d", "dinner"), listOf("e", post.id))), certain = true)
        phone.unsaved.recheckAll() // the app does this when the lists change
        assertEquals(listOf(post.id), phone.saved())
    }

    @Test fun `with a private part that couldn't be read, all are saved`() {
        val phone = Phone()
        val locked = NostrEvent.create(me.privkey, me.pubkey, Nip51.KIND_BOOKMARK_LIST, "locked", emptyList(), now)
        phone.bookmarks.loadFromEvent(locked, privateText = null, certain = true)
        val post = event()
        phone.arrives(post, pantry)
        assertEquals(listOf(post.id), phone.saved())
    }

    @Test fun `a saved recipe is saved, and so is one in a meal plan or grocery list`() {
        val phone = Phone()
        val (saved, planned, other) = listOf("saved", "planned", "other").map(::recipe)
        for (recipe in listOf(saved, planned, other)) phone.arrives(recipe, pantry)
        assertEquals(emptyList<String>(), phone.saved())
        phone.recipes = setOf(address(saved))
        phone.unsaved.recheckAll()
        assertEquals(listOf(saved.id), phone.saved())
        phone.unsaved.keep(planned)
        phone.unsaved.keep(planned)
        assertEquals(listOf(planned.id), phone.saved())
        assertTrue(phone.unsaved[other.id] != null)
    }

    @Test fun `while the saved recipes aren't known they're asked for, and without an answer it's saved`() {
        val answered = Phone().also { it.recipesKnown = false }
        val (saved, other) = recipe("saved") to recipe("other")
        answered.answer = { answered.recipesKnown = true; answered.recipes = setOf(address(saved)) }
        for (recipe in listOf(saved, other)) answered.arrives(recipe, pantry)
        assertEquals(listOf(saved.id), answered.saved())
        assertEquals(1, answered.asked)

        val silent = Phone().also { it.recipesKnown = false }
        for (recipe in listOf(saved, other)) silent.arrives(recipe, pantry)
        assertEquals(listOf(saved.id, other.id), silent.saved())
        assertEquals("not asked again for each recipe", 1, silent.asked)
        // That's only about recipes.
        silent.arrives(event(), pantry)
        assertEquals(emptyList<String>(), silent.saved())
    }

    @Test fun `private replies are saved`() {
        val phone = Phone()
        for (kind in listOf(1, 7)) {
            val private = NostrEvent.createUnsigned(author.pubkey.toHex(), kind, "made-up private words", emptyList(), now)
            // As when it's taken out of a gift wrap.
            phone.events.markPrivate(private.id, me.pubkey.toHex())
            phone.arrives(private, pantry)
            assertEquals(listOf(private.id), phone.saved())
        }
    }

    @Test fun `what never shows Repost or Broadcast is saved`() {
        val phone = Phone()
        for (kind in listOf(0, 7, 9735, 30004)) {
            val other = event(kind, "{}", listOf(listOf("d", "x")))
            phone.arrives(other, pantry)
            assertEquals("kind $kind", listOf(other.id), phone.saved())
        }
        // Group messages have their own storage, and Nourish scores, meal plans and grocery lists aren't posts.
        for (kind in listOf(9, 11, 12, 30001, 30078)) assertFalse("kind $kind", kind in UnsavedPosts.KINDS)
    }

    // ---- reading -----------------------------------------------------------------

    @Test fun `reads include them, newest first and each once`() {
        val phone = Phone()
        val held = event()
        phone.arrives(held, pantry)
        val older = held.copy(id = "a", created_at = now - 5)
        val newer = held.copy(id = "b", created_at = now + 5)
        assertEquals(listOf(newer, held, older), phone.unsaved.addTo(listOf(newer, held, older), 10) { true })
        assertEquals(listOf(newer, held), phone.unsaved.addTo(listOf(newer, older), 2) { true })
        assertEquals(listOf(newer, older), phone.unsaved.addTo(listOf(newer, older), 10) { it.kind == 30023 })
    }

    /** Without this, Follows would only ask for newer ones after a restart. */
    @Test fun `the Follows feed asks again from the oldest one by someone the member follows`() {
        val phone = Phone()
        phone.arrives(event(), pantry)
        assertEquals(now, phone.unsaved.oldest(now - 10, setOf(author.pubkey.toHex())))
        assertNull(phone.unsaved.oldest(now + 1, setOf(author.pubkey.toHex())))
        assertNull(phone.unsaved.oldest(now - 10, setOf(second.pubkey.toHex())))
        val main = File("src/main/kotlin/cooking/zap/app")
        assertTrue("val safeTsVal = minOf(ts, now, unsaved ?: now)" in File(main, "viewmodel/FeedSubscriptionManager.kt").readText())
        val app = File(main, "viewmodel/FeedViewModel.kt").readText()
        for (line in listOf("saved.unsaved = unsaved", "pantryPosts.onPublic = unsaved::recheck", "bookmarkRepo.onChange = unsaved::recheckAll",
            "merge(bookmarkSetRepo.ownSets, recipeBookmarkRepo.lists).collect { unsaved.recheckAll() }")) assertTrue(line, line in app)
        for (screen in listOf("PlannerSection", "GroceryListDetailScreen")) {
            assertTrue(screen, "keepOnPhone" in File(main, "ui/screen/$screen.kt").readText())
        }
    }
}
