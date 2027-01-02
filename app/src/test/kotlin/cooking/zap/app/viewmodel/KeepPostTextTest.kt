package cooking.zap.app.viewmodel

import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cooking.zap.app.R
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip13
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.QueuedEvent
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.KeptPost
import cooking.zap.app.repo.PostProgress
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.UnsentGroceryStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * The composer with the real relay pool and proof of work: the text stays on the phone until a relay
 * has the post, whatever the signer app or the relays do.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeepPostTextTest {
    private val ownWork = OwnWork(this)
    @get:Rule val limit: Timeout = Timeout.seconds(180)

    private companion object {
        const val MAIN = "main-of-this-test"
    }

    private class Store : UnsentGroceryStore {
        val files = ConcurrentHashMap<String, String>()
        /** Threads that used a file. */
        val threads = ConcurrentHashMap.newKeySet<Thread>()
        /** How long a write takes. */
        @Volatile var slowMs = 0L
        override fun read(author: String): String? = files[author].also { threads += Thread.currentThread() }
        override fun write(author: String, text: String?) {
            threads += Thread.currentThread()
            Thread.sleep(slowMs)
            if (text == null) files.remove(author) else files[author] = text
        }
    }

    /** A signer app: it can turn a request down, or take its time. */
    private class SignerApp(private val inner: NostrSigner) : NostrSigner by inner {
        @Volatile var refusal: Exception? = null
        @Volatile var hold: CompletableDeferred<Unit>? = null
        /** Kinds it was asked to sign, and -1 for each time it was asked to encrypt. */
        val asked = CopyOnWriteArrayList<Int>()
        @Volatile var whenAsked: () -> Unit = {}

        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
            asked += kind
            whenAsked()
            hold?.await()
            refusal?.let { throw it }
            return inner.signEvent(kind, content, tags, createdAt)
        }

        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String): String {
            asked += -1
            refusal?.let { throw it }
            return inner.nip44Encrypt(plaintext, peerPubkeyHex)
        }
    }

    private val main = Executors.newSingleThreadExecutor { Thread(it, MAIN) }.asCoroutineDispatcher()
    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("kept-posts").toFile()
    private val keys = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val signer = SignerApp(keys)
    private val storage = PhoneStorage()
    private val store = Store()
    private val apps = ArrayList<App>()

    /** The app after a start. */
    private inner class App(confirmMs: Long) : AutoCloseable {
        val phone = OwnListsPhone(relays, keys, storage, dir).also { ownWork.of("OwnListsPhone", it.scope) }
        val powPrefs = PowPreferences(phone.app).also { it.setNoteDifficulty(8) }
        /** One for the whole app. */
        val deleted = phone.events.deletedEventsRepo!!
        val vm = ownWork.of(ComposeViewModel(phone.app, SavedStateHandle(), phone.keys, phone.blossom, store, confirmMs) { id, detail -> "$id $detail" })
        val pow = PowManager(powPrefs, relays.pool, phone.outbox, phone.events, vm.viewModelScope)

        init {
            InterfacePreferences(phone.app).setPostUndoTimerEnabled(false)
        }

        val notice get() = vm.keptPosts.notice.value
        suspend fun awaitNotice(): KeptPost = withTimeout(20_000) { vm.keptPosts.notice.first { it != null }!! }

        suspend fun open(replyTo: NostrEvent? = null, quoteTo: NostrEvent? = null): KeptPost? = ui {
            vm.clear()
            vm.restoreKept(signer, replyTo, quoteTo)
        }

        suspend fun type(text: String) = ui { vm.updateContent(TextFieldValue(text)) }

        suspend fun publish(replyTo: NostrEvent? = null, quoteTo: NostrEvent? = null, pow: Boolean = true) = ui {
            vm.initPowState(pow)
            vm.publish(
                relays.pool, replyTo, quoteTo, outboxRouter = phone.outbox, signer = signer,
                powManager = this.pow, powPrefs = powPrefs,
            )
        }

        /** The composer closes. */
        suspend fun leave(replyTo: NostrEvent? = null) = ui { vm.saveDraft(relays.pool, replyTo, signer) }

        val dms = DmRepository(pubkeyHex = keys.pubkeyHex)

        suspend fun start() = ui {
            vm.init(phone.profiles, phone.contacts, relays.pool, phone.events, dmRepo = dms, relayListRepo = phone.relayLists)
            vm.showKeptPosts(signer, relays.pool, deleted)
            vm.keptPosts.ready(keys.pubkeyHex)
        }

        fun draftGone(id: String) = deleted.deletionTimeForAddress(Nip37.KIND_DRAFT, keys.pubkeyHex, id) != null

        override fun close() {
            vm.viewModelScope.cancel()
            phone.close()
        }
    }

    private suspend fun <T> ui(block: suspend () -> T): T = withContext(Dispatchers.Main) { block() }
    private suspend fun app(confirmMs: Long = 10_000) = App(confirmMs).also { apps += it; it.start() }
    private suspend fun until(what: String, check: () -> Boolean) {
        runCatching { withTimeout(20_000) { while (!check()) delay(20) } }.onFailure { throw AssertionError("never: $what", it) }
    }

    private fun posts() = relays.published.map { it.second }.filter { it.kind == 1 }.distinctBy { it.id }
    private fun drafts() = relays.published.map { it.second }.filter { it.kind == Nip37.KIND_DRAFT }.distinctBy { it.id }

    @Before fun setUp() {
        Dispatchers.setMain(main)
        relays.takes = { _, _ -> true }
        connect()
    }

    private fun connect() = runBlocking {
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } }
    }

    @After fun tearDown() {
        apps.forEach { it.close() }
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
        main.close()
    }

    @Test fun `a post that is approved goes out once, and only then its draft is deleted`() = runBlocking {
        val app = app()
        app.type("Leek soup")
        app.leave()
        val draft = app.vm.currentDraftId!!
        until("draft saved") { drafts().size == 1 }

        signer.hold = CompletableDeferred()
        app.publish()
        until("signer asked") { 1 in signer.asked }
        assertEquals("the composer closed", "", app.vm.content.value.text)
        assertFalse("draft deleted before the post was signed", app.draftGone(draft))
        assertNull("offered while it's on its way", app.open())
        signer.hold!!.complete(Unit)

        until("draft deleted") { app.draftGone(draft) && drafts().size == 2 }
        assertEquals(listOf("Leek soup"), posts().map { it.content })
        assertNull(app.notice)
        until("nothing kept") { store.files.isEmpty() }
        assertNull(app.open())
    }

    @Test fun `a post the signer turns down is kept without asking it again`() = runBlocking {
        for (refusal in listOf(SignerRejectedException("no"), SignerCancelledException("closed"))) for (pow in listOf(true, false)) {
            val name = "${refusal.message} $pow"
            val text = "Leek soup, $name" // the same words in the same second would be the same event
            val savedBefore = drafts().size
            val app = app()
            app.type("Leek soup")
            app.leave()
            val draft = app.vm.currentDraftId!!
            until("$name: draft saved") { drafts().size == savedBefore + 1 }
            app.type(text)
            signer.asked.clear()
            signer.refusal = refusal

            app.publish(pow = pow)
            assertEquals(name, KeptPost.State.NOT_SENT, app.awaitNotice().state)
            app.leave()
            assertEquals("$name: only asked for the post", listOf(1), signer.asked.toList())
            assertFalse(name, app.draftGone(draft))

            // Also after a restart, and then it goes out once.
            app.close()
            signer.refusal = null
            val again = app()
            assertEquals(name, KeptPost.State.NOT_SENT, again.awaitNotice().state)
            val before = posts().size
            assertEquals(name, text, again.open()?.text)
            assertEquals(name, text, again.vm.content.value.text)
            assertEquals("$name: sent by itself", before, posts().size)
            again.publish(pow = pow)
            until("$name: published") { posts().size == before + 1 && store.files.isEmpty() }
            until("$name: draft deleted") { again.draftGone(draft) && drafts().size == savedBefore + 2 }
            assertNull(name, again.notice)
            again.close()
        }
    }

    @Test fun `stopping proof of work keeps the text`() = runBlocking {
        val app = app()
        app.powPrefs.setNoteDifficulty(32)
        app.type("Leek soup")
        app.publish()
        until("mining") { app.pow.isBusy }
        ui { app.pow.cancel() }
        assertEquals("Leek soup" to KeptPost.State.NOT_SENT, app.awaitNotice().let { it.text to it.state })
        assertEquals("Leek soup", app.open()?.text)
        assertEquals(0, posts().size)
    }

    @Test fun `a second post that stops the first one doesn't lose it`() = runBlocking {
        val app = app()
        app.powPrefs.setNoteDifficulty(32)
        app.type("First")
        app.publish()
        until("mining") { app.pow.isBusy }
        app.powPrefs.setNoteDifficulty(8)
        assertNull(app.open())
        app.type("Second")
        app.publish()
        assertEquals("First", app.awaitNotice().text)
        until("second published") { posts().any { it.content == "Second" } }
        until("second confirmed") { "Second" !in store.files.values.joinToString() }
        assertEquals("First", app.open()?.text)
        assertEquals(listOf("Second"), posts().map { it.content })
    }

    @Test fun `without a relay the text stays`() = runBlocking {
        relays.pool.updateRelays(emptyList())
        val app = app()
        app.type("Leek soup")
        app.publish()
        assertEquals("Leek soup" to KeptPost.State.NOT_SENT, app.awaitNotice().let { it.text to it.state })
        connect()
        delay(500)
        assertEquals("sent by itself", 0, posts().size)
        assertEquals("Leek soup", app.open()?.text)
    }

    @Test fun `a post that wasn't published doesn't go out once the relays are back`() = runBlocking {
        for (pow in listOf(true, false)) {
            relays.pool.updateRelays(emptyList())
            relays.all = FakeRelays.Mode.DOWN
            relays.pool.updateRelays(RelayConfig.DEFAULTS)
            delay(500)
            val app = app()
            val before = posts().size
            app.type("Leek soup $pow")
            val start = System.currentTimeMillis()
            app.publish(pow = pow)
            assertEquals(KeptPost.State.NOT_SENT, app.awaitNotice().state)
            assertTrue("the relays had their 5 seconds", System.currentTimeMillis() - start >= 5_000)

            relays.all = FakeRelays.Mode.ANSWERS
            withTimeout(30_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } }
            delay(1_000)
            assertEquals("sent by itself", before, posts().size)
            assertEquals("Leek soup $pow", app.open()?.text)
            app.publish(pow = pow)
            until("published") { store.files.isEmpty() }
            assertEquals(before + 1, posts().size)
            assertNull(app.notice)
            app.close()
        }
    }

    @Test fun `the pool knows whether a post that waited went out`() = runBlocking {
        relays.pool.updateRelays(emptyList())
        relays.all = FakeRelays.Mode.DOWN
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        delay(500)
        val (stays, goes) = listOf("Rye bread", "Leek soup").map { ClientMessage.event(keys.signEvent(1, it)) }
        val stopped = relays.pool.followQueued(stays)
        val waiting = relays.pool.followQueued(goes)
        assertEquals(0, relays.pool.sendToWriteRelays(stays))
        assertEquals(0, relays.pool.sendToWriteRelays(goes))
        assertTrue("nothing went out", stopped.withdraw())
        relays.all = FakeRelays.Mode.ANSWERS
        relays.pool.ensureWriteRelaysConnected()
        until("went out") { posts().isNotEmpty() }
        assertFalse("too late", waiting.withdraw())
        delay(1_000)
        assertEquals(listOf("Leek soup"), posts().map { it.content })
        assertTrue(stopped.withdraw())
        stopped.done()
        waiting.done()
    }

    /** What a relay that waited for a connection says when the post is taken back. */
    private class Waited(val gone: Boolean) : QueuedEvent {
        var followed = true
        override fun withdraw() = !gone
        override fun done() { followed = false }
    }

    @Test fun `a post one relay got at the last moment counts as sent, also when it's stopped then`() = runBlocking {
        val steps = ArrayList<String>()
        val progress = object : PostProgress {
            override suspend fun kept() = Unit
            override suspend fun sending(event: NostrEvent) { steps += "sending" }
            override fun sent() { steps += "sent" }
            override fun notSent() { steps += "not sent" }
        }
        val event = keys.signEvent(1, "Leek soup")
        for (gone in listOf(true, false)) for (stopped in listOf(false, true)) {
            steps.clear()
            val waited = Waited(gone)
            val result = runCatching {
                sendSignedNote(event, null, send = { 0 }, reconnect = { if (stopped) error("stopped") else 0 }, trackPublish = { _, _ -> }, progress = progress, queued = waited)
            }
            assertEquals("$gone $stopped", listOf("sending", if (gone) "sent" else "not sent"), steps.distinct())
            assertEquals(stopped, result.isFailure)
            if (!stopped) assertEquals(if (gone) 1 else 0, result.getOrThrow())
            assertFalse(waited.followed)
        }
    }

    @Test fun `a relay that never answers, and one that answers late`() = runBlocking {
        relays.takes = { _, _ -> null }
        val app = app(confirmMs = 500)
        app.type("Leek soup")
        app.publish()
        assertEquals(KeptPost.State.NOT_CONFIRMED, app.awaitNotice().state)
        until("arrived") { posts().size == 1 }
        delay(1_000)
        assertNotNull("still said", app.notice)
        // The member checks their profile, and a relay has the post.
        relays.events += "*" to posts().single()
        app.phone.askForEvents(1)
        until("message gone") { app.notice == null }
        assertNull(app.open())
        assertEquals(1, posts().size)

        relays.takes = { _, _ -> Thread.sleep(2_000); true }
        app.type("Rye bread")
        app.publish()
        assertEquals("Rye bread" to KeptPost.State.NOT_CONFIRMED, app.awaitNotice().let { it.text to it.state })
        until("late answer") { app.notice == null }
        until("nothing kept") { store.files.isEmpty() }
        assertEquals(2, posts().size)
    }

    @Test fun `posting the same again after a lost answer can't publish it twice`() = runBlocking {
        val cook = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
        val dish = cook.signEvent(1, "What did you cook?")
        for (pow in listOf(true, false)) for (answer in listOf(null, dish)) {
            val name = "$pow ${answer != null}"
            relays.published.clear()
            signer.asked.clear()
            relays.takes = { _, _ -> null }
            val app = app(confirmMs = 500)
            app.open(replyTo = answer)
            app.type("Leek soup, $name #soup")
            app.publish(replyTo = answer, pow = pow)
            assertEquals(name, KeptPost.State.NOT_CONFIRMED, app.awaitNotice().state)
            val first = posts().single()
            app.close()

            // The member opens the app later, and posts it again. Now a relay answers.
            relays.takes = { _, _ -> true }
            val again = app()
            delay(1_100) // signed now, it would be another event
            assertEquals(name, "Leek soup, $name #soup", again.open(replyTo = answer)?.text)
            again.publish(replyTo = answer, pow = pow)
            until("$name: nothing kept") { store.files.isEmpty() }
            assertEquals(name, listOf(first.id), posts().map { it.id })
            assertTrue("$name: sent again", relays.published.count { it.second.id == first.id } > RelayConfig.DEFAULTS.size)
            assertEquals("$name: signed once", listOf(1), signer.asked.toList())
            until("$name: the composer is free") { !again.vm.publishing.value }
            again.close()
        }
    }

    @Test fun `another text, or proof of work after all, is another post`() = runBlocking {
        relays.takes = { _, _ -> null }
        val app = app(confirmMs = 500)
        app.type("Leek soup")
        app.publish(pow = false)
        app.awaitNotice()
        app.open()
        app.type("Leek soup with dill")
        app.publish(pow = false)
        until("the new text") { posts().size == 2 }
        app.awaitNotice()
        app.open()
        // A relay may have turned it down for that.
        app.publish(pow = true)
        until("the mined one") { posts().size == 3 }
        assertEquals(listOf("Leek soup", "Leek soup with dill", "Leek soup with dill"), posts().map { it.content })
        assertEquals(listOf(false, false, true), posts().map { post -> post.tags.any { it[0] == "nonce" } })
    }

    @Test fun `a post deleted after a lost answer isn't sent again, the same words are a new post`() = runBlocking {
        for (pow in listOf(true, false)) {
            relays.published.clear()
            relays.takes = { _, _ -> null }
            val app = app(confirmMs = 500)
            app.open()
            app.type("Leek soup, $pow")
            app.publish(pow = pow)
            app.awaitNotice()
            val first = posts().single()
            app.deleted.markDeleted(listOf(first.id), keys.pubkeyHex)
            relays.takes = { _, _ -> true }
            delay(1_100)
            app.open()
            app.publish(pow = pow)
            until("$pow: nothing kept") { store.files.isEmpty() }
            val (old, new) = posts()
            assertEquals("$pow", listOf(first.id, first.content), listOf(old.id, new.content))
            assertFalse("$pow: the new one shows", app.deleted.isDeleted(new))
            assertEquals("$pow: the deleted one went out once", RelayConfig.DEFAULTS.size, relays.published.count { it.second.id == first.id })
            app.close()
        }
    }

    @Test fun `with more proof of work than before it's another post, with less it's the same`() = runBlocking {
        relays.takes = { _, _ -> null }
        val app = app(confirmMs = 500)
        app.type("Leek soup")
        for ((before, tried) in listOf(8 to 1, 12 to 2, 9 to 2).withIndex()) {
            val (bits, posts) = tried
            app.powPrefs.setNoteDifficulty(bits)
            app.publish()
            until("$bits: it's sent") { relays.published.count { it.second.kind == 1 } == (before + 1) * RelayConfig.DEFAULTS.size }
            app.awaitNotice()
            assertEquals("$bits", posts, posts().size)
            app.open()
        }
        assertEquals(listOf(8, 12), posts().map { Nip13.getCommittedDifficulty(it) })
    }

    private val recipe = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }.let { cook ->
        runBlocking {
            cook.signEvent(
                30023, "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
                listOf(listOf("d", "pasta"), listOf("title", "Pasta"), listOf("t", "zapcooking")),
            )
        }
    }

    @Test fun `a recipe comment deleted after a lost answer isn't sent again either`() = runBlocking {
        fun comments() = relays.published.map { it.second }.filter { it.kind == 1111 }.distinctBy { it.id }
        relays.takes = { _, _ -> null }
        val app = app(confirmMs = 500)
        app.vm.recipeComments = true
        app.vm.recipeCommentTimeoutMs = 500
        app.open(replyTo = recipe)
        app.type("Nice")
        for ((before, deleted) in listOf(false, false, true).withIndex()) {
            if (deleted) app.deleted.markDeleted(comments().map { it.id }, keys.pubkeyHex)
            delay(1_100)
            app.publish(replyTo = recipe, pow = false)
            until("$before: it's sent") { relays.published.count { it.second.kind == 1111 } == (before + 1) * RelayConfig.DEFAULTS.size }
            until("$before: no answer") { !app.vm.publishing.value }
            assertEquals("$before", if (deleted) 2 else 1, comments().size)
        }
    }

    @Test fun `an answer that became another kind is another post`() = runBlocking {
        relays.takes = { _, _ -> null }
        val app = app(confirmMs = 500)
        app.open(replyTo = recipe)
        app.type("Nice")
        app.publish(replyTo = recipe, pow = false)
        app.awaitNotice()
        app.vm.recipeComments = true
        app.vm.recipeCommentTimeoutMs = 500
        app.open(replyTo = recipe)
        app.publish(replyTo = recipe, pow = false)
        until("the comment") { relays.published.any { it.second.kind == 1111 } }
        assertEquals(1, posts().size)
    }

    @Test fun `a relay that says no doesn't count`() = runBlocking {
        relays.takes = { _, _ -> false }
        val app = app(confirmMs = 500)
        app.type("Leek soup")
        app.publish()
        assertEquals(KeptPost.State.NOT_CONFIRMED, app.awaitNotice().state)
        assertEquals("Leek soup", app.open()?.text)
    }

    @Test fun `an answer comes back as an answer, with its mentions, photos and options`() = runBlocking {
        val cook = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
        val dish = cook.signEvent(1, "What did you cook?")
        val app = app()
        app.type("@Fay soup #leek")
        ui {
            app.vm.attachGif("https://example.com/soup.gif", 20.0, 10.0, "A pot of soup")
            app.vm.toggleExplicit()
            app.vm.javaClass.getDeclaredField("_mentions").apply { isAccessible = true }.let {
                @Suppress("UNCHECKED_CAST")
                (it.get(app.vm) as kotlinx.coroutines.flow.MutableStateFlow<List<Mention>>).value = listOf(Mention(0, 4, cook.pubkeyHex))
            }
        }
        signer.refusal = SignerCancelledException("closed")
        app.publish(replyTo = dish)
        app.awaitNotice()
        app.close()

        signer.refusal = null
        val again = app()
        // Opened for a new post: it is still an answer.
        val kept = again.open()!!
        assertEquals(dish, kept.replyEvent())
        assertEquals("@Fay soup #leek", again.vm.content.value.text)
        assertEquals(listOf(Mention(0, 4, cook.pubkeyHex)), again.vm.mentions.value)
        assertEquals(listOf("https://example.com/soup.gif"), again.vm.uploadedUrls.value)
        assertEquals("A pot of soup", again.vm.altTexts.value.values.single())
        assertTrue(again.vm.explicit.value)
        again.publish(replyTo = kept.replyEvent())
        until("published") { posts().size == 1 }
        val post = posts().single()
        assertTrue(post.tags.any { it[0] == "e" && it[1] == dish.id })
        assertTrue(post.tags.any { it[0] == "t" && it[1] == "leek" })
        assertTrue(post.tags.any { it[0] == "content-warning" })
        assertTrue(post.content.startsWith("nostr:nprofile1"))
        until("nothing kept") { store.files.isEmpty() }
    }

    @Test fun `a private answer comes back as a private answer`() = runBlocking {
        val app = app()
        val rumor = NostrEvent.createUnsigned("c".repeat(64), 1, "Between us", emptyList(), 1_800_000_000)
        app.vm.keptPosts.keep(keys.pubkeyHex, KeptPost(text = "Sure", replyTo = rumor.toJson(), privateReply = true, privateReplyLocked = true)).kept()
        app.close()
        val again = app()
        val kept = again.open()!!
        ui { again.vm.configureForReply(kept.replyEvent()) }
        assertTrue(again.vm.privateReply.value)
        assertTrue(again.vm.privateReplyLocked.value)
        ui { again.vm.togglePrivateReply() }
        assertTrue(again.vm.privateReply.value)
        assertNull("the next composer isn't locked", again.open(replyTo = keys.signEvent(1, "Public")))
        assertFalse(again.vm.privateReplyLocked.value)
    }

    @Test fun `changes to a kept post stay on the phone, and emptying or discarding it removes it`() = runBlocking {
        val app = app()
        signer.refusal = SignerRejectedException("no")
        app.type("Leek soup")
        app.publish()
        val post = app.awaitNotice()
        app.vm.keptPosts.noticeSeen(keys.pubkeyHex, post)
        signer.refusal = null
        signer.asked.clear()

        app.open()
        assertTrue(app.vm.restoredDraft.value)
        app.type("Leek soup with dill")
        app.leave()
        assertEquals("Leek soup with dill", app.open()?.text)
        assertEquals(emptyList<Int>(), signer.asked.toList())
        assertNull(app.notice)
        ui { app.vm.discardRestoredDraft(relays.pool, signer) }
        assertEquals("", app.vm.content.value.text)
        assertNull(app.open())
        until("nothing kept") { store.files.isEmpty() }
    }

    @Test fun `Undo gives the text back and says nothing`() = runBlocking {
        val app = app()
        InterfacePreferences(app.phone.app).setPostUndoTimerEnabled(true)
        app.type("Leek soup")
        app.publish()
        until("kept while it counts down") { store.files.isNotEmpty() }
        ui { app.vm.cancelPublish() }
        assertEquals("Leek soup", app.vm.content.value.text)
        assertNull(app.notice)
        until("nothing kept") { store.files.isEmpty() }
        assertEquals(0, posts().size)
    }

    @Test fun `the text is on the phone before the signer is asked, and files are never used on the main thread`() = runBlocking {
        for (pow in listOf(true, false)) {
            val app = app()
            store.slowMs = 300
            var thereWhenAsked: String? = null
            signer.whenAsked = { if (thereWhenAsked == null) thereWhenAsked = store.files.values.joinToString() }
            app.type("Leek soup $pow")
            app.publish(pow = pow)
            until("published $pow") { posts().any { it.content == "Leek soup $pow" } }
            assertTrue("kept first, $pow", "Leek soup $pow" in thereWhenAsked!!)
            store.slowMs = 0
            until("nothing kept") { store.files.isEmpty() }
            app.close()
        }
        assertTrue(store.threads.isNotEmpty())
        assertEquals("on the main thread", emptyList<String>(), store.threads.map { it.name }.filter { it.startsWith(MAIN) })
    }

    @Test fun `a private reply is kept until a relay has it, and has its own message`() = runBlocking {
        val fay = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
        val dish = fay.signEvent(1, "What did you cook?")
        val inbox = "wss://inbox.example.com"
        fun wraps() = relays.published.filter { (on, event) -> on == "inbox.example.com" && event.kind == 1059 }.map { it.second }.distinctBy { it.id }
        suspend fun App.reply(text: String) {
            dms.cacheDmRelays(fay.pubkeyHex, listOf(inbox))
            open(replyTo = dish)
            type(text)
            ui { if (!vm.privateReply.value) vm.togglePrivateReply() }
            publish(replyTo = dish)
        }

        // The relay takes it: once, and nothing is said.
        val app = app(confirmMs = 1_000)
        app.reply("Leek soup")
        until("arrived") { wraps().size == 1 }
        until("nothing kept") { store.files.isEmpty() }
        delay(1_500)
        assertNull(app.notice)
        assertEquals("nothing public", 0, posts().size)

        // It doesn't answer.
        relays.takes = { host, _ -> if (host == "inbox.example.com") null else true }
        app.reply("With dill")
        val post = app.awaitNotice()
        assertEquals(2, wraps().size)
        assertEquals(KeptPost.State.NOT_CONFIRMED, post.state)
        assertTrue(post.privateReply)
        assertEquals(R.string.private_reply_kept_not_confirmed, keptPostText(post))
        assertEquals(R.string.post_kept_not_confirmed, keptPostText(post.copy(privateReply = false)))
        assertEquals(R.string.post_kept_not_sent, keptPostText(post.copy(state = KeptPost.State.NOT_SENT)))
        app.vm.keptPosts.drop(keys.pubkeyHex, post.id)

        // The signer says no.
        relays.takes = { _, _ -> true }
        signer.refusal = SignerRejectedException("no")
        app.reply("With leeks")
        assertEquals(KeptPost.State.NOT_SENT, app.awaitNotice().state)
        assertEquals(2, wraps().size)
        assertEquals("With leeks", app.open(replyTo = dish)?.text)
        assertTrue(app.vm.privateReply.value)
        assertEquals("nothing public", 0, posts().size)
    }
}
