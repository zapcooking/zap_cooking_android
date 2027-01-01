package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.repo.UnsentGroceryStore
import cooking.zap.app.repo.WaitingDraftSender
import cooking.zap.app.repo.WaitingDrafts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Drafts saved, sent and deleted while no relay is connected (#478). */
@OptIn(ExperimentalCoroutinesApi::class)
class WaitingDraftsTest {
    private val host = "nos.lol"
    private val ann = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val bob = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val post = NostrEvent.createUnsigned("c".repeat(64), 1, "what's for dinner?", emptyList(), 50).withSignature("0".repeat(128))

    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("waiting-drafts").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    /** Both accounts are on the phone, and Ann's is open. */
    private val keys = KeyRepository(app).apply { for (who in listOf(bob, ann)) savePubkeyOnly(who.pubkeyHex, null) }
    private val waiting = WaitingDrafts(app, keys)
    private val relays = FakeRelays()
    private val ownWork = OwnWork(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sender = WaitingDraftSender(waiting, relays.pool, scope, Dispatchers.Default) { keys.getPubkeyHex() }

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        relays.takes = { _, _ -> true }
        relays.all = FakeRelays.Mode.DOWN
        relays.pool.updateRelays(listOf(RelayConfig("wss://$host", read = true, write = true)))
        sender.start()
    }

    @After fun down() {
        ownWork.of("scope", scope)
        ownWork.cancel()
        relays.close()
        dir.deleteRecursively()
        ownWork.endThenResetMain()
    }

    private fun connect() {
        relays.all = FakeRelays.Mode.ANSWERS
        runBlocking { assertTrue(relays.pool.ensureWriteRelaysConnected(20_000) > 0) }
    }

    private fun until(what: String, done: () -> Boolean) = runBlocking {
        assertNotNull(what, withTimeoutOrNull(20_000) { while (!done()) delay(20) })
    }

    private fun composer() = ComposeViewModel(app, SavedStateHandle()).apply {
        init(ProfileRepository(app), ContactRepository(app), relays.pool, EventRepository())
        // As the app does once it's open: a draft is deleted when a relay has its post.
        showKeptPosts(ann, relays.pool, DeletedEventsRepository(app, ann.pubkeyHex))
        ownWork.of(this)
    }

    /** Writes an answer and leaves the composer. */
    private fun leave(text: String = "soup", signer: NostrSigner = ann, vm: ComposeViewModel = composer()): ComposeViewModel {
        vm.updateContent(TextFieldValue(text))
        vm.saveDraft(relays.pool, post, signer)
        return vm
    }

    private fun held(author: NostrSigner = ann) = waiting.of(author.pubkeyHex)

    private fun text(event: NostrEvent, signer: NostrSigner = ann) = runBlocking {
        Nip37.parseDraft(event, signer.nip44Decrypt(event.content, signer.pubkeyHex))!!.content
    }

    private fun drafts() = relays.published.map { it.second }.filter { it.kind == Nip37.KIND_DRAFT }

    private fun list(signer: NostrSigner = ann, vm: DraftsViewModel = DraftsViewModel(app).also { ownWork.of(it) }): DraftsViewModel {
        vm.loadDrafts(relays.pool, signer)
        return vm
    }

    private fun DraftsViewModel.shows(vararg texts: String) =
        until("${texts.toList()} in Drafts, not ${drafts.value.map { it.content }}") { drafts.value.map { it.content }.toSet() == texts.toSet() }

    @Test fun `an answer left without a connection waits encrypted, and is in Drafts with its post after a restart`() {
        leave("soup tonight")
        until("kept") { held().isNotEmpty() }
        val stored = files.getValue(WaitingDrafts.PREFS_NAME).all.values.single() as String
        assertFalse("its text isn't readable on the phone", "soup" in stored || post.id in stored)
        assertTrue(held().single().verifySignature())
        val vm = list()
        vm.shows("soup tonight")
        assertEquals(post.id, Nip37.extractReplyTargetContext(vm.drafts.value.single())?.eventId)
    }

    @Test fun `it goes to a relay once when one connects, and stops waiting`() {
        leave("soup tonight")
        until("kept") { held().isNotEmpty() }
        connect()
        until("the relay's yes") { held().isEmpty() }
        assertEquals("soup tonight", text(drafts().single()))
        list().shows("soup tonight")
        runBlocking { delay(2_500) }
        assertEquals(1, drafts().size)
    }

    @Test fun `with a connection it is sent at once and doesn't stay on the phone`() {
        connect()
        leave()
        until("sent") { drafts().isNotEmpty() }
        until("the relay's yes") { held().isEmpty() }
        assertEquals(1, drafts().size)
    }

    @Test fun `a relay that refuses it doesn't end the wait`() {
        relays.takes = { _, _ -> false }
        leave()
        until("kept") { held().isNotEmpty() }
        connect()
        until("sent") { drafts().isNotEmpty() }
        runBlocking { delay(1_000) }
        assertEquals("soup", text(held().single()))
        relays.takes = { _, _ -> true }
        sender.resume()
        until("the relay's yes") { held().isEmpty() }
    }

    @Test fun `a relay that says nothing doesn't end the wait`() {
        relays.takes = { _, _ -> null }
        connect()
        leave()
        until("sent") { drafts().isNotEmpty() }
        runBlocking { delay(1_000) }
        assertEquals(1, held().size)
    }

    @Test fun `only the newest version waits`() {
        val vm = leave("soup")
        until("kept") { held().isNotEmpty() }
        leave("soup and bread", vm = vm)
        until("replaced") { text(held().single()) == "soup and bread" }
        connect()
        until("the relay's yes") { held().isEmpty() }
        assertEquals(listOf("soup and bread"), drafts().map { text(it) })
    }

    @Test fun `an answer to an older version doesn't end the wait of a newer one`() = runBlocking {
        val old = signed("a", "soup", 100)
        val new = signed("a", "stew", 200)
        assertEquals(WaitingDrafts.Kept.YES, waiting.keep(new))
        waiting.keep(old)
        assertEquals("kept late, but older", new.id, held().single().id)
        waiting.confirmed(old.id)
        waiting.relayHas(old)
        assertEquals(new.id, held().single().id)
        waiting.confirmed(new.id)
        assertEquals(emptyList<NostrEvent>(), held())
    }

    @Test fun `a draft deleted while it was being signed isn't kept`() = runBlocking {
        assertEquals(WaitingDrafts.Kept.DELETED, waiting.keep(signed("a", "soup", 100)) { true })
        assertEquals(emptyList<NostrEvent>(), held())
    }

    @Test fun `deleted from the list while it waits, its text never goes out and it stays away`() {
        leave()
        until("kept") { held().isNotEmpty() }
        val vm = list()
        vm.shows("soup")
        vm.deleteDraft(vm.drafts.value.single().dTag, relays.pool, ann)
        until("the delete waits") { held().singleOrNull()?.content == "" }
        list().also { runBlocking { delay(1_000) } }.shows()
        connect()
        until("the relay's yes") { held().isEmpty() }
        assertEquals(listOf(""), drafts().map { it.content })
        list().also { runBlocking { delay(1_000) } }.shows()
    }

    @Test fun `published while it waits, only the post and a delete go out`() {
        leave()
        until("kept") { held().isNotEmpty() }
        val draft = list().also { it.shows("soup") }.drafts.value.single()
        connect()
        val vm = composer()
        vm.initPowState(false)
        vm.loadDraft(draft)
        vm.publish(relays.pool, replyTo = post, signer = ann)
        until("the answer") { relays.published.any { it.second.kind == 1 && it.second.content == "soup" } }
        until("the delete") { drafts().any { it.content == "" } }
        until("nothing waits") { held().isEmpty() }
        list().also { runBlocking { delay(1_000) } }.shows()
    }

    /** The composer after a restart, with [posts] published before it, by the draft each came from. No relay answered in time. */
    private suspend fun composerWithSentPosts(signer: NostrSigner, posts: Map<String, NostrEvent>): ComposeViewModel {
        val store = object : UnsentGroceryStore {
            override fun read(author: String): String? = if (author == ann.pubkeyHex) posts.entries.joinToString(",", "[", "]") { (draft, sent) ->
                """{"id":"k-$draft","state":"SENT","eventId":"${sent.id}","text":"${sent.content}","draftId":"$draft"}"""
            } else null
            override fun write(author: String, text: String?) {}
        }
        val vm = ComposeViewModel(app, SavedStateHandle(), KeyRepository(app), BlossomRepository(app, ann.pubkeyHex), store) { id, _ -> "$id" }
        ownWork.of(vm)
        vm.showKeptPosts(signer, relays.pool, DeletedEventsRepository(app, ann.pubkeyHex))
        vm.keptPosts.ready(ann.pubkeyHex)
        return vm
    }

    @Test fun `once a relay turns out to have an earlier post, its draft stops waiting without a question to the signer`() = runBlocking {
        waiting.keep(signed("a", "soup", 100))
        waiting.keep(signed("b", "bread", 100))
        val sent = ann.signEvent(1, "soup")
        val asked = AtomicInteger()
        val signer = object : NostrSigner by ann {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                asked.incrementAndGet()
                return ann.signEvent(kind, content, tags, createdAt)
            }
        }
        val vm = composerWithSentPosts(signer, mapOf("a" to sent))
        assertEquals(2, held().size)
        vm.keptPosts.confirmed(sent.id)
        until("no longer waiting") { held().size == 1 }
        assertEquals("bread", text(held().single()))
        delay(300)
        assertEquals(0, asked.get())
    }

    /** The member deleted the draft offline before the app found its post on a relay. A relay may still have the text. */
    @Test fun `a delete that waits still goes out when its post turns out to be on a relay`() = runBlocking {
        waiting.keep(signed("a", "soup", 100))
        waiting.keep(ann.signEvent(Nip37.KIND_DRAFT, "", Nip37.buildDraftTags("a", 1), 200))
        waiting.keep(signed("b", "bread", 100))
        val soup = ann.signEvent(1, "soup")
        val bread = ann.signEvent(1, "bread")
        val vm = composerWithSentPosts(ann, mapOf("a" to soup, "b" to bread))
        assertEquals(2, held().size)
        vm.keptPosts.confirmed(soup.id)
        vm.keptPosts.confirmed(bread.id)
        until("only the delete waits") { held().map { it.content } == listOf("") }
        connect()
        until("the delete") { drafts().any { it.content == "" } }
        until("nothing waits") { held().isEmpty() }
        assertTrue("the text isn't sent", drafts().all { it.content == "" })
    }

    @Test fun `a draft whose post fails after proof of work still waits`() {
        leave()
        until("kept") { held().isNotEmpty() }
        val draft = list().also { it.shows("soup") }.drafts.value.single()
        val refuses = object : NostrSigner by ann {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                if (kind == 1) throw SignerRejectedException("no")
                return ann.signEvent(kind, content, tags, createdAt)
            }
        }
        val prefs = PowPreferences(app).apply { setNoteDifficulty(8) }
        val pow = PowManager(prefs, relays.pool, relays.outboxRouter("c".repeat(64)), EventRepository(), scope)
        val vm = composer()
        vm.initPowState(true)
        vm.loadDraft(draft)
        vm.publish(relays.pool, replyTo = post, signer = refuses, powManager = pow, powPrefs = prefs)
        until("the post failed") { pow.status.value is PowStatus.Failed }
        assertEquals("soup", text(held().single()))
    }

    @Test fun `a newer version on a relay ends the wait, a forged one doesn't`() = runBlocking {
        waiting.keep(signed("a", "soup", 100))
        relays.events += host to signed("a", "", 200, raw = "").copy(sig = "0".repeat(128))
        connect()
        // Without the sender's own yes, which would end the wait as well.
        scope.cancel()
        waiting.keep(signed("a", "soup", 100))
        list()
        delay(2_000)
        assertEquals(1, held().size)
        relays.events += host to signed("a", "stew", 300)
        list().shows("stew")
        until("no longer waiting") { held().isEmpty() }
    }

    @Test fun `each account has its own`() {
        leave("ann's soup", ann)
        leave("bob's bread", bob)
        until("kept") { held(ann).isNotEmpty() && held(bob).isNotEmpty() }
        val vm = list(ann)
        vm.shows("ann's soup")
        list(bob, vm).shows("bob's bread")
        // Until the composers have stopped waiting for a relay, so that only the sender is left.
        runBlocking { delay(3_000) }
        connect()
        until("ann's was sent") { held(ann).isEmpty() }
        runBlocking { delay(1_000) }
        assertEquals(listOf(ann.pubkeyHex), drafts().map { it.pubkey })
        assertEquals("bob's still waits", 1, held(bob).size)
        keys.switchToAccount(bob.pubkeyHex)
        sender.resume()
        until("bob's was sent") { held(bob).isEmpty() }
    }

    @Test fun `logging out removes that account's and no other's`() {
        leave("ann's soup", ann)
        leave("bob's bread", bob)
        until("kept") { held(ann).isNotEmpty() && held(bob).isNotEmpty() }
        waiting.clear(ann.pubkeyHex)
        assertEquals(emptyList<NostrEvent>(), held(ann))
        assertEquals(1, held(bob).size)
        waiting.clearAll()
        assertEquals(emptyList<NostrEvent>(), held(bob))
    }

    /** As the app does: the relays of the account that was open go first, those of [who] come last. */
    private fun open(who: NostrSigner, on: String) {
        relays.pool.disconnectAll()
        keys.switchToAccount(who.pubkeyHex)
        relays.modes[on] = FakeRelays.Mode.ANSWERS
        relays.pool.updateRelays(listOf(RelayConfig("wss://$on", read = true, write = true)))
        runBlocking { assertTrue(relays.pool.ensureWriteRelaysConnected(20_000) > 0) }
    }

    @Test fun `another account opened while a save waits for a relay, its relays don't get the draft`() {
        leave("soup")
        until("kept") { held().isNotEmpty() }
        open(bob, "relay.primal.net")
        // Longer than the save waits for a relay, and than the sender does.
        runBlocking { delay(4_000) }
        assertEquals(emptyList<NostrEvent>(), drafts())
        assertEquals("soup", text(held().single()))
        open(ann, host)
        sender.resume()
        until("her own relay's yes") { held().isEmpty() }
        assertEquals(setOf(host), relays.published.filter { it.second.kind == Nip37.KIND_DRAFT }.map { it.first }.toSet())
    }

    /** What only the encrypted part says: who gets the answer, and that it's private. */
    private fun Nip37.Draft.privacy() = privateAnswer?.recipient to privateReply

    @Test fun `an answer to a private post that waits stays private, for the same person, after a restart and another account`() {
        val friend = Keys.generate().pubkey.toHex()
        val private = NostrEvent.createUnsigned(friend, 1, "between us", listOf(listOf("p", ann.pubkeyHex)), 60)
        composer().apply {
            configureForReply(private)
            updateContent(TextFieldValue("soup"))
            saveDraft(relays.pool, private, ann)
        }
        until("kept") { held().isNotEmpty() }
        val stored = files.getValue(WaitingDrafts.PREFS_NAME).all.values.single() as String
        assertFalse("nothing on the phone says who or what it answers", friend in stored || private.id in stored || "private" in stored)

        open(bob, "relay.primal.net")
        list(bob).also { runBlocking { delay(2_500) } }.shows()
        assertEquals("nothing went to the other account's relay", emptyList<NostrEvent>(), relays.published.map { it.second })

        // Hers again, still without a connection. Every object here is new, and none has the private post.
        relays.pool.disconnectAll()
        keys.switchToAccount(ann.pubkeyHex)
        relays.pool.updateRelays(listOf(RelayConfig("wss://$host", read = true, write = true)))
        val draft = list().also { it.shows("soup") }.drafts.value.single()
        assertEquals(friend to true, draft.privacy())
        val stub = Nip37.extractReplyTargetContext(draft)!!.stubEvent
        composer().apply {
            loadDraft(draft)
            configureForReply(stub)
            assertEquals("locked on", true to true, privateReply.value to privateReplyLocked.value)
            updateContent(TextFieldValue("soup and bread"))
            saveDraft(relays.pool, stub, ann)
        }
        until("replaced") { text(held().single()) == "soup and bread" }
        assertEquals(friend to true, list().also { it.shows("soup and bread") }.drafts.value.single().privacy())

        connect()
        until("the relay's yes") { held().isEmpty() }
        val sent = relays.published.map { it.second }
        assertEquals("only the draft", listOf(Nip37.KIND_DRAFT), sent.map { it.kind })
        assertEquals("nothing public says more", setOf("d", "k"), sent.single().tags.map { it[0] }.toSet())
        val read = runBlocking { Nip37.parseDraft(sent.single(), ann.nip44Decrypt(sent.single().content, ann.pubkeyHex))!! }
        assertEquals(friend to true, read.privacy())
    }

    @Test fun `a yes from another account's relay doesn't end the wait`() = runBlocking {
        val soup = signed("a", "soup", 100)
        waiting.keep(soup)
        open(bob, "relay.primal.net")
        val yes = async(Dispatchers.Default) { relays.pool.publishResults.first { it.eventId == soup.id && it.accepted } }
        delay(300)
        relays.pool.sendToRelay("wss://relay.primal.net", ClientMessage.event(soup))
        assertNotNull("the relay said yes", withTimeoutOrNull(20_000) { yes.await() })
        delay(500)
        assertEquals(listOf(soup.id), held().map { it.id })
        keys.switchToAccount(ann.pubkeyHex)
        waiting.confirmed(soup.id)
        assertEquals(emptyList<NostrEvent>(), held())
    }

    @Test fun `logged out while a draft is being signed, nothing of that account stays on the phone`() {
        val asked = CompletableDeferred<Unit>()
        val approve = CompletableDeferred<Unit>()
        val signed = CompletableDeferred<Unit>()
        val slow = object : NostrSigner by ann {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                asked.complete(Unit)
                approve.await()
                return ann.signEvent(kind, content, tags, createdAt).also { signed.complete(Unit) }
            }
        }
        leave(signer = slow)
        runBlocking { assertNotNull("asked to sign", withTimeoutOrNull(20_000) { asked.await() }) }
        // As the app logs out: the account first, then what waits for it.
        relays.pool.disconnectAll()
        keys.removeAccount(ann.pubkeyHex)
        waiting.clear(ann.pubkeyHex)
        open(bob, "relay.primal.net")
        approve.complete(Unit)
        runBlocking {
            assertNotNull("signed", withTimeoutOrNull(20_000) { signed.await() })
            delay(4_000)
        }
        assertEquals(emptySet<String>(), files.getValue(WaitingDrafts.PREFS_NAME).all.keys)
        assertEquals(emptyList<NostrEvent>(), drafts())
    }

    /**
     * A draft is deleted from the list, and another account is opened when the signer is asked for
     * [heldKind], or with [afterSigning] just after it signed. The delete reaches only the relays of
     * the draft's own account, once that is open again.
     */
    private fun deleteStaysWithItsAccount(heldKind: Int, afterSigning: Boolean) {
        val asked = CompletableDeferred<Unit>()
        val approve = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        val signer = object : NostrSigner by ann {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                if (kind != heldKind) return ann.signEvent(kind, content, tags, createdAt)
                asked.complete(Unit)
                approve.await()
                return ann.signEvent(kind, content, tags, createdAt).also { done.complete(Unit) }
            }
        }
        runBlocking { waiting.keep(signed("a", "soup", 100)) }
        list().also { it.shows("soup") }.deleteDraft("a", relays.pool, signer)
        runBlocking {
            assertNotNull("asked to sign", withTimeoutOrNull(20_000) { asked.await() })
            if (afterSigning) {
                approve.complete(Unit)
                assertNotNull("signed", withTimeoutOrNull(20_000) { done.await() })
                // It now waits up to 2 seconds for a relay.
                delay(300)
            }
        }
        open(bob, "relay.primal.net")
        approve.complete(Unit)
        until("the delete waits") { held().singleOrNull()?.content == "" }
        runBlocking { delay(4_000) }
        assertEquals(emptyList<Pair<String, NostrEvent>>(), relays.published.toList())
        assertEquals("", held().single().content)
        open(ann, host)
        sender.resume()
        until("her own relay's yes") { held().isEmpty() }
        assertEquals(setOf(host), relays.published.map { it.first }.toSet())
        assertTrue("the text isn't sent", drafts().isNotEmpty() && drafts().all { it.content == "" })
    }

    @Test fun `a draft's delete stays with its own account, asked to sign the request`() = deleteStaysWithItsAccount(5, afterSigning = false)

    @Test fun `a draft's delete stays with its own account, waiting for a relay with the request`() = deleteStaysWithItsAccount(5, afterSigning = true)

    @Test fun `a draft's delete stays with its own account, asked to sign the empty copy`() = deleteStaysWithItsAccount(Nip37.KIND_DRAFT, afterSigning = false)

    @Test fun `a draft's delete stays with its own account, waiting for a relay with the empty copy`() = deleteStaysWithItsAccount(Nip37.KIND_DRAFT, afterSigning = true)

    private fun saysSaved(signer: NostrSigner): Boolean = runBlocking {
        val vm = composer()
        val said = async(Dispatchers.Default) { withTimeoutOrNull(4_000) { vm.draftSaved.first() } }
        delay(300)
        leave(signer = signer, vm = vm)
        said.await() != null
    }

    @Test fun `it says saved without a connection, since the phone has it`() = assertTrue(saysSaved(ann))

    @Test fun `it doesn't say saved for an answer that couldn't be signed`() {
        val refuses = object : NostrSigner by ann {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent =
                throw SignerRejectedException("no")
        }
        assertFalse(saysSaved(refuses))
        assertNull(held().firstOrNull())
    }

    private suspend fun signed(dTag: String, text: String, at: Long, raw: String? = null): NostrEvent {
        val inner = Nip37.serializeDraftContent(ann.pubkeyHex, 1, text, emptyList())
        return ann.signEvent(Nip37.KIND_DRAFT, raw ?: ann.nip44Encrypt(inner, ann.pubkeyHex), Nip37.buildDraftTags(dTag, 1), at)
    }
}
