package cooking.zap.app.viewmodel

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.media.mediaFixture
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.ProfileData
import cooking.zap.app.nostr.toHex
import cooking.zap.app.nostr.toNpub
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.LastDraftCache
import cooking.zap.app.repo.MentionCandidate
import cooking.zap.app.repo.PowPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.util.concurrent.CountDownLatch

/** What's written goes out whole, once and in the right post, or is kept. */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerLosesNothingTest {
    private val ann = Keys.generate()
    private val bob = Keys.generate()
    private val key = LocalSigner(ann.privkey, ann.pubkey)

    /** Deleting a draft encrypts an empty text, which [LocalSigner] refuses. The app's message about
     *  that can't be shown here, and the error would fail whichever test runs next. */
    private val signer = object : NostrSigner by key {
        override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String) =
            if (plaintext.isEmpty()) "" else key.nip44Encrypt(plaintext, peerPubkeyHex)
    }
    private val me = signer.pubkeyHex
    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) =
            synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
    }
    private val relays = FakeRelays()
    private val events = EventRepository()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screens = mutableListOf<ViewModel>()
    private val powPrefs = PowPreferences(app)

    private val media = MockWebServer()
    private val uploadMayFinish = CountDownLatch(1)
    private val picture = "https://media.example.com/file.mp4"

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        InterfacePreferences(app).setPostUndoTimerEnabled(false)
        relays.takes = { _, _ -> true }
        media.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                uploadMayFinish.await()
                return MockResponse().setBody("""{"url":"$picture"}""")
            }
        }
        media.start()
    }

    @After fun down() {
        uploadMayFinish.countDown()
        val work = screens.map { it.viewModelScope.coroutineContext.job } + scope.coroutineContext.job
        work.forEach { it.cancel() }
        relays.close()
        media.shutdown()
        // Work that ends after Main is gone throws, which fails whichever test runs next.
        runBlocking { withTimeout(20_000) { work.joinAll() } }
        Dispatchers.resetMain()
    }

    private fun connect() {
        relays.pool.updateRelays(listOf(RelayConfig("wss://nos.lol", read = true, write = true)))
        runBlocking { withTimeout(20_000) { relays.pool.ensureWriteRelaysConnected(10_000) } }
    }

    private fun composer(state: SavedStateHandle = SavedStateHandle()) =
        ComposeViewModel(app, state).also { screens += it }

    private fun ComposeViewModel.write(text: String) = updateContent(TextFieldValue(text, TextRange(text.length)))

    private fun until(what: String, done: () -> Boolean) = runBlocking {
        runCatching { withTimeout(20_000) { while (!done()) delay(20) } }.getOrElse { throw AssertionError(what, it) }
    }

    private fun posts() = relays.published.map { it.second }.filter { it.kind == 1 }

    // --- Proof of work -------------------------------------------------------

    private fun mine(vm: ComposeViewModel, bits: Int): PowManager {
        powPrefs.setNoteDifficulty(bits)
        val pow = PowManager(powPrefs, relays.pool, relays.outboxRouter(), events, scope)
        vm.initPowState(true)
        vm.publish(relays.pool, signer = signer, powManager = pow, powPrefs = powPrefs)
        until("handed over") { !vm.publishing.value }
        assertEquals("the composer is done with it", "", vm.content.value.text)
        return pow
    }

    private fun keptText() = LastDraftCache(app).getContent(me)

    @Test fun `a post whose proof of work is stopped is kept as a draft`() {
        connect()
        val vm = composer()
        vm.write("Grandma's soup")
        val pow = mine(vm, bits = 32)
        until("mining") { pow.isBusy }
        assertNull(keptText())
        pow.cancel()
        until("kept") { keptText() == "Grandma's soup" }
        vm.clear()
        vm.restoreLatestDraft(relays.pool, signer)
        assertEquals("the next composer has it", "Grandma's soup", vm.content.value.text)
        assertEquals(emptyList<NostrEvent>(), posts())
    }

    @Test fun `so is one with no relay connected when mining ends`() {
        val vm = composer()
        vm.write("Grandma's soup")
        mine(vm, bits = 8)
        until("kept") { keptText() == "Grandma's soup" }
    }

    @Test fun `and a saved draft posted as it was, with another post begun meanwhile`() {
        val vm = composer()
        vm.loadDraft(Nip37.Draft("a", 1, "Grandma's soup", emptyList(), 100))
        val pow = mine(vm, bits = 32)
        vm.clear()
        vm.write("Something else")
        pow.cancel()
        until("kept") { keptText() == "Grandma's soup" }
        assertEquals("Something else", vm.content.value.text)
        assertNull(vm.currentDraftId)
    }

    @Test fun `a mined post that went out leaves no draft`() {
        connect()
        val vm = composer()
        vm.write("Grandma's soup")
        val pow = mine(vm, bits = 8)
        until("posted") { posts().isNotEmpty() && pow.status.value is PowStatus.Done }
        pow.cancel()
        runBlocking { delay(500) }
        assertNull(keptText())
    }

    // --- Uploads -------------------------------------------------------------

    private fun ComposeViewModel.attach() {
        blossomRepo.saveBlossomServers(listOf(media.url("/").toString()))
        val phone = object : ContentResolver(app) {
            override fun getType(url: Uri?) = "video/mp4"
            override fun openInputStream(uri: Uri?): InputStream = mediaFixture("plain.mp4").inputStream()
        }
        @Suppress("UNCHECKED_CAST") // There are no real addresses here, and the phone above ignores them.
        uploadMedia(listOf(null) as List<Uri>, phone, signer)
        until("uploading") { media.requestCount == 1 }
    }

    @Test fun `a post waits for its picture`() {
        connect()
        val vm = composer()
        vm.write("Look")
        vm.attach()
        // This app has no texts, so looking up the reason throws here. What counts is that nothing goes out.
        runCatching { vm.publish(relays.pool, signer = signer) }
        runBlocking { delay(1_000) }
        assertEquals(emptyList<NostrEvent>(), posts())
        uploadMayFinish.countDown()
        until("uploaded: ${vm.error.value}") { vm.uploadProgress.value == null }
        vm.publish(relays.pool, signer = signer)
        until("posted") { posts().isNotEmpty() }
        assertEquals("Look\n$picture", posts().single().content.replace(Regex("\n+"), "\n"))
    }

    private fun finishesLate(next: (ComposeViewModel) -> Unit) {
        val vm = composer()
        vm.attach()
        next(vm)
        assertNull("the next post isn't uploading anything", vm.uploadProgress.value)
        uploadMayFinish.countDown()
        runBlocking { delay(1_500) }
        assertEquals(emptyList<String>(), vm.uploadedUrls.value)
    }

    @Test fun `a picture that finishes late isn't added to the next post`() = finishesLate { it.clear() }

    @Test fun `or to a draft opened meanwhile`() =
        finishesLate { it.loadDraft(Nip37.Draft("a", 1, "Another", emptyList(), 100)) }

    // --- Mentions ------------------------------------------------------------

    @Test fun `pasting a bare link before a mention keeps the mention in place`() {
        connect()
        val state = SavedStateHandle()
        val vm = composer(state)
        val bobProfile = ProfileData(bob.pubkey.toHex(), "Bob", null, null, null, null, null, null, updatedAt = 1)
        vm.write("@bo")
        vm.selectMention(MentionCandidate(bobProfile, false))
        assertEquals("@Bob", vm.content.value.text)
        val npub = ann.pubkey.toHex().toNpub()
        val pasted = "$npub hi "
        vm.updateContent(TextFieldValue(pasted + "@Bob", TextRange(pasted.length)))
        assertEquals("nostr:$npub hi @Bob", vm.content.value.text)
        val mention = vm.mentions.value.single()
        assertEquals("@Bob", vm.content.value.text.substring(mention.start, mention.end))
        assertEquals(vm.mentions.value, composer(state).mentions.value)
        vm.publish(relays.pool, signer = signer)
        until("posted") { posts().isNotEmpty() }
        val bobLink = "nostr:" + Nip19.nprofileEncode(bob.pubkey.toHex())
        assertEquals("nostr:$npub hi $bobLink", posts().single().content)
    }

    // --- Accounts ------------------------------------------------------------

    @Test fun `a new account's first post doesn't carry the last account's photo`() {
        val phone = KeyRepository(app)
        phone.saveKeypair(ann)
        val state = SavedStateHandle()
        val vm = composer(state)
        vm.write("Ann's")
        vm.attachGif("https://example.com/ann.gif", 1.0, 1.0, "Ann")
        vm.reloadBlossomRepo()
        assertEquals("the same account keeps its note", "Ann's", vm.content.value.text)
        // Android may also restart the app while the new account is set up.
        val restarted = SavedStateHandle(state.keys().associateWith { state.get<Any?>(it) })
        phone.saveKeypair(bob)
        for (editor in listOf(vm, composer(restarted))) {
            editor.reloadBlossomRepo()
            assertEquals("", editor.content.value.text)
            assertEquals(emptyList<String>(), editor.uploadedUrls.value)
        }
        val again = composer(SavedStateHandle(state.keys().associateWith { state.get<Any?>(it) }))
        assertTrue("not after a later restart either", again.uploadedUrls.value.isEmpty())
    }
}
