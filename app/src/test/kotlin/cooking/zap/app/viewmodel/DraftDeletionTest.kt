package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.ProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Deleting a NIP-37 draft, from the composer and the Drafts list, against a made-up relay. */
@OptIn(ExperimentalCoroutinesApi::class)
class DraftDeletionTest {
    private val ann = Keys.generate()
    private val signer = LocalSigner(ann.privkey, ann.pubkey)
    private val note = NostrEvent.createUnsigned("c".repeat(64), 1, "hello", emptyList(), 50).withSignature("0".repeat(128))

    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("draft-deletion").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val events = EventRepository()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screens = mutableListOf<ViewModel>()

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(listOf(RelayConfig("wss://nos.lol", read = true, write = true)))
        runBlocking { withTimeout(20_000) { relays.pool.ensureWriteRelaysConnected(10_000) } }
    }

    @After fun down() {
        screens.forEach { it.viewModelScope.cancel() }
        scope.cancel()
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    /** An app such as Amber: refuses the first request for each kind, then signs without asking. */
    private inner class OtherApp : NostrSigner by signer {
        private val asked = mutableSetOf<Int>()
        override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
            if (asked.add(kind)) throw SignerRejectedException("not yet")
            return signer.signEvent(kind, content, tags, createdAt)
        }
        override suspend fun signEventSilently(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent? =
            signer.signEvent(kind, content, tags, createdAt)
    }

    private fun wrapper(dTag: String, text: String, at: Long, raw: String? = null): NostrEvent = runBlocking {
        val inner = Nip37.serializeDraftContent(signer.pubkeyHex, 1, text, emptyList())
        signer.signEvent(Nip37.KIND_DRAFT, raw ?: signer.nip44Encrypt(inner, signer.pubkeyHex), Nip37.buildDraftTags(dTag, 1), at)
    }

    private fun draft(dTag: String) = Nip37.Draft(dTag, 1, "soup tonight", emptyList(), 100)

    private fun composer() = ComposeViewModel(app, SavedStateHandle()).apply {
        init(ProfileRepository(app), ContactRepository(app), relays.pool, events)
        screens += this
    }

    private fun list() = DraftsViewModel(app).also { screens += it }

    /** The Drafts list once it has read everything the relay holds. */
    private fun listed(vararg held: NostrEvent): List<String> {
        val last = wrapper("last", "kept", 900)
        relays.events += (held.toList() + last).map { "nos.lol" to it }
        val vm = list()
        vm.loadDrafts(relays.pool, signer)
        return runBlocking { withTimeout(20_000) { vm.drafts.first { all -> all.any { it.dTag == "last" } } } }
            .map { it.dTag } - "last"
    }

    private fun blanks() = relays.published.map { it.second }.filter { it.kind == Nip37.KIND_DRAFT }

    private fun awaitBlank(dTag: String): NostrEvent {
        runBlocking { withTimeout(20_000) { while (blanks().isEmpty()) delay(20) } }
        val blank = blanks().single()
        assertEquals("empty, not encrypted", "", blank.content)
        assertEquals(listOf(listOf("d", dTag), listOf("k", "1")), blank.tags)
        assertTrue(blank.verifySignature())
        return blank
    }

    private fun send(with: NostrSigner) {
        val vm = composer()
        vm.initPowState(false)
        vm.loadDraft(draft("a"))
        vm.publish(relays.pool, replyTo = note, signer = with)
        val blank = awaitBlank("a")
        assertTrue("the reply went out", relays.published.any { it.second.kind == 1 && it.second.content == "soup tonight" })
        relays.events.clear()
        assertEquals(emptyList<String>(), listed(wrapper("a", "soup tonight", 100), blank))
    }

    @Test fun `sending a draft removes it from the relays and the list`() = send(signer)

    @Test fun `sending a draft with proof of work keeps the relays' copy until the post is out`() {
        val prefs = PowPreferences(app).apply { setNoteDifficulty(8) }
        val pow = PowManager(prefs, relays.pool, relays.outboxRouter("c".repeat(64)), events, scope)
        val vm = composer()
        vm.initPowState(true)
        vm.loadDraft(draft("a"))
        vm.publish(relays.pool, replyTo = note, signer = signer, powManager = pow, powPrefs = prefs)
        awaitBlank("a")
        assertEquals("the post first", 1, relays.published.first { it.second.kind == 1 || it.second.kind == Nip37.KIND_DRAFT }.second.kind)
    }

    @Test fun `a draft whose post never goes out stays on the relays`() {
        val refuses = object : NostrSigner by signer {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                if (kind == 1) throw SignerRejectedException("no")
                return signer.signEvent(kind, content, tags, createdAt)
            }
        }
        val prefs = PowPreferences(app).apply { setNoteDifficulty(8) }
        val pow = PowManager(prefs, relays.pool, relays.outboxRouter("c".repeat(64)), events, scope)
        val vm = composer()
        vm.initPowState(true)
        vm.loadDraft(draft("a"))
        vm.publish(relays.pool, replyTo = note, signer = refuses, powManager = pow, powPrefs = prefs)
        runBlocking {
            withTimeout(20_000) { pow.status.first { it is PowStatus.Failed } }
            delay(500)
        }
        assertEquals(emptyList<NostrEvent>(), blanks())
    }

    private fun deleteFromList(with: NostrSigner) {
        list().deleteDraft("a", relays.pool, with)
        val blank = awaitBlank("a")
        assertTrue("the older kind of delete goes out too", relays.published.any { it.second.kind == 5 })
        relays.events.clear()
        assertEquals(emptyList<String>(), listed(wrapper("a", "soup tonight", 100), blank))
    }

    @Test fun `deleting from the list removes the draft from the relays`() = deleteFromList(signer)

    @Test fun `and with another signing app that refuses at first`() = deleteFromList(OtherApp())

    @Test fun `another signing app is asked to sign the delete and never to encrypt it`() {
        val noEncrypting = object : NostrSigner by signer {
            override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String): String = error("asked to encrypt")
        }
        val blank = runBlocking { DraftDeleteSigning.blankOrNull(noEncrypting, "a") }!!
        assertEquals("", blank.content)
    }

    @Test fun `an older copy that arrives after an empty one stays hidden`() =
        assertEquals(emptyList<String>(), listed(wrapper("a", "", 200, raw = ""), wrapper("a", "soup tonight", 100)))

    @Test fun `a draft deleted on the iPhone isn't listed`() {
        assertEquals(emptyList<String>(), listed(wrapper("a", "soup tonight", 100), wrapper("a", "", 200)))
    }

    @Test fun `a draft written again after a delete is listed`() =
        assertEquals(listOf("a"), listed(wrapper("a", "", 200, raw = ""), wrapper("a", "stew", 300)))

    @Test fun `the composer doesn't bring back a draft that another device deleted`() {
        relays.events += "nos.lol" to wrapper("a", "soup tonight", 100)
        relays.events += "nos.lol" to wrapper("a", "", 200, raw = "")
        val vm = composer()
        vm.restoreLatestDraft(relays.pool, signer)
        runBlocking { delay(3_000) }
        assertNull(vm.currentDraftId)
        assertEquals("", vm.content.value.text)
    }

    /** A live draft "a", and [deleted] newer drafts that were deleted. Relays answer newest first, up to the limit. */
    private fun holdOldDraftUnder(deleted: Int) {
        relays.pages = true
        relays.events += "nos.lol" to wrapper("a", "soup tonight", 100)
        repeat(deleted) { relays.events += "nos.lol" to wrapper("gone$it", "", 200L + it, raw = "") }
    }

    @Test fun `deleted drafts don't push an older one out of the list`() {
        holdOldDraftUnder(60)
        val vm = list()
        vm.loadDrafts(relays.pool, signer)
        val drafts = runBlocking { withTimeout(20_000) { vm.drafts.first { it.isNotEmpty() } } }
        assertEquals(listOf("a"), drafts.map { it.dTag })
    }

    @Test fun `deleted drafts don't keep the composer from bringing back an older one`() {
        holdOldDraftUnder(30)
        val vm = composer()
        vm.restoreLatestDraft(relays.pool, signer)
        runBlocking { withTimeout(20_000) { vm.content.first { it.text == "soup tonight" } } }
        assertEquals("a", vm.currentDraftId)
    }

    @Test fun `the composer still brings back a live draft`() {
        relays.events += "nos.lol" to wrapper("a", "soup tonight", 100)
        val vm = composer()
        vm.restoreLatestDraft(relays.pool, signer)
        runBlocking { withTimeout(20_000) { vm.content.first { it.text == "soup tonight" } } }
        assertEquals("a", vm.currentDraftId)
    }
}
