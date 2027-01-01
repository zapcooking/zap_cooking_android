package cooking.zap.app.viewmodel

import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cooking.zap.app.R
import cooking.zap.app.db.EventEntity
import cooking.zap.app.db.toNostrEvent
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NotificationGroup
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayScoreBoard
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.KeptPost
import cooking.zap.app.repo.LastDraftCache
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.NotificationRepository
import cooking.zap.app.repo.UnsentGroceryStore
import cooking.zap.app.nostr.toHex
import cooking.zap.app.repo.isUnsignedPrivate
import cooking.zap.app.viewmodel.thread.ThreadItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What the app keeps about a private reply, and what it asks relays: pins and lists, deleting it,
 * requests by id, and drafts of an answer. Set up like [SignedListsTest]: the real pool, router and
 * repositories, with relays in this test. All accounts and posts are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivateReplyKeptTest {
    @get:Rule val limit: Timeout = Timeout.seconds(120)

    private val inboxHost = "inbox.example.com"
    private val inbox = "wss://$inboxHost"
    private val top = "wss://top.example.com"
    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("private-kept").toFile()
    private val phones = ArrayList<OwnListsPhone>()
    private val composers = ArrayList<ComposeViewModel>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val now = System.currentTimeMillis() / 1000 - 1000
    private val me = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val author = Keys.generate()

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        relays.pool.updateDmRelays(listOf(inbox))
        runBlocking { withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } } }
    }

    @After fun tearDown() {
        scope.cancel()
        composers.forEach { it.viewModelScope.cancel() }
        phones.forEach { it.close() }
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun phone(storage: PhoneStorage = PhoneStorage()) = OwnListsPhone(relays, me, storage, dir).also { phones += it }

    private suspend fun waitFor(what: String, check: suspend () -> Boolean) = try {
        withTimeout(15_000) { while (!check()) delay(20) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("never happened: $what", e)
    }

    private fun post(text: String = "made-up public words", tags: List<List<String>> = emptyList()) =
        NostrEvent.create(author.privkey, author.pubkey, 1, text, tags, now)

    /** The member's own private answer to [to], as the app keeps it. */
    private fun privateReply(to: NostrEvent, text: String = "made-up private words") = NostrEvent.createUnsigned(
        me.pubkeyHex, 1, text, listOf(listOf("e", to.id, "", "root"), listOf("p", to.pubkey)), now + 1,
    )

    /** What the phone's shared event store gives back after a restart. */
    private fun NostrEvent.savedAndReadAgain(): NostrEvent = EventEntity(
        eventId = id, pubkey = pubkey, createdAt = created_at, kind = kind, content = content,
        tags = Json.encodeToString(kotlinx.serialization.serializer<List<List<String>>>(), tags), sig = sig,
    ).toNostrEvent()!!

    private fun sent(kind: Int) = relays.published.map { it.second }.filter { it.kind == kind }.distinctBy { it.id }
    private suspend fun awaitSent(kind: Int, count: Int = 1): NostrEvent {
        waitFor("kind $kind, $count times") { sent(kind).size >= count }
        return sent(kind).last()
    }

    /** Everything a relay was told that names [reply], other than what a message relay was asked. */
    private fun publicTraces(reply: NostrEvent) =
        relays.published.filter { (_, e) -> e.toJson().contains(reply.id) }.map { (host, e) -> "kind ${e.kind} on $host" } +
            relays.asked.filter { (host, text) -> host != inboxHost && text.contains(reply.id) }.map { "asked ${it.first}: ${it.second}" }

    private fun askedPublicly(sub: String, id: String) = relays.asked.any { (host, text) ->
        host != inboxHost && text.contains("\"$sub") && text.contains(id)
    }

    // ---- pins and lists --------------------------------------------------------

    @Test fun `a private reply isn't pinned, and one pinned earlier can be taken off`() = runBlocking {
        val phone = phone()
        val post = post()
        val reply = privateReply(post)
        val old = privateReply(post, "pinned by an earlier version")
        phone.events.seedFromObjectBox(listOf(post, reply, old))
        relays.events += "*" to me.signEvent(Nip51.KIND_PIN_LIST, "", listOf(listOf("e", old.id)), now)
        phone.ask(Nip51.KIND_PIN_LIST)
        assertEquals(setOf(old.id), phone.pins.getPinnedIds().toSet())

        phone.actions.togglePin(reply.id)
        delay(1_500)
        phone.actions.togglePin(post.id)
        waitFor("the public post is pinned") { sent(Nip51.KIND_PIN_LIST).any { it.toJson().contains(post.id) } }
        phone.actions.togglePin(old.id)
        waitFor("the earlier one is off") { sent(Nip51.KIND_PIN_LIST).any { !it.toJson().contains(old.id) } }
        assertEquals(emptyList<String>(), publicTraces(reply))
    }

    @Test fun `a private reply is only added to a list that is encrypted`() = runBlocking {
        val phone = phone()
        val post = post()
        val reply = privateReply(post)
        phone.events.seedFromObjectBox(listOf(post, reply))
        relays.events += "*" to me.signEvent(
            Nip51.KIND_BOOKMARK_SET, "", listOf(listOf("d", "open"), listOf("title", "Open"), listOf("e", "1".repeat(64))), now,
        )
        relays.events += "*" to me.signEvent(
            Nip51.KIND_BOOKMARK_SET, me.nip44Encrypt(Nip51.buildPrivateContent(listOf(listOf("e", "2".repeat(64)))), me.pubkeyHex),
            listOf(listOf("d", "hidden")), now,
        )
        phone.ask(Nip51.KIND_BOOKMARK_SET, Nip51.KIND_BOOKMARK_LIST)
        waitFor("both sets") { phone.bookmarkSets.getSet(me.pubkeyHex, "hidden") != null && phone.bookmarkSets.getSet(me.pubkeyHex, "open") != null }

        phone.crud.addNoteToBookmarkSet("open", reply.id)
        phone.crud.changeBookmark(reply.id, add = true)
        delay(1_500)
        phone.crud.addNoteToBookmarkSet("open", post.id)
        phone.crud.changeBookmark(post.id, add = true)
        waitFor("the public post in the open set") { sent(Nip51.KIND_BOOKMARK_SET).any { it.toJson().contains(post.id) } }
        waitFor("the public post in the bookmarks") { sent(Nip51.KIND_BOOKMARK_LIST).any { it.toJson().contains(post.id) } }

        phone.crud.addNoteToBookmarkSet("hidden", reply.id)
        waitFor("the encrypted set has it") { phone.bookmarkSets.getSet(me.pubkeyHex, "hidden")!!.eventIds.contains(reply.id) }
        waitFor("the encrypted set is published") { sent(Nip51.KIND_BOOKMARK_SET).any { listOf("d", "hidden") in it.tags } }
        assertEquals(emptyList<String>(), publicTraces(reply))
    }

    // ---- deleting ---------------------------------------------------------------

    /** As the message relay delivers the member's own copy. */
    private fun OwnListsPhone.arrives(reply: NostrEvent) {
        val rumor = Nip17.Rumor(reply.pubkey, reply.created_at, 1, reply.content, reply.tags)
        assertEquals(reply.id, Nip17.computeRumorId(rumor))
        EventRouter::class.java.getDeclaredMethod("handlePrivateReply", Nip17.Rumor::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(router, rumor, pubkey)
    }

    @Test fun `deleting a private reply tells nobody, and it stays gone`() = runBlocking {
        val storage = PhoneStorage()
        val phone = phone(storage)
        val post = post()
        val reply = privateReply(post)
        phone.events.seedFromObjectBox(listOf(post))
        phone.arrives(reply)
        assertNotNull(phone.events.getEvent(reply.id))

        phone.actions.deleteEvent(reply.id, 1)
        waitFor("the member is told") { phone.deletedOnPhone.replayCache.isNotEmpty() }
        assertNull(phone.events.getEvent(reply.id))

        // A public one is still deleted publicly, so the relays were listening.
        phone.actions.deleteEvent(post.id, 1)
        assertTrue(awaitSent(5).toJson().contains(post.id))
        assertEquals(1, sent(5).size)

        phone.arrives(reply)
        assertNull("sent again", phone.events.getEvent(reply.id))
        phone.close()

        val restarted = phone(storage)
        restarted.events.seedFromObjectBox(listOf(reply.savedAndReadAgain()))
        assertEquals("after a restart", 0, restarted.events.getCacheSize())
        restarted.arrives(reply)
        assertEquals("sent again after a restart", 0, restarted.events.getCacheSize())
        assertEquals("and not counted", 0, restarted.events.getReplyCount(post.id))
        restarted.events.cacheEvent(reply) // as when another account on the phone saved it again
        assertNull("still saved for somebody else", restarted.events.getEvent(reply.id))
        assertTrue("its id is still private", restarted.events.isPrivate(reply.id))

        val deleted = restarted.events.deletedEventsRepo!!
        deleted.reload("c".repeat(64))
        assertFalse("another account didn't delete it", deleted.isDeleted(reply))
        deleted.reload(me.pubkeyHex)
        restarted.arrives(reply)
        assertNull("after another account", restarted.events.getEvent(reply.id))
        assertEquals(emptyList<String>(), publicTraces(reply))
    }

    // ---- requests by id ------------------------------------------------------------

    private fun OwnListsPhone.fetcher() =
        MetadataFetcher(pool, outbox, SubscriptionManager(pool), profiles, events, scope, Dispatchers.Default)

    private suspend fun OwnListsPhone.openThread(id: String): ThreadViewModel = withContext(Dispatchers.Main) {
        ThreadViewModel().also {
            it.loadThread(id, events, pool, outbox, SubscriptionManager(pool), fetcher(), topRelayUrls = listOf(top))
        }
    }

    @Test fun `no relay is asked about a private reply in an open thread`() = runBlocking {
        val phone = phone()
        val root = post()
        val answer = post("a public answer", listOf(listOf("e", root.id, "", "root"), listOf("p", root.pubkey)))
        val reply = privateReply(root).savedAndReadAgain()
        phone.events.seedFromObjectBox(listOf(root, answer, reply))
        phone.events.addReplyCount(root.id, answer.id)
        phone.events.addReplyCount(root.id, reply.id)

        // Opened on the private reply itself, as from Notifications, and on the post.
        for (id in listOf(reply.id, root.id)) {
            relays.asked.clear()
            val thread = phone.openThread(id)
            waitFor("replies are asked for") { askedPublicly("thread-replies", root.id) }
            waitFor("reactions to the post are asked for") { askedPublicly("thread-reactions", root.id) }
            waitFor("reactions to the public answer are asked for") { askedPublicly("thread-reactions-1", answer.id) }
            delay(300)
            assertEquals(emptyList<String>(), publicTraces(reply))
            assertTrue("it's still shown", thread.flatThread.value.any { it is ThreadItem.Post && it.event.id == reply.id })
            thread.viewModelScope.cancel()
        }
    }

    @Test fun `a thread whose first post is nowhere doesn't ask about the private reply instead`() = runBlocking {
        val phone = phone()
        val root = post()
        val reply = privateReply(root).savedAndReadAgain()
        phone.events.seedFromObjectBox(listOf(reply))
        val thread = phone.openThread(reply.id)
        waitFor("the post is asked for") { askedPublicly("thread-root", root.id) }
        withTimeout(20_000) { thread.isLoading.first { !it } }
        delay(1_000)
        assertEquals(emptyList<String>(), publicTraces(reply))
        thread.viewModelScope.cancel()
    }

    @Test fun `a deleted private reply isn't looked for on public relays`() = runBlocking {
        val phone = phone()
        val reply = privateReply(post())
        phone.events.seedFromObjectBox(listOf(reply))
        phone.events.deleteFromPhone(reply.id)
        val missing = "f".repeat(64)
        val fetcher = phone.fetcher()
        for (id in listOf(reply.id, missing)) {
            fetcher.requestQuotedEvent(id, listOf(top))
            fetcher.requestOwnEvent(id)
        }
        waitFor("the public ones are asked for") { askedPublicly("quote-", missing) && askedPublicly("own-", missing) }
        assertEquals(emptyList<String>(), publicTraces(reply))
    }

    @Test fun `opening a list doesn't ask about a deleted private reply in it`() = runBlocking {
        val phone = phone()
        val reply = privateReply(post())
        val missing = "f".repeat(64)
        phone.events.seedFromObjectBox(listOf(reply))
        val entries = me.nip44Encrypt(Nip51.buildPrivateContent(listOf(listOf("e", reply.id), listOf("e", missing))), me.pubkeyHex)
        relays.events += "*" to me.signEvent(Nip51.KIND_BOOKMARK_SET, entries, listOf(listOf("d", "hidden")), now)
        relays.events += "*" to me.signEvent(Nip51.KIND_BOOKMARK_LIST, entries, emptyList(), now)
        phone.ask(Nip51.KIND_BOOKMARK_SET, Nip51.KIND_BOOKMARK_LIST)
        waitFor("both lists have it") {
            phone.bookmarkSets.getSet(me.pubkeyHex, "hidden")?.eventIds?.contains(reply.id) == true &&
                reply.id in phone.bookmarks.getBookmarkedIds()
        }
        phone.actions.deleteEvent(reply.id, 1)

        phone.crud.fetchBookmarkSetEvents("hidden")
        waitFor("the set's other post is asked for") { askedPublicly("fetch-bkset-hidden", missing) }
        phone.crud.fetchBookmarkEvents()
        waitFor("the other bookmark is asked for") { askedPublicly("fetch-bookmarks", missing) }
        phone.recipes.migrateLegacyBookmarks(setOf(reply.id, missing))
        assertTrue("the start's look for recipes among them", askedPublicly("recipe-bm-migrate-", missing))
        assertEquals(emptyList<String>(), publicTraces(reply))
    }

    private fun scoreBoard() = withoutConstructor(RelayScoreBoard::class.java, "scoredRelays" to emptyList<Any>())

    @Test fun `answers are only looked for to the member's public posts`() = runBlocking {
        val phone = phone()
        val public = me.signEvent(1, "a public post of the member", emptyList(), now)
        val reply = privateReply(post()).savedAndReadAgain()
        phone.events.seedFromObjectBox(listOf(public, reply))
        val notifications = withoutConstructor(NotificationRepository::class.java)
        val startup = withoutConstructor(
            StartupCoordinator::class.java,
            "eventRepo" to phone.events, "eventRouter" to phone.router, "notifRepo" to notifications, "relayPool" to phone.pool,
            "relayScoreBoard" to scoreBoard(), "subManager" to SubscriptionManager(phone.pool), "scope" to scope,
        )
        startup.refreshNotifRepliesEtag(phone.pubkey)
        waitFor("answers and quotes are asked for") {
            askedPublicly("notif-replies-etag", public.id) && askedPublicly("notif-quotes-qtag", public.id)
        }
        assertEquals(emptyList<String>(), publicTraces(reply))
        assertEquals("both are still known as the member's own", setOf(public.id, reply.id), phone.router.myOwnEventIds)
        assertEquals(setOf(public.id, reply.id), notifications.myOwnEventIds)
    }

    @Test fun `only message relays are asked about private replies in Notifications`() = runBlocking {
        val phone = phone()
        val public = post("a public answer", listOf(listOf("p", me.pubkeyHex)))
        val reply = NostrEvent.createUnsigned(author.pubkey.toHex(), 1, "made-up private words", listOf(listOf("p", me.pubkeyHex)), now)
        phone.events.seedFromObjectBox(listOf(public, reply))
        fun shown(event: NostrEvent) = "reply:${event.id}" to
            NotificationGroup.ReplyNotification("reply:${event.id}", event.pubkey, event.id, null, latestTimestamp = event.created_at)
        val notifications = withoutConstructor(
            NotificationRepository::class.java, "lock" to Any(), "groupMap" to mutableMapOf(shown(public), shown(reply)),
        )
        val feed = withoutConstructor(
            FeedSubscriptionManager::class.java,
            "eventRepo" to phone.events, "notifRepo" to notifications, "relayPool" to phone.pool, "outboxRouter" to phone.outbox,
            "relayScoreBoard" to scoreBoard(), "activeEngagementSubIds" to CopyOnWriteArrayList<String>(),
        )
        feed.subscribeNotifEngagement()
        waitFor("the public one is asked about") {
            askedPublicly("engage-notif", public.id) && askedPublicly("engage-notif-zap", public.id)
        }
        waitFor("the message relay is asked about both") {
            relays.asked.any { (host, text) -> host == inboxHost && text.contains(public.id) && text.contains(reply.id) }
        }
        assertEquals(emptyList<String>(), publicTraces(reply))
    }

    @Test fun `a saved private post isn't put in a feed`() {
        val phone = phone()
        val tags = listOf(listOf("t", "foodstr"))
        val private = NostrEvent.createUnsigned(me.pubkeyHex, 1, "made-up #foodstr", tags, now)
        val public = post("public #foodstr", tags)
        phone.events.seedFromObjectBox(listOf(private, public))
        assertEquals(listOf(public.id), phone.events.cachedFoodNotes().map { it.id })
    }

    // ---- drafts of an answer ------------------------------------------------------

    private val noStore = object : UnsentGroceryStore {
        override fun read(author: String): String? = null
        override fun write(author: String, text: String?) = Unit
    }

    /** The app's composer. Its texts are their numbers here. */
    private fun OwnListsPhone.composer(saved: SavedStateHandle = SavedStateHandle()): ComposeViewModel =
        ComposeViewModel(app, saved, keys, blossom, noStore) { id, _ -> "$id" }.also {
            it.init(profiles, contacts, pool, events, relayListRepo = relayLists)
            composers += it
        }

    @Suppress("UNCHECKED_CAST")
    private fun ComposeViewModel.write(text: String) =
        (ComposeViewModel::class.java.getDeclaredField("_content").apply { isAccessible = true }.get(this) as MutableStateFlow<TextFieldValue>)
            .let { it.value = TextFieldValue(text) }

    private suspend fun savedDraft(count: Int): Nip37.Draft {
        val event = awaitSent(Nip37.KIND_DRAFT, count)
        assertEquals("nothing public says more than that it's a draft", setOf("d", "k"), event.tags.map { it[0] }.toSet())
        assertFalse(event.toJson().contains("private_reply"))
        return Nip37.parseDraft(event, me.nip44Decrypt(event.content, me.pubkeyHex))!!
    }

    /** As the Drafts screen opens it: what it answers is the saved post, or a stand-in. */
    private fun OwnListsPhone.open(draft: Nip37.Draft): ComposeViewModel = composer().also {
        val target = Nip37.extractReplyTargetContext(draft)
        it.loadDraft(draft)
        it.configureForReply(target?.let { t -> events.getEvent(t.eventId) ?: t.stubEvent })
    }

    private fun ComposeViewModel.switch() = privateReply.value to privateReplyLocked.value

    private val off = false to false
    private val on = true to false
    private val lockedOn = true to true

    @Test fun `a draft remembers whether the answer was private`() = runBlocking {
        val phone = phone()
        val otherPhone = phone()
        val post = post()
        val private = privateReply(post)
        phone.events.seedFromObjectBox(listOf(post, private))
        var count = 0
        for ((what, target, turnOn, expected) in listOf(
            Case("a private answer to a public post", post, true, on),
            Case("a public answer to a public post", post, false, off),
            Case("an answer to a private reply", private, false, lockedOn),
        )) {
            val composer = phone.composer()
            // Left before the screen set the switch: what is answered decides too.
            if (target != private) composer.configureForReply(target)
            if (turnOn) composer.togglePrivateReply()
            composer.write("made-up answer")
            composer.saveDraft(phone.pool, target, me)
            val draft = savedDraft(++count)
            assertEquals(what, expected.first, draft.privateReply)
            assertEquals(what, expected, phone.open(draft).switch())
            // Where the post isn't found, what the draft says still holds.
            assertEquals("$what, on another phone", expected, otherPhone.open(draft).switch())
        }
    }

    @Test fun `a draft of a comment on a recipe is kept like any other answer`() = runBlocking {
        val phone = phone()
        val recipe = NostrEvent.create(
            author.privkey, author.pubkey, 30023, "## Ingredients\n- made-up\n\n## Directions\n1. Stir.",
            listOf(listOf("d", "made:up"), listOf("title", "Made-up"), listOf("t", "zapcooking")), now,
        )
        phone.events.seedFromObjectBox(listOf(recipe))
        var count = 0
        for (turnOn in listOf(true, false)) for (known in listOf(true, false)) {
            val what = "private: $turnOn, on the phone: $known"
            val composer = phone.composer().also { it.recipeComments = true }
            composer.configureForReply(recipe)
            if (turnOn) composer.togglePrivateReply()
            composer.write("made-up comment")
            composer.saveDraft(phone.pool, recipe, me)
            val draft = savedDraft(++count)
            assertEquals(what, 1111 to turnOn, draft.kind to draft.privateReply)
            assertTrue(what, draft.isEditable(recipeComments = true))

            val answered = recipe.takeIf { known } ?: Nip37.extractReplyTargetContext(draft)!!.stubEvent
            val opened = phone.composer().also { it.recipeComments = true }
            opened.loadDraft(draft)
            opened.configureForReply(answered)
            assertEquals(what, turnOn to false, opened.switch())
            opened.write("made-up comment, changed")
            opened.saveDraft(phone.pool, answered, me)
            val again = savedDraft(++count)
            assertEquals(what, draft.dTag, again.dTag)
            assertEquals(what, 1111 to turnOn, again.kind to again.privateReply)
            assertEquals(what, draft.tags.map { it.take(2) }, again.tags.map { it.take(2) })
        }
    }

    private data class Case(val what: String, val target: NostrEvent, val turnOn: Boolean, val expected: Pair<Boolean, Boolean>)

    @Test fun `a draft of an answer from an earlier version opens with the switch on`() = runBlocking {
        val phone = phone()
        val post = post()
        val private = privateReply(post)
        phone.events.seedFromObjectBox(listOf(post, private))
        fun old(target: NostrEvent) = Nip37.Draft("old", 1, "made-up answer", listOf(listOf("e", target.id, "", "root"), listOf("p", target.pubkey)), now)
        val opened = phone.open(old(post))
        assertEquals("a public post", on, opened.switch())
        opened.togglePrivateReply()
        assertEquals("the member can turn it off", off, opened.switch())
        assertEquals("a private reply", lockedOn, phone.open(old(private)).switch())
        assertEquals("a post that isn't found", on, phone.open(old(post("not here"))).switch())
        assertEquals("not an answer", off, phone.open(Nip37.Draft("own", 1, "made-up note", emptyList(), now)).switch())
    }

    @Test fun `turning only the switch saves the draft again`() = runBlocking {
        val phone = phone()
        val post = post()
        phone.events.seedFromObjectBox(listOf(post))
        val composer = phone.composer()
        composer.write("made-up answer")
        composer.saveDraft(phone.pool, post, me)
        assertEquals(false, savedDraft(1).privateReply)
        composer.togglePrivateReply()
        composer.saveDraft(phone.pool, post, me)
        assertEquals(true, savedDraft(2).privateReply)
    }

    @Test fun `a draft that isn't an answer says nothing about it`() = runBlocking {
        val phone = phone()
        val composer = phone.composer()
        composer.write("made-up note")
        composer.saveDraft(phone.pool, null, me)
        assertNull(savedDraft(1).privateReply)
        assertTrue(privateReply(post()).isUnsignedPrivate())
    }

    // ---- Android closes the app, or rebuilds the screen --------------------------------

    /** What Android gives the app back. */
    private fun SavedStateHandle.afterAppWasClosed() = SavedStateHandle(keys().associateWith { get<Any?>(it) })

    @Test fun `what is answered comes back with the text, and so does the switch`() {
        val phone = phone()
        val post = post()
        for (target in listOf(post, privateReply(post))) {
            val saved = SavedStateHandle()
            val composer = phone.composer(saved)
            composer.answered.replyTo = target
            composer.clear() // as every button that opens the composer does, in this order
            composer.configureForReply(target)
            if (!composer.privateReply.value) composer.togglePrivateReply()

            val back = phone.composer(saved.afterAppWasClosed())
            assertEquals(target, back.answered.replyTo)
            assertTrue(back.privateReply.value)
        }
        val saved = SavedStateHandle()
        AnsweredPost(saved).quoteTo = post
        assertEquals(post, AnsweredPost(saved.afterAppWasClosed()).quoteTo)
        AnsweredPost(saved).quoteTo = null
        assertTrue("a new note answers nothing", AnsweredPost(saved.afterAppWasClosed()).isEmpty)
    }

    @Test fun `a very long post comes back without its text`() {
        val saved = SavedStateHandle()
        val long = post("x".repeat(200_000), listOf(listOf("d", "made-up")))
        AnsweredPost(saved).replyTo = long
        assertEquals(long.copy(content = ""), AnsweredPost(saved.afterAppWasClosed()).replyTo)
    }

    @Test fun `a very long recipe that comes back without its text is still answered as a recipe`() {
        val saved = SavedStateHandle()
        val recipe = NostrEvent.create(
            author.privkey, author.pubkey, 30023,
            "## Ingredients\n- made-up\n\n## Directions\n" + (1..100).joinToString("\n") { "$it. " + "x".repeat(2_000) },
            listOf(listOf("d", "made-up"), listOf("title", "Made-up"), listOf("t", "zapcooking")), now,
        )
        AnsweredPost(saved).replyTo = recipe
        val back = AnsweredPost(saved.afterAppWasClosed()).replyTo!!
        assertEquals("", back.content)
        assertEquals(1111, buildDraftReplyTags(recipe, recipeComments = true).first)
        assertEquals(buildDraftReplyTags(recipe, recipeComments = true), buildDraftReplyTags(back, recipeComments = true))
    }

    /** Whether [ComposeViewModel.publish] takes the text. */
    private suspend fun OwnListsPhone.publishes(composer: ComposeViewModel): Boolean = withContext(Dispatchers.Main) {
        composer.publish(pool, composer.answered.replyTo, composer.answered.quoteTo, signer = me)
        composer.publishing.value.also { if (it) composer.cancelPublish() }
    }

    @Test fun `an answer whose post is gone isn't published or saved as an ordinary note`() = runBlocking {
        val phone = phone()
        InterfacePreferences(phone.app).setPostUndoTimerForReplies(true) // so that nothing goes out in this test
        fun opened(vararg kept: Pair<String, Any?>) = phone.composer(SavedStateHandle(mapOf(*kept))).also { it.write("made-up answer") }
        val post = post()
        for ((what, composer) in listOf(
            "an answer" to opened("draft_reply_to" to ""),
            "a quote" to opened("draft_quote_to" to "not a post"),
            "a private answer without any post" to opened("draft_private_reply" to true),
        )) {
            // As the screen asks when it opens.
            assertTrue(what, composer.refusesWithoutPost(null, null))
            assertEquals("$what, the member is told at once", "${R.string.error_answered_post_missing}", composer.error.value)
            assertFalse(what, phone.publishes(composer))
            composer.saveDraft(phone.pool, composer.answered.replyTo, me, composer.answered.quoteTo)
            assertNull("$what, saved", LastDraftCache(phone.app).getContent(me.pubkeyHex))
            assertEquals("the text stays", "made-up answer", composer.content.value.text)
        }
        assertFalse("nothing to tell", phone.composer().refusesWithoutPost(null, null))
        assertFalse("nothing to tell", opened("draft_reply_to" to post.toJson()).refusesWithoutPost(post, null))
        assertTrue("an answer", phone.publishes(opened("draft_reply_to" to post.toJson(), "draft_private_reply" to true)))
        assertTrue("an ordinary note", phone.publishes(opened()))
        delay(1_000)
        assertEquals(emptyList<NostrEvent>(), sent(Nip37.KIND_DRAFT))
    }

    // ---- who the answered post is by ---------------------------------------------------

    /** Opens the draft as the Drafts screen does, on a phone without the post, and sends it. */
    private suspend fun OwnListsPhone.answerFrom(draft: Nip37.Draft): ComposeViewModel {
        val composer = ComposeViewModel(app, SavedStateHandle(), keys, blossom, noStore) { id, _ -> "$id" }.also {
            it.init(profiles, contacts, pool, events, dmRepo = DmRepository(pubkeyHex = me.pubkeyHex), relayListRepo = relayLists)
            composers += it
        }
        composer.answered.replyTo = Nip37.extractReplyTargetContext(draft)!!.stubEvent
        composer.loadDraft(draft)
        composer.configureForReply(composer.answered.replyTo)
        send(composer)
        return composer
    }

    /** How many parts of the app listen to what relays send. */
    private val listeners get() = (relays.pool.relayEvents as MutableSharedFlow<*>).subscriptionCount
    /** [listeners] just before an answer is sent. */
    @Volatile private var listenersBefore = 0

    private suspend fun OwnListsPhone.send(composer: ComposeViewModel) {
        listenersBefore = listeners.value
        withContext(Dispatchers.Main) { composer.publish(pool, composer.answered.replyTo, signer = me, outboxRouter = outbox) }
        withTimeout(40_000) { composer.publishing.first { !it } }
    }

    private fun oldDraft(of: NostrEvent, vararg p: String) = Nip37.Draft(
        "old", 1, "made-up answer", listOf(listOf("e", of.id, "", "root")) + p.map { listOf("p", it) }, now,
    )

    private fun authorHasAnInbox() {
        // DmRelayLookup asks before it listens, and only the first copy of an event is passed on.
        // So the relays wait until it listens, for 10 seconds at most.
        relays.sendsFirst = { name ->
            if (name.startsWith("dm_relay_")) runBlocking {
                withTimeoutOrNull(10_000) { listeners.first { it > listenersBefore } }
            }
            emptyList()
        }
        relays.events += "*" to NostrEvent.create(author.privkey, author.pubkey, 10050, "", listOf(listOf("relay", inbox)), now)
    }

    private fun wrapsFor(pubkey: String) = sent(1059).filter { e -> e.tags.any { it.take(2) == listOf("p", pubkey) } }

    @Test fun `an older draft that names someone else is corrected before it is sent privately`() = runBlocking {
        authorHasAnInbox()
        val mentioned = Keys.generate().pubkey.toHex()
        val post = post()
        relays.events += "*" to post
        val phone = phone()
        val composer = phone.answerFrom(oldDraft(post, mentioned, post.pubkey))
        assertEquals("${R.string.error_answered_someone_else}", composer.error.value)
        assertEquals("the right name shows", post, composer.answered.replyTo)
        assertEquals("made-up answer", composer.content.value.text)
        assertTrue(composer.privateReply.value)
        assertEquals(emptyList<NostrEvent>(), sent(1059) + sent(1))

        phone.send(composer)
        waitFor("it goes to the author") { wrapsFor(post.pubkey).size == 1 }
        assertEquals("to nobody else", emptyList<NostrEvent>(), wrapsFor(mentioned))
        assertEquals("nothing public", emptyList<NostrEvent>(), sent(1))
    }

    @Test fun `an older draft whose post is found under the same name is sent at once`() = runBlocking {
        authorHasAnInbox()
        val post = post()
        relays.events += "*" to post
        phone().answerFrom(oldDraft(post, post.pubkey))
        waitFor("it goes to the author") { wrapsFor(post.pubkey).size == 1 }
    }

    @Test fun `a private answer whose connection drops is sent again, only to the message relay`() = runBlocking {
        authorHasAnInbox()
        val post = post()
        relays.events += "*" to post
        relays.takes = { _, _ -> true }
        val dropped = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        relays.dropsAfter = { it.kind == 1059 && dropped.add(it.id) }
        phone().answerFrom(oldDraft(post, post.pubkey))
        fun arrivals() = relays.published.filter { it.second.kind == 1059 }
        waitFor("the answer and the member's own copy, again") {
            arrivals().groupBy { it.second.id }.let { it.size == 2 && it.values.all { copies -> copies.size > 1 } }
        }
        delay(1_000)
        assertEquals(setOf(inboxHost), arrivals().map { it.first }.toSet())
        assertEquals("nothing public", emptyList<NostrEvent>(), sent(1) + sent(1111))
    }

    @Test fun `an older draft whose post is nowhere isn't sent privately`() = runBlocking {
        authorHasAnInbox()
        val other = post().copy(content = "changed")
        relays.events += "*" to other
        val composer = phone().answerFrom(oldDraft(other, other.pubkey))
        assertEquals("${R.string.error_answered_post_missing}", composer.error.value)
        assertEquals("made-up answer", composer.content.value.text)
        assertEquals(emptyList<NostrEvent>(), sent(1059) + sent(1))
    }

    @Test fun `a recipe is named by its author, so nothing has to be looked up`() {
        fun standIn(kind: Int) = NostrEvent("a".repeat(64), author.pubkey.toHex(), 0L, kind, emptyList(), "", "")
        assertFalse(isStandIn(standIn(30023)))
        assertTrue(isStandIn(standIn(1)))
        assertTrue(isStandIn(standIn(1111)))
        assertFalse(isStandIn(post()))
    }

    // ---- ZC-SEC-130: drafts of an answer to a private reply, on a phone without it ----

    /** What the author sent the member privately. */
    private fun received(to: NostrEvent) = NostrEvent.createUnsigned(
        author.pubkey.toHex(), 1, "made-up private words", listOf(listOf("e", to.id, "", "root"), listOf("p", me.pubkeyHex)), now + 1,
    )

    /** The member's own private answer to [to], as this version writes it. */
    private fun ownAnswer(to: NostrEvent) = NostrEvent.createUnsigned(
        me.pubkeyHex, 1, "made-up private words", listOf(listOf("e", to.id, "", "root", to.pubkey), listOf("p", to.pubkey)), now + 1,
    )

    /** Saves the draft of an answer on a phone that has [target], as the [count]th draft sent. */
    private suspend fun OwnListsPhone.draftTo(target: NostrEvent, count: Int): Nip37.Draft {
        events.seedFromObjectBox(listOf(target))
        val composer = composer()
        composer.configureForReply(target)
        composer.write("made-up answer")
        composer.saveDraft(pool, target, me)
        return savedDraft(count)
    }

    private fun assertNobodyWasAskedFor(post: NostrEvent) =
        assertEquals(emptyList<String>(), relays.asked.filter { it.second.contains(post.id) }.map { "${it.first}: ${it.second}" })

    @Test fun `the draft says that the post was private and who gets the answer`() = runBlocking {
        val phone = phone()
        val post = post()
        val to = Nip37.PrivateAnswer(author.pubkey.toHex())
        assertEquals("someone else's reply", to, phone.draftTo(received(post), 1).privateAnswer)
        assertEquals("the member's own goes to the other person", to, phone.draftTo(ownAnswer(post), 2).privateAnswer)
        assertNull("a public post", phone.draftTo(post, 3).privateAnswer)
        val event = sent(Nip37.KIND_DRAFT).first()
        assertFalse("only in the encrypted part", event.toJson().contains(author.pubkey.toHex()) || event.toJson().contains("answers_private"))
    }

    @Test fun `on another phone it stays private, asks no relay for the post, and goes only to the person saved`() = runBlocking {
        authorHasAnInbox()
        val first = phone()
        val post = post()
        val targets = listOf("someone else's reply" to received(post), "the member's own" to ownAnswer(post))
        for ((before, case) in targets.withIndex()) {
            val (what, target) = case
            val draft = first.draftTo(target, 2 * before + 1)

            val other = phone()
            val opened = other.open(draft)
            assertEquals(what, lockedOn, opened.switch())
            opened.togglePrivateReply()
            assertEquals("$what, it can't be turned off", lockedOn, opened.switch())

            opened.write("made-up answer, changed")
            val standIn = Nip37.extractReplyTargetContext(draft)!!.stubEvent
            opened.saveDraft(other.pool, standIn, me)
            val again = savedDraft(2 * before + 2)
            assertEquals("$what, saved again", draft.privateAnswer to true, again.privateAnswer to again.privateReply)
            fun answered(d: Nip37.Draft) = d.tags.filter { it[0] == "e" }.map { it.take(2) }
            assertEquals("$what, saved again", answered(draft), answered(again))

            val sent = other.answerFrom(again)
            assertNull(what, sent.error.value)
            waitFor("$what: it goes to the person") { wrapsFor(author.pubkey.toHex()).size == before + 1 }
            delay(500)
            assertEquals("$what, and the member's own copy", 2 * (before + 1), sent(1059).size)
            assertEquals("$what, nothing public", emptyList<NostrEvent>(), sent(1) + sent(1111))
            assertNobodyWasAskedFor(target)

            // An ordinary draft right after it, in the same composer.
            opened.loadDraft(Nip37.Draft("own", 1, "made-up note", emptyList(), now))
            assertEquals("$what, the next draft", off, opened.switch())
            opened.configureForReply(null)
            assertEquals("$what, the next draft", off, opened.switch())
        }
    }

    @Test fun `an answer to a public post, opened after a locked one, can be made public`() = runBlocking {
        val phone = phone()
        val post = post()
        val locked = phone.draftTo(received(post), 1)
        val public = phone.draftTo(post, 2)
        val other = phone()
        val composer = other.open(locked)
        assertEquals(lockedOn, composer.switch())
        composer.loadDraft(public)
        composer.configureForReply(Nip37.extractReplyTargetContext(public)!!.stubEvent)
        assertEquals(off, composer.switch())
        composer.togglePrivateReply()
        composer.togglePrivateReply()
        assertEquals(off, composer.switch())
    }

    @Test fun `without a usable person in it the text stays, locked, and nothing is sent`() = runBlocking {
        authorHasAnInbox()
        val post = post()
        val target = received(post)
        val person = author.pubkey.toHex()
        fun inner(recipient: String?) = Nip37.serializeDraftContent(
            me.pubkeyHex, 1, "made-up answer", listOf(listOf("e", target.id, "", "root"), listOf("p", person)),
            privateReply = true, privateAnswer = Nip37.PrivateAnswer(recipient),
        )
        suspend fun draft(recipient: String?, change: (NostrEvent) -> NostrEvent = { it }): Nip37.Draft {
            val json = inner(recipient)
            val event = me.signEvent(Nip37.KIND_DRAFT, me.nip44Encrypt(json, me.pubkeyHex), Nip37.buildDraftTags("made-up", 1))
            return Nip37.parseDraft(change(event), json)!!
        }
        assertEquals("a good one is read", person, draft(person).privateAnswer!!.recipient)
        for ((what, draft) in listOf(
            "missing" to draft(null),
            "too short" to draft(person.dropLast(1)),
            "not a key" to draft("z".repeat(64)),
            "the member" to draft(me.pubkeyHex),
            "not signed by the member" to draft(person) { it.withSignature("0".repeat(128)) },
        )) {
            assertEquals(what, Nip37.PrivateAnswer(null), draft.privateAnswer)
            val composer = phone().answerFrom(draft)
            assertEquals(what, "${R.string.error_private_reply_recipient}", composer.error.value)
            assertEquals("$what, the text stays", "made-up answer", composer.content.value.text)
            assertEquals(what, lockedOn, composer.switch())
        }
        delay(500)
        assertEquals(emptyList<NostrEvent>(), sent(1059) + sent(1))
        assertNobodyWasAskedFor(target)
    }

    @Test fun `the switch is right as soon as a draft is open, before the screen is up`() = runBlocking {
        val phone = phone()
        val post = post()
        val locked = phone.draftTo(received(post), 1)
        val public = phone.draftTo(post, 2)
        val composer = phone().composer()
        composer.loadDraft(locked)
        assertEquals(lockedOn, composer.switch())
        composer.togglePrivateReply()
        assertEquals("it can't be turned off", lockedOn, composer.switch())
        composer.loadDraft(public)
        assertEquals("the next draft", off, composer.switch())
    }

    @Test fun `it stays locked, with the same person, when Android closes the app`() = runBlocking {
        val target = received(post())
        val draft = phone().draftTo(target, 1)
        val other = phone()
        val saved = SavedStateHandle()
        val standIn = Nip37.extractReplyTargetContext(draft)!!.stubEvent
        val composer = other.composer(saved)
        composer.answered.replyTo = standIn
        composer.loadDraft(draft)
        val back = other.composer(saved.afterAppWasClosed())
        back.configureForReply(back.answered.replyTo)
        assertEquals(lockedOn, back.switch())
        assertEquals(draft.privateAnswer, back.answered.privateAnswerTo(standIn))
        assertNull("for that post only", back.answered.privateAnswerTo(post()))
        back.clear()
        assertNull(back.answered.privateAnswerTo(standIn))
    }

    @Test fun `it stays locked, with the same person, when it's kept because no relay took it`() = runBlocking {
        val target = received(post())
        val draft = phone().draftTo(target, 1)
        val standIn = Nip37.extractReplyTargetContext(draft)!!.stubEvent
        val kept = KeptPost(
            text = "made-up answer", replyTo = standIn.toJson(), privateReply = true, privateReplyLocked = true,
            privateRecipient = draft.privateAnswer!!.recipient,
        )
        for (post in listOf(kept, kept.copy(privateRecipient = null))) {
            val composer = phone().composer()
            composer.keptPosts.ready(me.pubkeyHex)
            composer.keptPosts.keep(me.pubkeyHex, post).notSent()
            assertNotNull(withContext(Dispatchers.Main) { composer.restoreKept(me, standIn, null) })
            composer.configureForReply(standIn)
            assertEquals(lockedOn, composer.switch())
            assertEquals(Nip37.PrivateAnswer(post.privateRecipient), composer.answered.privateAnswerTo(standIn))
        }
    }

    @Test fun `opening the draft of an ordinary note turns the switch off`() {
        val phone = phone()
        val composer = phone.composer(SavedStateHandle(mapOf("draft_private_reply" to true)))
        composer.loadDraft(Nip37.Draft("own", 1, "made-up note", emptyList(), now))
        assertEquals(off, composer.switch())
        assertFalse(composer.answered.isMissing(null, null))
    }
}
