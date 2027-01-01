package cooking.zap.app.viewmodel

import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cooking.zap.app.R
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.UnsentGroceryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The composer's text comes back together with the post it answers or quotes and with the private
 * switch. The cases are Daniel's, from #522. All accounts and posts are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnsweredPostRestoredTest {
    @get:Rule val limit: Timeout = Timeout.seconds(120)

    private val ann = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val bob = Keys.generate()
    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("answered-post").toFile()
    private val storage = PhoneStorage()
    private val phones = ArrayList<OwnListsPhone>()
    private val composers = ArrayList<ComposeViewModel>()
    private val note = NostrEvent.create(bob.privkey, bob.pubkey, 1, "Who has a good focaccia?", listOf(listOf("t", "bread")))

    private val noStore = object : UnsentGroceryStore {
        override fun read(author: String): String? = null
        override fun write(author: String, text: String?) = Unit
    }

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        runBlocking { withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } } }
    }

    @After fun tearDown() {
        composers.forEach { it.viewModelScope.cancel() }
        phones.forEach { it.close() }
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    /** The composer after a start of the app, which then knows no posts. Its texts are their numbers here. */
    private fun composer(saved: SavedStateHandle): ComposeViewModel {
        val phone = OwnListsPhone(relays, ann, storage, dir).also { phones += it }
        // A post that isn't stopped goes out at once.
        InterfacePreferences(phone.app).setPostUndoTimerEnabled(false)
        return ComposeViewModel(phone.app, saved, phone.keys, phone.blossom, noStore) { id, _ -> "$id" }.also {
            it.init(phone.profiles, phone.contacts, phone.pool, phone.events, relayListRepo = phone.relayLists)
            composers += it
        }
    }

    /** What Android gives the app back. */
    private fun SavedStateHandle.afterRestart() = SavedStateHandle(keys().associateWith { get<Any?>(it) })

    /** As every button that opens the composer does, and then the screen, in this order. */
    private fun ComposeViewModel.open(replyTo: NostrEvent?) {
        answered.replyTo = replyTo
        answered.quoteTo = null
        clear()
        configureForReply(answered.replyTo)
    }

    private fun ComposeViewModel.write(text: String) = updateContent(TextFieldValue(text))

    private suspend fun ComposeViewModel.publishAsShown() {
        withContext(Dispatchers.Main) {
            publish(relays.pool, answered.replyTo, answered.quoteTo, signer = ann, outboxRouter = phones.last().outbox)
        }
        withTimeout(40_000) { publishing.first { !it } }
    }

    private fun publicNotes() = relays.published.map { it.second }.filter { it.kind == 1 }.distinctBy { it.id }

    private suspend fun awaitPublicNotes(count: Int): List<NostrEvent> {
        withTimeout(20_000) { while (publicNotes().size < count) delay(20) }
        return publicNotes()
    }

    /** A private post as the app keeps it: never signed. */
    private fun privateNote() = NostrEvent.createUnsigned(note.pubkey, 1, "Only for you", listOf(listOf("p", ann.pubkeyHex)), note.created_at)

    @Test fun `a private reply is still a private reply after a restart`() {
        val saved = SavedStateHandle()
        composer(saved).apply {
            open(note)
            write("Mine, but keep it quiet")
            togglePrivateReply()
        }
        val back = composer(saved.afterRestart())
        back.configureForReply(back.answered.replyTo)
        assertEquals("Mine, but keep it quiet", back.content.value.text)
        assertEquals(note, back.answered.replyTo)
        assertTrue(back.privateReply.value)
        assertFalse("the member chose it and can change it", back.privateReplyLocked.value)
        assertFalse(back.refusesWithoutPost(back.answered.replyTo, back.answered.quoteTo))
    }

    @Test fun `an answer to a private reply stays locked after a restart`() {
        val saved = SavedStateHandle()
        val private = privateNote()
        composer(saved).apply {
            open(private)
            assertTrue("locked before", privateReplyLocked.value)
            write("Thanks")
        }
        val back = composer(saved.afterRestart())
        back.configureForReply(back.answered.replyTo)
        assertEquals(private, back.answered.replyTo)
        assertTrue(back.privateReplyLocked.value)
        back.togglePrivateReply()
        assertTrue(back.privateReply.value)
        // The next note answered isn't private because this one was.
        back.open(note)
        assertFalse(back.privateReply.value)
        assertFalse(back.privateReplyLocked.value)
    }

    @Test fun `a quote is still a quote, and closing one leaves nothing behind`() {
        val saved = SavedStateHandle()
        val composer = composer(saved)
        composer.answered.quoteTo = note
        val back = composer(saved.afterRestart())
        assertEquals(note, back.answered.quoteTo)
        assertNull(back.answered.replyTo)
        composer.answered.quoteTo = null
        val empty = composer(saved.afterRestart())
        assertNull(empty.answered.quoteTo)
        assertFalse(empty.refusesWithoutPost(null, null))
    }

    @Test fun `a very long article fits in what Android lets a screen save`() {
        val saved = SavedStateHandle()
        val article = note.copy(kind = 30023, content = "x".repeat(900_000))
        composer(saved).answered.replyTo = article
        assertTrue("all of it", saved.keys().sumOf { saved.get<Any?>(it).toString().length } < 110_000)
        val back = composer(saved.afterRestart()).answered.replyTo!!
        assertEquals(article.copy(content = ""), back)
    }

    @Test fun `a private reply with no note to answer isn't sent`() = runBlocking {
        val composer = composer(SavedStateHandle())
        composer.open(null)
        composer.write("Mine, but keep it quiet")
        composer.togglePrivateReply()
        composer.publishAsShown()
        delay(1_500)
        assertEquals(emptyList<NostrEvent>(), relays.published.map { it.second })
        assertEquals("${R.string.error_answered_post_missing}", composer.error.value)
        assertEquals("Mine, but keep it quiet", composer.content.value.text)

        // With the switch off, the same text does go out: the relays were listening.
        composer.togglePrivateReply()
        composer.publishAsShown()
        assertEquals(listOf("Mine, but keep it quiet"), awaitPublicNotes(1).map { it.content })
    }

    @Test fun `a plain draft opened after a private reply is a plain note`() = runBlocking {
        val before = listOf("chosen" to note, "locked" to privateNote(), "no note" to null)
        for ((i, case) in before.withIndex()) {
            val (what, answered) = case
            val saved = SavedStateHandle()
            val composer = composer(saved)
            composer.open(answered)
            if (!composer.privateReplyLocked.value) composer.togglePrivateReply()
            assertTrue(what, composer.privateReply.value)
            composer.write("Mine, but keep it quiet")

            // As the Drafts screen does, and then the composer.
            composer.answered.replyTo = null
            composer.answered.quoteTo = null
            composer.loadDraft(Nip37.Draft("draft-$i", 1, "Soup, $what", emptyList(), 100))
            assertFalse("$what, at once", composer.privateReply.value)
            composer.configureForReply(composer.answered.replyTo)
            assertFalse(what, composer.privateReply.value)
            assertFalse("$what, locked", composer.privateReplyLocked.value)
            assertFalse("$what, after a restart", composer(saved.afterRestart()).privateReply.value)
            assertFalse("$what, refused", composer.refusesWithoutPost(null, null))

            composer.publishAsShown()
            assertEquals(what, "Soup, $what", awaitPublicNotes(i + 1).last().content)
        }
    }
}
