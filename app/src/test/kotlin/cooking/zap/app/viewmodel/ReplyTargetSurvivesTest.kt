package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.ProfileRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Android closes the app behind a reply and brings it back: still a reply, still private. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReplyTargetSurvivesTest {
    private val ann = Keys.generate()
    private val bob = Keys.generate()
    private val signer = LocalSigner(ann.privkey, ann.pubkey)
    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("reply-target").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) =
            synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val screens = mutableListOf<ViewModel>()
    private val note = NostrEvent.create(bob.privkey, bob.pubkey, 1, "Who has a good focaccia?", listOf(listOf("t", "bread")))

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        InterfacePreferences(app).setPostUndoTimerEnabled(false)
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(listOf(RelayConfig("wss://nos.lol", read = true, write = true)))
        runBlocking { withTimeout(20_000) { relays.pool.ensureWriteRelaysConnected(10_000) } }
    }

    @After fun down() {
        screens.forEach { it.viewModelScope.cancel() }
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun composer(state: SavedStateHandle, events: EventRepository = EventRepository()) =
        ComposeViewModel(app, state).apply {
            init(ProfileRepository(app), ContactRepository(app), relays.pool, events)
            screens += this
        }

    /** The same saved state in a new process. */
    private fun SavedStateHandle.afterRestart() = SavedStateHandle(keys().associateWith { get<Any?>(it) })

    private fun ComposeViewModel.write(text: String) = updateContent(TextFieldValue(text))

    @Test fun `a private reply is still a private reply after a restart`() {
        val state = SavedStateHandle()
        composer(state).apply {
            replyTarget = note
            clear()
            write("Mine, but keep it quiet")
            togglePrivateReply()
        }
        val back = composer(state.afterRestart())
        back.configureForReply(back.replyTarget)
        assertEquals("Mine, but keep it quiet", back.content.value.text)
        assertEquals(note, back.replyTarget)
        assertTrue(back.privateReply.value)
        assertFalse("the user chose it and can change it", back.privateReplyLocked.value)
    }

    @Test fun `an answer to a private reply stays locked after a restart`() {
        val state = SavedStateHandle()
        composer(state, EventRepository().apply { markPrivate(note.id) }).apply {
            replyTarget = note
            clear()
            configureForReply(note)
            write("Thanks")
        }
        val back = composer(state.afterRestart())
        back.configureForReply(back.replyTarget)
        assertTrue(back.privateReplyLocked.value)
        back.togglePrivateReply()
        assertTrue(back.privateReply.value)
        // The next note answered isn't private because this one was.
        back.replyTarget = note.copy(id = "f".repeat(64))
        back.clear()
        back.configureForReply(back.replyTarget)
        assertFalse(back.privateReply.value)
        assertFalse(back.privateReplyLocked.value)
    }

    @Test fun `a quote is still a quote, and closing one leaves nothing behind`() {
        val state = SavedStateHandle()
        val vm = composer(state)
        vm.quoteTarget = note
        val back = composer(state.afterRestart())
        assertEquals(note, back.quoteTarget)
        assertNull(back.replyTarget)
        vm.quoteTarget = null
        assertNull(composer(state.afterRestart()).quoteTarget)
    }

    @Test fun `a very long article fits in what Android lets a screen save`() {
        val state = SavedStateHandle()
        composer(state).replyTarget = note.copy(kind = 30023, content = "x".repeat(900_000))
        val back = composer(state.afterRestart()).replyTarget!!
        assertEquals(note.id, back.id)
        assertEquals(note.tags, back.tags)
        assertTrue(back.content.length <= 8_000)
    }

    @Test fun `a private reply with no note to answer is never posted publicly`() {
        val vm = composer(SavedStateHandle())
        vm.write("Mine, but keep it quiet")
        vm.togglePrivateReply()
        // This app has no texts, so looking up the reason throws here; what counts is that nothing goes out.
        runCatching { vm.publish(relays.pool, replyTo = null, signer = signer) }
        runBlocking { delay(1_500) }
        assertEquals(emptyList<NostrEvent>(), relays.published.map { it.second })
        assertEquals("Mine, but keep it quiet", vm.content.value.text)
        assertFalse(vm.publishing.value)
    }

    @Test fun `a plain draft opened after a private reply is a plain note`() {
        val vm = composer(SavedStateHandle())
        vm.togglePrivateReply()
        vm.loadDraft(Nip37.Draft("a", 1, "Soup", emptyList(), 100))
        assertFalse(vm.privateReply.value)
    }
}
