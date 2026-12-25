package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip30
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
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
import org.junit.Before
import org.junit.Test
import java.io.File

/** A saved draft carries the images of the custom emojis it uses, against a made-up relay. */
@OptIn(ExperimentalCoroutinesApi::class)
class DraftEmojiTest {
    private val ann = Keys.generate()
    private val signer = LocalSigner(ann.privkey, ann.pubkey)
    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("draft-emoji").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(listOf(RelayConfig("wss://nos.lol", read = true, write = true)))
        runBlocking { withTimeout(20_000) { relays.pool.ensureWriteRelaysConnected(10_000) } }
    }

    @After fun down() {
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    @Test fun `a saved draft keeps the images of the emojis it uses`() {
        val vm = ComposeViewModel(app, SavedStateHandle())
        try {
            vm.init(ProfileRepository(app), ContactRepository(app), relays.pool, EventRepository())
            vm.loadDraft(Nip37.Draft("a", 1, "soup", emptyList(), 100))
            vm.updateContent(androidx.compose.ui.text.input.TextFieldValue("soup :chef:"))
            vm.saveDraft(
                relays.pool, replyTo = null, signer = signer,
                resolvedEmojis = mapOf("chef" to "https://example.com/chef.png", "unused" to "https://example.com/unused.png")
            )
            fun saved() = relays.published.map { it.second }.filter { it.kind == Nip37.KIND_DRAFT }
            val draft = runBlocking {
                withTimeout(20_000) { while (saved().isEmpty()) delay(20) }
                val event = saved().first()
                Nip37.parseDraft(event, signer.nip44Decrypt(event.content, signer.pubkeyHex))!!
            }
            assertEquals("soup :chef:", draft.content)
            assertEquals(mapOf("chef" to "https://example.com/chef.png"), Nip30.parseEmojiTags(draft.tags))
        } finally {
            vm.viewModelScope.cancel()
        }
    }
}
